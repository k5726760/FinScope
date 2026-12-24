// 런웨이 조회 (API §5.2). 잔액·날짜·상태를 계산하거나 보정하지 않는다. 계약과 다른 응답은 성공으로 처리하지 않는다.
import { ApiContractError, addMonths, isDate, isMonth, isNullable, isOneOf, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { MonthlyBalance, RunwayResponse } from '../types'
import { parseForecastQuality } from './forecastQuality'

export const RUNWAY_PATH = '/me/runway'
/** 월별 잔액 개수(잔액 기준일이 속한 달부터, SPEC §3.D) */
export const RUNWAY_MONTHS = 60

const STATUSES = ['SUSTAINABLE', 'CASH_SHORTAGE', 'DEPLETING'] as const

function isMonthsText(v: unknown): v is string {
  return typeof v === 'string' && /^\d+\.\d$/.test(v)
}

function parseBalances(v: unknown, firstMonth: string): MonthlyBalance[] | null {
  if (!Array.isArray(v) || v.length !== RUNWAY_MONTHS) return null
  const out: MonthlyBalance[] = []
  for (const [i, raw] of v.entries()) {
    if (!isRecord(raw) || raw.month !== addMonths(firstMonth, i) || !isSafeInt(raw.endBalance)) return null
    out.push({ month: raw.month, endBalance: raw.endBalance })
  }
  return out
}

export function parseRunway(data: unknown): RunwayResponse {
  const fail = () => new ApiContractError('runway')
  if (!isRecord(data)) throw fail()
  const r = data
  const { status, depletionDate, depletionMonth, shortageDate, recoveryDate, runwayDays, runwayMonths, expectedMonthlyIncome, expectedNetCashflow } = r
  if (!isOneOf(status, STATUSES) || typeof r.depletesBeyondHorizon !== 'boolean' || typeof r.staleBalance !== 'boolean') throw fail()
  if (!isSafeInt(r.monthlyIncome) || !isSafeInt(r.longTermMonthlyExpense) || !isSafeInt(r.netCashflow) || !isSafeInt(r.minBalance)) throw fail()
  if (!isDate(r.startDate) || !isNullable(depletionDate, isDate) || !isNullable(depletionMonth, isMonth)) throw fail()
  if (!isNullable(shortageDate, isDate) || !isNullable(recoveryDate, isDate)) throw fail()
  if (!isNullable(runwayDays, isSafeInt) || !isNullable(runwayMonths, isMonthsText)) throw fail()
  if (r.incomeBasis !== 'CONFIRMED' || !isNullable(expectedMonthlyIncome, isSafeInt) || !isNullable(expectedNetCashflow, isSafeInt)) throw fail()
  if ((expectedMonthlyIncome === null) !== (expectedNetCashflow === null)) throw fail()

  // 상태별 반환 값(SPEC §3.D): 해당 없는 값은 null, 해당하는 값은 있어야 한다.
  const depletes = status === 'DEPLETING' && !r.depletesBeyondHorizon
  if (r.depletesBeyondHorizon && status !== 'DEPLETING') throw fail()
  if ([depletionDate, depletionMonth, runwayDays, runwayMonths].some((x) => (x !== null) !== depletes)) throw fail()
  if ((shortageDate !== null) !== (status === 'CASH_SHORTAGE') || (recoveryDate !== null && status !== 'CASH_SHORTAGE')) throw fail()

  const forecast = parseForecastQuality(r.forecast)
  const monthlyBalances = forecast && parseBalances(r.monthlyBalances, forecast.targetMonth)
  if (!forecast || !monthlyBalances) throw fail()
  return {
    status,
    monthlyIncome: r.monthlyIncome,
    longTermMonthlyExpense: r.longTermMonthlyExpense,
    netCashflow: r.netCashflow,
    startDate: r.startDate,
    depletionDate,
    depletionMonth,
    depletesBeyondHorizon: r.depletesBeyondHorizon,
    shortageDate,
    minBalance: r.minBalance,
    recoveryDate,
    runwayDays,
    runwayMonths,
    monthlyBalances,
    forecast,
    staleBalance: r.staleBalance,
    incomeBasis: 'CONFIRMED',
    expectedMonthlyIncome,
    expectedNetCashflow,
  }
}

export async function fetchRunway(signal?: AbortSignal): Promise<RunwayResponse> {
  const res = await request<unknown>('GET', RUNWAY_PATH, { signal })
  return parseRunway(res.data)
}
