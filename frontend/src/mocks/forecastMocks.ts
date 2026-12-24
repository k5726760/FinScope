// 개발 전용 예상 지출 Mock(FINSCOPE_DEV_MOCK). 백엔드 응답(API §5.1)의 모양만 흉내 내며 실제 연동 검증이 아니다. 값은 모두 가짜다.
import { addDays, addMonths } from '@/api/contract'
import type { ProfileResponse, RunwayResponse } from '@/api/types'

/** 가짜 고정비(거래 Mock의 월세와 휴대폰 요금). 합계는 analysisMocks의 값과 같아야 한다. */
const FIXED = [
  { name: '월세', amount: 650_000, billingDay: 5 },
  { name: '휴대폰 요금', amount: 55_000, billingDay: 20 },
]

export function mockForecast(p: ProfileResponse, r: RunwayResponse, fixedTotal: number): Record<string, unknown> {
  const q = r.forecast
  const average = q.source === 'SIMPLE_AVERAGE'
  const days = Number((addDays(`${addMonths(q.targetMonth, 1)}-01`, -1) ?? '').slice(8, 10))
  const daily = Math.max(0, r.longTermMonthlyExpense - (average ? 0 : fixedTotal)) / 30.4375
  const expected = Math.ceil((average ? 0 : fixedTotal) + daily * days)
  return {
    ...q,
    asOfDate: p.balanceAsOf,
    basisStart: `${addMonths(q.targetMonth, -3)}-01`,
    basisEnd: addDays(`${q.targetMonth}-01`, -1),
    observedDays: 88,
    coverageRatio: '0.97',
    predictedMonthlyExpense: q.snapshotMonth === null ? expected : null,
    resultPredictedMonthlyExpense: expected,
    longTermMonthlyExpense: r.longTermMonthlyExpense,
    fixedBreakdownAvailable: !average,
    fixedMonthlyTotal: average ? null : fixedTotal,
    fixedSchedule: average ? [] : FIXED,
    variableDailyAverage: average ? null : daily.toFixed(2),
    totalDailyAverage: average ? daily.toFixed(2) : null,
    anomalyTotal: 0,
    staleBalance: p.staleBalance,
  }
}
