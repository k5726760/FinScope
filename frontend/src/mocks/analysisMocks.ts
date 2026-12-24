// 개발 전용 런웨이·일일 예산 Mock(FINSCOPE_DEV_MOCK). 백엔드 응답(API §5.0·§5.2·§5.8)의 모양·상태·판정 순서만 흉내 내며
// 실제 연동 검증이 아니다. 값은 모두 가짜 계정의 가짜 재무정보와 거래로 만든 개발용 값이고, 운영 빌드에는 포함되지 않는다.
// 시나리오 목록은 analysisState.ts에 있다.
import { addDays, addMonths } from '@/api/contract'
import type { DailyBudgetResponse, ForecastQuality, ProfileResponse, RunwayResponse } from '@/api/types'
import { kstToday } from '@/features/finance/kstDate'
import { mockAnalysisPending, mockAnalysisScenario, mockAnalysisUnresolved, mockDataChanged } from './analysisState'
import { mockProfileOf } from './financeMocks'
import { mockHasTransactions, mockVariableSpent, type TxMockReply } from './transactionMocks'

/** 가짜 고정비 합계(거래 Mock의 월세 + 휴대폰 요금). */
const FIXED_MONTHLY = 705_000
const MONTHS = 60

function err(status: number, code: string, message: string, headers: Record<string, string> = {}, delayMs = 300): TxMockReply {
  return { status, data: { code, message, timestamp: new Date().toISOString(), traceId: 'dev-mock-analysis' }, headers, delayMs }
}

function plusDays(date: string, n: number): string {
  return addDays(date, n) ?? date
}

/** 서버 일시 표시(KST 오프셋, 초 단위). */
function kstTime(ms: number): string {
  return `${new Date(ms + 9 * 3_600_000).toISOString().slice(0, 19)}+09:00`
}

function quality(asOf: string): ForecastQuality {
  const s = mockAnalysisScenario()
  const month = asOf.slice(0, 7)
  const snapshot = s === 'snapshot' || s === 'snapshotOld' || s === 'snapshotPrevious'
  const average = s === 'simpleAverage'
  const previous = s === 'snapshotPrevious' ? addMonths(month, -1) : null
  return {
    source: snapshot ? 'SNAPSHOT' : average ? 'SIMPLE_AVERAGE' : 'ANALYTICS',
    fallbackReason: snapshot || average ? 'ANALYTICS_OUTAGE' : null,
    degraded: snapshot || average,
    lowConfidence: average || s === 'lowConfidence',
    dailyAverageScope: average ? 'TOTAL_EXPENSE' : 'VARIABLE_ONLY',
    targetMonth: month,
    resultTargetMonth: previous ?? month,
    snapshotMonth: previous,
    dataAsOfDate: previous ? plusDays(`${month}-01`, -1) : asOf,
    generatedAt: snapshot ? kstTime(Date.now() - (s === 'snapshotOld' ? 9 : 1) * 86_400_000) : null,
    computedAt: kstTime(Date.now()),
    analysisIntegrity: mockAnalysisUnresolved() ? 'UNRESOLVED' : 'OK',
    forecastRefreshFailed: s === 'refreshFailed',
  }
}

/** SPEC §3.D와 같은 순서(지출 → 판정 → 급여)로 만든 가짜 60개월 잔액. */
function runway(p: ProfileResponse): RunwayResponse {
  const s = mockAnalysisScenario()
  const income = p.monthlyIncome
  const expense =
    s === 'depleting' ? Math.round(income * 1.3) + 100_000 : s === 'depletingBeyond' ? income + 10_000 : s === 'shortage' ? income : Math.round(income * 0.7)
  const start = s === 'shortage' ? 50_000 : p.currentBalance
  const net = income - expense
  const daily = Math.round(expense / 30.4375)
  const payday = p.payday ?? 25
  let balance = start
  let min = start
  let low: string | null = null
  let recovery: string | null = null
  const monthlyBalances: RunwayResponse['monthlyBalances'] = []
  let day = p.balanceAsOf
  while (monthlyBalances.length < MONTHS) {
    const next = plusDays(day, 1)
    if (next.slice(0, 7) !== day.slice(0, 7)) monthlyBalances.push({ month: day.slice(0, 7), endBalance: balance })
    if (monthlyBalances.length === MONTHS) break
    day = next
    balance -= daily
    if (balance <= 0 && low === null) low = day
    min = Math.min(min, balance)
    if (Number(day.slice(8, 10)) === payday) balance += income
    if (low !== null && recovery === null && balance > 0) recovery = day
  }
  const depletes = net < 0 && low !== null
  const days = depletes ? Math.round((Date.parse(low!) - Date.parse(p.balanceAsOf)) / 86_400_000) : null
  return {
    status: net < 0 ? 'DEPLETING' : low === null ? 'SUSTAINABLE' : 'CASH_SHORTAGE',
    monthlyIncome: income,
    longTermMonthlyExpense: expense,
    netCashflow: net,
    startDate: plusDays(p.balanceAsOf, 1),
    depletionDate: depletes ? low : null,
    depletionMonth: depletes ? low!.slice(0, 7) : null,
    depletesBeyondHorizon: net < 0 && low === null,
    shortageDate: net >= 0 ? low : null,
    minBalance: min,
    recoveryDate: net >= 0 ? recovery : null,
    runwayDays: days,
    runwayMonths: days === null ? null : (Math.floor((days * 100_000) / 304_375) / 10).toFixed(1),
    monthlyBalances,
    forecast: quality(p.balanceAsOf),
    staleBalance: p.staleBalance,
    incomeBasis: 'CONFIRMED',
    expectedMonthlyIncome: p.expectedMonthlyIncome,
    expectedNetCashflow: p.expectedMonthlyIncome === null ? null : p.expectedMonthlyIncome - expense,
  }
}

