// 소비 분석 데이터(S01, P7_FINAL_UI_SPEC §6.5·§7.3). 조회 순서와 상태만 맡고 표시는 하지 않는다.
// - 소비 요약(S1)과 이상 지출(S4)은 재무정보 등록 여부와 관계없이 조회한다. 일일 예산(S3)은 기간과 무관해 처음 한 번만 조회한다.
// - 기간을 바꾸면 S1·S4만 새 기간으로 바꾼다. 이전 기간의 요청은 취소하고 늦은 응답은 버린다. 60초 자동 확인 제한은 이어진다.
// - S1의 분석이 끝나면 S4를 한 번 다시 받는다. S4는 3초 자동 확인에 넣지 않는다.
import { computed, onScopeDispose, ref, shallowRef, watch } from 'vue'
import { DAILY_BUDGET_PATH, fetchDailyBudget } from '@/api/endpoints/budget'
import { fetchSpendingAnomalies, fetchSpendingOverview, SPENDING_ANOMALIES_PATH, SPENDING_SUMMARY_PATH } from '@/api/endpoints/spending'
import { isApiError } from '@/api/errors'
import type { SpendingAnomaly, SpendingAnomalyPage, SpendingOverview, SpendingPeriod } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { outcomeOf, overallOf } from '@/composables/analysisOutcome'
import { useAnalysisWaitCoordinator, type ResourceSpec } from '@/composables/useAnalysisWaitCoordinator'
import { useAuthStore } from '@/stores/auth'

/** 이상 지출은 처음 5건만 받고, [더 보기]마다 20건씩 이어 받는다. */
export const ANOMALY_FIRST = 5
export const ANOMALY_MORE = 20

export function useSpendingPage(initial: SpendingPeriod) {
  const auth = useAuthStore()
  const wait = useAnalysisWaitCoordinator({ canRequest: () => auth.isAuthenticated && auth.emailVerified === true })
  const period = ref(initial)

  const spendingSpec = (p: SpendingPeriod): ResourceSpec<SpendingOverview> => ({
    key: `${SPENDING_SUMMARY_PATH}?period=${p}`,
    load: (signal) => fetchSpendingOverview(p, signal),
    isPending: (s) => s.analysisPending,
  })
  const anomalySpec = (p: SpendingPeriod): ResourceSpec<SpendingAnomalyPage> => ({
    key: `${SPENDING_ANOMALIES_PATH}?period=${p}`,
    load: (signal) => fetchSpendingAnomalies(p, ANOMALY_FIRST, null, signal),
  })

  const spending = shallowRef(wait.add(spendingSpec(initial)))
  const anomalies = shallowRef(wait.add(anomalySpec(initial)))
  const budget = wait.add({ key: DAILY_BUDGET_PATH, load: fetchDailyBudget })

  // ── 이상 지출 다음 쪽 ──
  const extra = shallowRef<SpendingAnomaly[]>([])
  const cursor = ref<string | null>(null)
  const moreLoading = ref(false)
  const moreError = shallowRef<unknown>(null)
  let blockedUntil = 0
  let moreSeq = 0
  let moreController: AbortController | null = null

  function resetMore(): void {
    moreSeq += 1
    moreController?.abort()
    moreController = null
    extra.value = []
    cursor.value = anomalies.value.data?.nextCursor ?? null
    moreLoading.value = false
    moreError.value = null
  }
  // 첫 쪽이 새로 오면 이어 받은 쪽은 버린다(서로 다른 시점의 목록을 섞지 않는다).
  watch(() => anomalies.value.data, resetMore, { flush: 'sync' })

  const moreBlockedSeconds = () => Math.max(0, Math.ceil((blockedUntil - performance.now()) / 1000))

  async function loadMore(): Promise<void> {
    if (moreLoading.value || cursor.value === null || moreBlockedSeconds() > 0 || anomalies.value.status !== 'success') return
    const my = ++moreSeq
    const controller = new AbortController()
    moreController = controller
    moreLoading.value = true
    try {
      const page = await fetchSpendingAnomalies(period.value, ANOMALY_MORE, cursor.value, controller.signal)
      if (my !== moreSeq) return
      const seen = new Set(items.value.map((i) => i.transactionId))
      extra.value = [...extra.value, ...page.items.filter((i) => !seen.has(i.transactionId))]
      cursor.value = page.nextCursor
      moreError.value = null
    } catch (e) {
      if (my !== moreSeq) return
      moreError.value = e
      if (isApiError(e) && e.retryAfterSeconds) blockedUntil = performance.now() + e.retryAfterSeconds * 1000
    }
    moreLoading.value = false
  }

  const items = computed(() => [...(anomalies.value.data?.items ?? []), ...extra.value])

  // ── S1의 분석이 끝난 뒤 S4 한 번 ──
  let sawPending = false
  let refreshedFor: SpendingOverview | null = null
  watch([() => spending.value.data, () => anomalies.value.data, () => anomalies.value.requesting], () => {
    const s = spending.value.data
    const a = anomalies.value
    if (s === null) return
    if (s.analysisPending) {
      sawPending = true
      return
    }
    if (a.data === null || a.requesting || refreshedFor === s) return
    if (!sawPending && !a.data.analysisPending) return
    if (!a.refresh()) return
    refreshedFor = s
    sawPending = false
  })

  /** 새 기간으로 바꾼다. 같은 기간이면 아무것도 하지 않는다. */
  function setPeriod(next: SpendingPeriod): void {
    if (next === period.value) return
    period.value = next
    sawPending = false
    refreshedFor = null
    spending.value = wait.replace(spending.value, spendingSpec(next))
    anomalies.value = wait.replace(anomalies.value, anomalySpec(next))
    resetMore()
    void spending.value.load()
    void anomalies.value.load()
  }

  function start(): void {
    void spending.value.load()
    void anomalies.value.load()
    void budget.load()
  }

  /** 모두 실패했을 때의 [다시 시도]. */
  const retryAll = start

  const outcomes = computed(() => ({ spending: outcomeOf(spending.value), anomalies: outcomeOf(anomalies.value), budget: outcomeOf(budget) }))
  const overall = computed(() => overallOf(Object.values(outcomes.value)))

  const off = onSessionEnd(resetMore)
  onScopeDispose(() => {
    off()
    resetMore()
  })

  return {
    period,
    spending,
    anomalies,
    budget,
    outcomes,
    overall,
    wait,
    start,
    retryAll,
    setPeriod,
    items,
    hasMore: computed(() => cursor.value !== null),
    moreLoading,
    moreFailure: { get error() { return moreError.value }, blockedSeconds: moreBlockedSeconds },
    loadMore,
  }
}
