// 홈 대시보드 데이터(H01). 조회 순서와 상태만 맡고 표시는 하지 않는다. 화면 카드는 P7-6C에서 연결한다.
// - 재무정보·소비 요약·최근 거래·카테고리는 분석 대기와 관계없이 바로 조회한다.
// - 런웨이·일일 예산은 재무정보 조회가 끝난 뒤 요청하고, 재무정보가 없으면(404) 요청하지 않는다.
import { computed } from 'vue'
import { fetchDailyBudget, DAILY_BUDGET_PATH } from '@/api/endpoints/budget'
import { CATEGORIES_PATH, fetchCategories } from '@/api/endpoints/categories'
import { fetchProfile, PROFILE_PATH } from '@/api/endpoints/profile'
import { fetchRunway, RUNWAY_PATH } from '@/api/endpoints/runway'
import { fetchSpendingOverview, SPENDING_SUMMARY_PATH } from '@/api/endpoints/spending'
import { fetchRecentTransactions, RECENT_TRANSACTION_COUNT, TRANSACTIONS_PATH } from '@/api/endpoints/transactions'
import { isApiError } from '@/api/errors'
import { outcomeOf, overallOf, type Outcome } from '@/composables/analysisOutcome'
import { useAnalysisWaitCoordinator } from '@/composables/useAnalysisWaitCoordinator'
import { useAuthStore } from '@/stores/auth'

export function useHomeDashboard() {
  const auth = useAuthStore()
  const wait = useAnalysisWaitCoordinator({ canRequest: () => auth.isAuthenticated && auth.emailVerified === true })

  const profile = wait.add({ key: PROFILE_PATH, load: () => fetchProfile() })
  const runway = wait.add({ key: RUNWAY_PATH, load: fetchRunway })
  const budget = wait.add({ key: DAILY_BUDGET_PATH, load: fetchDailyBudget })
  const spending = wait.add({
    key: `${SPENDING_SUMMARY_PATH}?period=THIS_MONTH`,
    load: (signal) => fetchSpendingOverview('THIS_MONTH', signal),
    isPending: (s) => s.analysisPending,
  })
  const recent = wait.add({ key: `${TRANSACTIONS_PATH}?limit=${RECENT_TRANSACTION_COUNT}`, load: fetchRecentTransactions })
  const categories = wait.add({ key: CATEGORIES_PATH, load: () => fetchCategories() })

  const profileOutcome = computed<Outcome>(() => {
    const e = profile.error
    if (profile.status === 'error' && isApiError(e) && e.status === 404 && e.code === 'RESOURCE_NOT_FOUND') return 'profileRequired'
    return outcomeOf(profile)
  })

  /** 재무정보를 조회하고, 분석 결과를 요청해도 되는 경우에만 런웨이·일일 예산을 이어서 조회한다. */
  async function loadProfile(): Promise<void> {
    if (!(await profile.load())) return
    // 재무정보만 실패했으면 다른 카드는 유지한다(등록 여부는 서버가 다시 판정한다).
    if (profileOutcome.value !== 'ready' && profileOutcome.value !== 'failed') return
    for (const r of [runway, budget]) if (r.status === 'idle') void r.load()
  }

  function start(): void {
    void loadProfile()
    void spending.load()
    void recent.load()
    void categories.load()
  }

  /** 재무정보에 따라 정해지는 두 결과. 재무정보를 받지 못해 요청하지 않았으면 그 이유를 따른다. */
  const dependent = (r: typeof runway | typeof budget): Outcome =>
    r.status === 'idle' && profileOutcome.value !== 'ready' ? profileOutcome.value : outcomeOf(r)

  const outcomes = computed(() => ({
    profile: profileOutcome.value,
    runway: dependent(runway),
    budget: dependent(budget),
    spending: outcomeOf(spending),
    recent: outcomeOf(recent),
  }))
  /** 카테고리는 표시 이름 보조 자료라 전체 상태에 넣지 않는다. */
  const overall = computed(() => overallOf(Object.values(outcomes.value)))

  return { profile, runway, budget, spending, recent, categories, outcomes, overall, wait, start, retryProfile: loadProfile }
}
