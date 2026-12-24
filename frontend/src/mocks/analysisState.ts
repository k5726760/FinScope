// 개발 전용 분석 상태(FINSCOPE_DEV_MOCK). 런웨이·일일 예산·소비 요약 Mock이 같은 분석 대기 상태를 쓰게 한다.
//
// 화면 확인용 시나리오(window.__FINSCOPE_DEV_MOCK__.setMockScenario({ analysis: ... })):
// - normal / slow(2.5초 지연)
// - pending: 계속 분석 중 / pendingThenReady: 계정별 첫 분석 조회부터 7초 뒤 완료
// - insufficient: 422 / dataChanged: 계속 409 / dataChangedOnce: 조회마다 첫 요청만 409
// - snapshot(어제) / snapshotOld(9일 전) / snapshotPrevious(직전 달, 예산 null) / simpleAverage(예산 null)
// - unresolved / refreshFailed / lowConfidence: 결과는 있고 품질 표시만 다름
// - shortage / depleting / depletingBeyond: 런웨이 상태(가짜 입력으로 만든 표시 확인용 값이며 재무정보 잔액과 맞지 않을 수 있다)
// - budgetExceeded / budgetAllUsed / budgetZero: 예산 기준일 상태
// - runwayError / budgetError: 한쪽만 500 / error: 둘 다 500 / network: 둘 다 연결 실패 / tooMany: 429(Retry-After 30, 방어 처리 확인용)
// - forecastError: 예상 지출 상세만 500 / simulationError: 소득 시뮬레이션만 500 / basisMismatch: 시뮬레이션 기준이 기존 전망과 계속 다름
// - statusUnavailable: 503 + Retry-After 30 / outOfRange: 422 AMOUNT_OUT_OF_RANGE
export type MockAnalysisScenario =
  | 'normal'
  | 'slow'
  | 'pending'
  | 'pendingThenReady'
  | 'insufficient'
  | 'dataChanged'
  | 'dataChangedOnce'
  | 'snapshot'
  | 'snapshotOld'
  | 'snapshotPrevious'
  | 'simpleAverage'
  | 'unresolved'
  | 'refreshFailed'
  | 'lowConfidence'
  | 'shortage'
  | 'depleting'
  | 'depletingBeyond'
  | 'budgetExceeded'
  | 'budgetAllUsed'
  | 'budgetZero'
  | 'runwayError'
  | 'budgetError'
  | 'error'
  | 'network'
  | 'tooMany'
  | 'forecastError'
  | 'simulationError'
  | 'basisMismatch'
  | 'statusUnavailable'
  | 'outOfRange'

export const MOCK_READY_AFTER_MS = 7_000

let scenario: MockAnalysisScenario = 'normal'
/** 계정(토큰)별 첫 분석 조회 시각. 다른 계정의 대기 상태와 섞이지 않는다. */
const firstAsked = new Map<string, number>()
const changedOnce = new Set<string>()

export function setMockAnalysisScenario(next: MockAnalysisScenario): void {
  scenario = next
  firstAsked.clear()
  changedOnce.clear()
}

export function mockAnalysisScenario(): MockAnalysisScenario {
  return scenario
}

export function mockAnalysisPending(token: string, now = Date.now()): boolean {
  if (scenario === 'pending') return true
  if (scenario !== 'pendingThenReady') return false
  const since = firstAsked.get(token) ?? now
  firstAsked.set(token, since)
  return now - since < MOCK_READY_AFTER_MS
}

export function mockAnalysisUnresolved(): boolean {
  return scenario === 'unresolved'
}

/** dataChanged는 항상, dataChangedOnce는 계정·경로마다 처음 한 번만 true. */
export function mockDataChanged(token: string, url: string): boolean {
  if (scenario === 'dataChanged') return true
  if (scenario !== 'dataChangedOnce' || changedOnce.has(`${token}|${url}`)) return false
  changedOnce.add(`${token}|${url}`)
  return true
}
