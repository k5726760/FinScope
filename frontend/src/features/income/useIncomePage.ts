// 소득 변화 분석 데이터(I01, API §5.4). 조회 순서, 중복 제출, 늦은 응답, 두 전망의 기준 확인만 맡고 표시는 하지 않는다.
// - 시뮬레이션은 저장하지 않는다. 다시 비교하면 이전 요청을 취소하고 늦은 응답을 버린다. 조회 키에는 금액을 넣지 않는다.
// - 기존 전망(런웨이)과 변경 전망은 다른 시점의 응답이다. 재무정보 버전(ETag)이 계산 앞뒤로 같고, 두 응답이 함께 가진 값이
//   모두 같을 때만 비교한다. 다르면 기존 전망을 한 번 다시 받고, 그래도 다르면 비교하지 않는다.
// - 한계: 응답에 거래 원장·분석 버전이 없어, 함께 가진 값이 모두 같은 채 거래만 바뀐 경우는 알 수 없다.
import { computed, onScopeDispose, ref, shallowRef, watch } from 'vue'
import { INCOME_SIMULATION_PATH, simulateIncome } from '@/api/endpoints/incomeSimulation'
import { fetchProfile, PROFILE_PATH } from '@/api/endpoints/profile'
import { fetchRunway, RUNWAY_PATH } from '@/api/endpoints/runway'
import type { IncomeSimulationRequest, IncomeSimulationResponse, RunwayResponse } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { outcomeOf, type Outcome } from '@/composables/analysisOutcome'
import { useAnalysisWaitCoordinator, type ResourceSpec } from '@/composables/useAnalysisWaitCoordinator'
import { profileOutcomeOf } from '@/features/balance/useBalancePage'
import { useAuthStore } from '@/stores/auth'

export interface Simulation {
  result: IncomeSimulationResponse
  /** 계산 앞뒤로 같았던 재무정보 버전. 달라졌거나 확인하지 못했으면 null */
  etag: string | null
  /** 요청을 보낼 때 이미 받아 둔 기존 전망 */
  runwayBefore: RunwayResponse | null
}

/** none 결과 없음 / checking 기존 전망을 다시 받는 중 / matched 비교 가능 / mismatch 기준이 다름 / unavailable 기존 전망을 받지 못함 */
export type Comparison = 'none' | 'checking' | 'matched' | 'mismatch' | 'unavailable'

/** 두 응답이 함께 가진 값과 계산 기준이 모두 같은지. */
export function sameBasis(r: RunwayResponse, s: IncomeSimulationResponse): boolean {
  const a = r.forecast
  const b = s.forecast
  return (
    r.monthlyIncome === s.currentMonthlyIncome &&
    r.netCashflow === s.currentNetCashflow &&
    r.longTermMonthlyExpense === s.newRunway.longTermMonthlyExpense &&
    r.startDate === s.newRunway.startDate &&
    r.staleBalance === s.staleBalance &&
    a.source === b.source &&
    a.targetMonth === b.targetMonth &&
    a.resultTargetMonth === b.resultTargetMonth &&
    a.snapshotMonth === b.snapshotMonth &&
    a.dataAsOfDate === b.dataAsOfDate &&
    a.generatedAt === b.generatedAt &&
    a.dailyAverageScope === b.dailyAverageScope &&
    a.analysisIntegrity === b.analysisIntegrity
  )
}

const etagNow = () =>
  fetchProfile().then(
    (p) => p.etag,
    () => null,
  )

