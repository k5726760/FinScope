// 조회 상태를 화면이 구분해야 하는 결과로 나눈다(P7_FINAL_UI_SPEC §6.8·§7.2, P7-6 계획 §3). 분기는 HTTP 상태와 code로만 한다.
import { isApiError } from '@/api/errors'
import type { ResourceStatus } from './useAnalysisWaitCoordinator'

export type Outcome =
  | 'loading' // 아직 요청하지 않았거나 처음 받는 중
  | 'ready'
  | 'waiting' // 분석 대기(503 ANALYSIS_IN_PROGRESS)
  | 'profileRequired' // 재무정보 미등록
  | 'insufficientData' // 거래 데이터 부족
  | 'limited' // 서버가 정한 시간 뒤 다시 시도(429, 일시적 503)
  | 'maintenance' // 점검 중
  | 'session' // 로그인·이메일 인증 처리로 화면이 바뀌는 중
  | 'failed'

const TEMPORARY = new Set(['RESOURCE_BUSY', 'SERVICE_STATUS_UNAVAILABLE'])

export function errorOutcome(e: unknown): Outcome {
  if (!isApiError(e)) return 'failed'
  if (e.isIgnorable) return 'loading'
  if (e.status === 401 || (e.status === 403 && e.code === 'EMAIL_NOT_VERIFIED')) return 'session'
  if (e.status === 422 && e.code === 'PROFILE_REQUIRED') return 'profileRequired'
  if (e.status === 422 && e.code === 'INSUFFICIENT_TRANSACTION_DATA') return 'insufficientData'
  if (e.status === 429 || (e.status === 503 && e.code !== null && TEMPORARY.has(e.code))) return 'limited'
  if (e.status === 503 && e.code === 'SERVICE_MAINTENANCE') return 'maintenance'
  return 'failed'
}

export function outcomeOf(r: { status: ResourceStatus; error: unknown }): Outcome {
  if (r.status === 'success') return 'ready'
  if (r.status === 'waiting') return 'waiting'
  if (r.status === 'error') return errorOutcome(r.error)
  return 'loading'
}

export type Overall = 'loading' | 'ready' | 'partialFailure' | 'totalFailure'

const FAILURES: readonly Outcome[] = ['failed', 'limited', 'maintenance']

/** 여러 조회를 합친 상태. 분석 대기·데이터 부족·재무정보 미등록은 실패로 세지 않는다. */
export function overallOf(outcomes: readonly Outcome[]): Overall {
  if (outcomes.includes('loading') || outcomes.includes('session')) return 'loading'
  const failed = outcomes.filter((o) => FAILURES.includes(o)).length
  if (failed === 0) return 'ready'
  return failed === outcomes.length ? 'totalFailure' : 'partialFailure'
}
