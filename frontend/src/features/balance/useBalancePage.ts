// 잔액 전망 데이터(B01, P7_FINAL_UI_SPEC §6.4). 조회 순서와 상태만 맡고 표시는 하지 않는다.
// - 재무정보를 먼저 조회하고, 등록되어 있을 때만(또는 재무정보 조회만 실패했을 때) 런웨이를 조회한다.
// - 예상 지출 상세는 처음 펼칠 때 한 번만 조회한다.
import { computed } from 'vue'
import { FORECAST_PATH, fetchForecast } from '@/api/endpoints/forecast'
import { fetchProfile, PROFILE_PATH } from '@/api/endpoints/profile'
import { fetchRunway, RUNWAY_PATH } from '@/api/endpoints/runway'
import { isApiError } from '@/api/errors'
import { outcomeOf, overallOf, type Outcome } from '@/composables/analysisOutcome'
import { useAnalysisWaitCoordinator, type AnalysisResource } from '@/composables/useAnalysisWaitCoordinator'
import { useAuthStore } from '@/stores/auth'

/** 재무정보 404는 실패가 아니라 미등록이다. */
export function profileOutcomeOf(r: Pick<AnalysisResource<unknown>, 'status' | 'error'>): Outcome {
  const e = r.error
  if (r.status === 'error' && isApiError(e) && e.status === 404 && e.code === 'RESOURCE_NOT_FOUND') return 'profileRequired'
  return outcomeOf(r)
}

export function useBalancePage() {
  const auth = useAuthStore()
  const wait = useAnalysisWaitCoordinator({ canRequest: () => auth.isAuthenticated && auth.emailVerified === true })
  const profile = wait.add({ key: PROFILE_PATH, load: () => fetchProfile() })
  const runway = wait.add({ key: RUNWAY_PATH, load: fetchRunway })
  const forecast = wait.add({ key: FORECAST_PATH, load: fetchForecast })

  const profileOutcome = computed(() => profileOutcomeOf(profile))

  async function start(): Promise<void> {
    if (!(await profile.load())) return
    if (profileOutcome.value !== 'ready' && profileOutcome.value !== 'failed') return
    if (runway.status === 'idle' || runway.status === 'error') void runway.load()
  }

  /** 상세를 펼침. 이미 요청했으면 다시 보내지 않는다. */
  function openForecast(): void {
    if (forecast.status === 'idle') void forecast.load()
  }

  const outcomes = computed(() => ({
    profile: profileOutcome.value,
    runway: runway.status === 'idle' && profileOutcome.value !== 'ready' ? profileOutcome.value : outcomeOf(runway),
  }))
  const overall = computed(() => overallOf(Object.values(outcomes.value)))

  return { profile, runway, forecast, outcomes, forecastOutcome: computed(() => outcomeOf(forecast)), overall, wait, start, openForecast }
}