export function useIncomePage() {
  const auth = useAuthStore()
  const wait = useAnalysisWaitCoordinator({ canRequest: () => auth.isAuthenticated && auth.emailVerified === true })
  const profile = wait.add({ key: PROFILE_PATH, load: () => fetchProfile() })
  const runway = wait.add({ key: RUNWAY_PATH, load: fetchRunway })

  let serial = 0
  const spec = (body: IncomeSimulationRequest | null): ResourceSpec<Simulation> => ({
    key: `${INCOME_SIMULATION_PATH}#${serial}`,
    async load(signal) {
      if (body === null) throw new Error('no simulation')
      const runwayBefore = runway.data
      const before = await fetchProfile()
      const result = await simulateIncome(body, signal)
      const after = await etagNow()
      return { result, etag: before.etag === after ? after : null, runwayBefore }
    },
  })
  const simulation = shallowRef(wait.add(spec(null)))
  /** 지금 결과(또는 진행 중인 요청)의 조건 */
  const submitted = shallowRef<IncomeSimulationRequest | null>(null)

  // ── 기존 전망과의 비교 ──
  const comparison = ref<Comparison>('none')
  /** 비교가 확인된 기존 전망. 확인되지 않은 값은 결과 옆에 두지 않는다 */
  const baseline = shallowRef<RunwayResponse | null>(null)
  /** 기존 전망을 요청하기 전에 확인한 재무정보 버전 */
  let runwayEtag: string | null = null
  /** 지금 결과를 위해 기존 전망을 이미 다시 받았는지 */
  let reloaded = false
  let step = 0

  function resetComparison(): void {
    step += 1
    reloaded = false
    comparison.value = 'none'
    baseline.value = null
  }

  /** 결과나 기존 전망이 바뀔 때마다 처음부터 다시 판단한다. */
  async function compare(): Promise<void> {
    const my = ++step
    const s = simulation.value.data
    baseline.value = null
    if (s === null) {
      comparison.value = 'none'
      return
    }
    if (s.etag === null) {
      comparison.value = 'mismatch'
      return
    }
    if (runway.status === 'error') {
      comparison.value = 'unavailable'
      return
    }
    comparison.value = 'checking'
    const r = runway.data
    if (r === null || runway.requesting) return // 도착하면 다시 판단한다
    // 시뮬레이션을 보내기 전에 받아 둔 전망이면 이미 확인한 버전이고, 그 뒤에 받은 전망은 버전을 한 번 더 확인한다.
    const same = runwayEtag === s.etag && sameBasis(r, s.result) && (s.runwayBefore === r || (await etagNow()) === s.etag)
    if (my !== step) return
    if (same) {
      baseline.value = r
      comparison.value = 'matched'
    } else if (reloaded) comparison.value = 'mismatch'
    else {
      reloaded = true
      runwayEtag = s.etag
      void runway.load()
    }
  }

  watch(
    () => simulation.value.data,
    (s) => {
      reloaded = false
      // 계산에 쓴 재무정보가 화면에 있는 것과 다르면 화면도 새로 받는다.
      if (s && s.etag !== profile.data?.etag) profile.refresh()
    },
  )
  watch(() => [simulation.value.data, runway.data, runway.status, runway.requesting], compare)

  // ── 조회 ──
  const profileOutcome = computed(() => profileOutcomeOf(profile))
  const runwayOutcome = computed<Outcome>(() => (runway.status === 'idle' && profileOutcome.value !== 'ready' ? profileOutcome.value : outcomeOf(runway)))
  const simulationOutcome = computed<Outcome | 'idle'>(() => (simulation.value.status === 'idle' ? 'idle' : profileOutcomeOf(simulation.value)))

  async function start(): Promise<void> {
    if (!(await profile.load())) return
    if (profileOutcome.value !== 'ready') return
    runwayEtag = profile.data?.etag ?? null
    void runway.load()
  }

  /** 이 조건으로 비교한다. 처리 중이면 보내지 않는다. 분석 대기 중에는 조건이 바뀐 경우에만 새로 보낸다. */
  function submit(body: IncomeSimulationRequest): boolean {
    const now = simulation.value
    if (now.status === 'loading') return false
    if (now.status === 'waiting' && submitted.value !== null && sameRequest(submitted.value, body)) return now.check()
    if (now.blockedSeconds() > 0) return false
    serial += 1
    resetComparison()
    submitted.value = body
    simulation.value = wait.replace(now, spec(body))
    void simulation.value.load()
    return true
  }

  function clear(): void {
    resetComparison()
    submitted.value = null
  }
  const off = onSessionEnd(clear)
  onScopeDispose(() => {
    off()
    clear()
  })

  return { profile, runway, simulation, submitted, comparison, baseline, profileOutcome, runwayOutcome, simulationOutcome, wait, start, submit }
}

export function sameRequest(a: IncomeSimulationRequest, b: IncomeSimulationRequest): boolean {
  const flat = (r: IncomeSimulationRequest) => [r.requestedMonthlyIncome, r.targetSavings, r.payCycle ?? null, r.payday ?? null, r.payAnchorDate ?? null, ...(r.workDays ?? [])]
  return JSON.stringify(flat(a)) === JSON.stringify(flat(b))
}