function dailyBudget(p: ProfileResponse, token: string): DailyBudgetResponse {
  const s = mockAnalysisScenario()
  const asOf = p.balanceAsOf
  const month = asOf.slice(0, 7)
  const daysInMonth = Number(plusDays(`${addMonths(month, 1)}-01`, -1).slice(8, 10))
  const income = p.expectedMonthlyIncome ?? p.monthlyIncome
  const available = Math.max(0, income - FIXED_MONTHLY - p.targetSavings)
  const budget = s === 'simpleAverage' || s === 'snapshotPrevious' ? null : s === 'budgetZero' ? 0 : Math.floor(available / daysInMonth)
  const days = [-6, -5, -4, -3, -2, -1, 0].map((n) => {
    const date = plusDays(asOf, n)
    let spent = mockVariableSpent(token, date)
    if (n === 0 && budget !== null) {
      if (s === 'budgetExceeded') spent = budget + 12_300
      if (s === 'budgetAllUsed') spent = budget
    }
    return { date, variableSpent: spent, remaining: budget === null ? null : budget - spent, exceeded: budget === null ? null : budget > 0 && spent > budget }
  })
  return {
    analysisDate: asOf,
    today: kstToday(),
    targetMonth: month,
    dailyBudget: budget,
    budgetBasis: p.expectedMonthlyIncome === null ? 'CONFIRMED' : 'EXPECTED_INCOME',
    days,
    staleBalance: p.staleBalance,
    forecast: quality(asOf),
  }
}

/** 런웨이·일일 예산 API면 응답을, 아니면 null. token = 인증된 가짜 계정의 토큰. */
export function handleAnalysisMock(method: string, url: string, token: string | null, emailVerified: boolean | null, maintenanceOn: boolean): TxMockReply | null {
  const isRunway = url === '/me/runway'
  if (!isRunway && url !== '/me/budget/daily') return null
  if (method.toLowerCase() !== 'get') return err(405, 'METHOD_NOT_ALLOWED', '지원하지 않는 요청입니다.')
  if (token === null || emailVerified === null) return err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
  if (maintenanceOn) return err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', { 'retry-after': '600' })
  if (!emailVerified) return err(403, 'EMAIL_NOT_VERIFIED', '이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.')

  const s = mockAnalysisScenario()
  const delayMs = s === 'slow' ? 2500 : 300
  if (s === 'network') return { status: 0, network: true, delayMs }
  if (s === 'statusUnavailable') {
    return err(503, 'SERVICE_STATUS_UNAVAILABLE', '서비스 상태를 확인할 수 없어 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '30' })
  }
  if (s === 'tooMany') return err(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '30' })
  if (s === 'error' || s === (isRunway ? 'runwayError' : 'budgetError')) return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다.')

  // 서버 판정 순서: 재무정보 → 분석 대기 → 거래 부족 → 조회 중 변경
  const profile = mockProfileOf(token)
  if (!profile) return err(422, 'PROFILE_REQUIRED', '재무 프로필을 먼저 등록하세요.')
  if (mockAnalysisPending(token)) return err(503, 'ANALYSIS_IN_PROGRESS', '거래 내역을 분석하고 있습니다.')
  if (s === 'insufficient' || !mockHasTransactions(token)) {
    return err(422, 'INSUFFICIENT_TRANSACTION_DATA', '분석을 하려면 최소 30일의 거래 데이터가 필요합니다.')
  }
  if (mockDataChanged(token, url)) return err(409, 'DATA_CHANGED', '조회하는 동안 데이터가 바뀌었습니다. 다시 조회해 주세요.')
  if (s === 'outOfRange') return err(422, 'AMOUNT_OUT_OF_RANGE', '계산 결과가 표시할 수 있는 금액 범위를 넘었습니다.')
  return { status: 200, data: isRunway ? runway(profile) : dailyBudget(profile, token), delayMs }
}
