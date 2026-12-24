// 일일 예산 조회 (API §5.8). 남은 예산·초과 여부를 화면에서 계산하지 않는다. dailyBudget의 null(계산 불가)과 0은 다른 상태다.
import { ApiContractError, addDays, isDate, isNullable, isOneOf, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { DailyBudgetDay, DailyBudgetResponse } from '../types'
import { parseForecastQuality } from './forecastQuality'

export const DAILY_BUDGET_PATH = '/me/budget/daily'
const DAYS = 7
const BASES = ['CONFIRMED', 'EXPECTED_INCOME'] as const

function parseDays(v: unknown, analysisDate: string, hasBudget: boolean): DailyBudgetDay[] | null {
  if (!Array.isArray(v) || v.length !== DAYS) return null
  const out: DailyBudgetDay[] = []
  for (const [i, raw] of v.entries()) {
    if (!isRecord(raw) || !isDate(raw.date) || raw.date !== addDays(analysisDate, i - (DAYS - 1)) || !isSafeInt(raw.variableSpent)) return null
    const { remaining, exceeded } = raw
    if (hasBudget) {
      if (!isSafeInt(remaining) || typeof exceeded !== 'boolean') return null
      out.push({ date: raw.date, variableSpent: raw.variableSpent, remaining, exceeded })
    } else {
      if (remaining !== null || exceeded !== null) return null
      out.push({ date: raw.date, variableSpent: raw.variableSpent, remaining, exceeded })
    }
  }
  return out
}

export function parseDailyBudget(data: unknown): DailyBudgetResponse {
  const fail = () => new ApiContractError('daily budget')
  if (!isRecord(data)) throw fail()
  const r = data
  const { analysisDate, dailyBudget } = r
  if (!isDate(analysisDate) || !isDate(r.today) || r.targetMonth !== analysisDate.slice(0, 7)) throw fail()
  if (!isNullable(dailyBudget, isSafeInt) || (dailyBudget !== null && dailyBudget < 0)) throw fail()
  if (!isOneOf(r.budgetBasis, BASES) || typeof r.staleBalance !== 'boolean') throw fail()
  const days = parseDays(r.days, analysisDate, dailyBudget !== null)
  const forecast = parseForecastQuality(r.forecast)
  if (!days || !forecast || forecast.targetMonth !== r.targetMonth) throw fail()
  return {
    analysisDate,
    today: r.today,
    targetMonth: r.targetMonth,
    dailyBudget,
    budgetBasis: r.budgetBasis,
    days,
    staleBalance: r.staleBalance,
    forecast,
  }
}

/** 예산 기준일의 항목. 배열 위치가 아니라 날짜로 찾는다(검사를 통과한 응답에는 항상 있다). */
export function analysisDay(budget: DailyBudgetResponse): DailyBudgetDay {
  const day = budget.days.find((d) => d.date === budget.analysisDate)
  if (!day) throw new ApiContractError('daily budget')
  return day
}

export async function fetchDailyBudget(signal?: AbortSignal): Promise<DailyBudgetResponse> {
  const res = await request<unknown>('GET', DAILY_BUDGET_PATH, { signal })
  return parseDailyBudget(res.data)
}
