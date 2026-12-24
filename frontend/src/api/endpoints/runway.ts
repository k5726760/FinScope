// 런웨이 조회 (API §5.2). 잔액·날짜·상태를 계산하거나 보정하지 않는다. 계약과 다른 응답은 성공으로 처리하지 않는다.
import { ApiContractError, addMonths, isDate, isMonth, isNullable, isOneOf, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { MonthlyBalance, RunwayResponse, RunwayResult } from '../types'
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

/** 런웨이 계산 필드 검사. 조회 응답과 소득 시뮬레이션의 newRunway가 함께 쓴다. 계약과 다르면 null */
export function parseRunwayResult(r: Record<string, unknown>, firstMonth: string): RunwayResult | null {
  const { status, depletionDate, depletionMonth, shortageDate, recoveryDate, runwayDays, runwayMonths } = r
  if (!isOneOf(status, STATUSES) || typeof r.depletesBeyondHorizon !== 'boolean') return null
  if (!isSafeInt(r.monthlyIncome) || !isSafeInt(r.longTermMonthlyExpense) || !isSafeInt(r.netCashflow) || !isSafeInt(r.minBalance)) return null
  if (!isDate(r.startDate) || !isNullable(depletionDate, isDate) || !isNullable(depletionMonth, isMonth)) return null
  if (!isNullable(shortageDate, isDate) || !isNullable(recoveryDate, isDate)) return null
  if (!isNullable(runwayDays, isSafeInt) || !isNullable(runwayMonths, isMonthsText)) return null

  // 상태별 반환 값(SPEC §3.D): 해당 없는 값은 null, 해당하는 값은 있어야 한다.
  const depletes = status === 'DEPLETING' && !r.depletesBeyondHorizon
  if (r.depletesBeyondHorizon && status !== 'DEPLETING') return null
  if ([depletionDate, depletionMonth, runwayDays, runwayMonths].some((x) => (x !== null) !== depletes)) return null
  if ((shortageDate !== null) !== (status === 'CASH_SHORTAGE') || (recoveryDate !== null && status !== 'CASH_SHORTAGE')) return null

  const monthlyBalances = parseBalances(r.monthlyBalances, firstMonth)
  if (!monthlyBalances) return null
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
  }
}

export function parseRunway(data: unknown): RunwayResponse {
  const fail = () => new ApiContractError('runway')
  if (!isRecord(data)) throw fail()
  const r = data
  const { expectedMonthlyIncome, expectedNetCashflow } = r
  if (typeof r.staleBalance !== 'boolean') throw fail()
  if (r.incomeBasis !== 'CONFIRMED' || !isNullable(expectedMonthlyIncome, isSafeInt) || !isNullable(expectedNetCashflow, isSafeInt)) throw fail()
  if ((expectedMonthlyIncome === null) !== (expectedNetCashflow === null)) throw fail()
  const forecast = parseForecastQuality(r.forecast)
  const result = forecast && parseRunwayResult(r, forecast.targetMonth)
  if (!forecast || !result) throw fail()
  return {
    ...result,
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
