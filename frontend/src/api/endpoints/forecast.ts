// 예상 지출 조회 (API §5.1). 값을 계산하거나 채우지 않는다. 계약과 다른 응답은 성공으로 처리하지 않는다.
import { ApiContractError, isNullable, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { FixedExpense, ForecastResponse } from '../types'
import { parseForecastQuality } from './forecastQuality'

export const FORECAST_PATH = '/me/forecast'

/** 소수 둘째 자리까지의 0 이상 10진수 문자열(AGENTS §1.2) */
function isAverage(v: unknown): v is string {
  return typeof v === 'string' && /^\d+(\.\d{1,2})?$/.test(v)
}

function parseSchedule(v: unknown): FixedExpense[] | null {
  if (!Array.isArray(v)) return null
  const out: FixedExpense[] = []
  for (const raw of v) {
    if (!isRecord(raw) || typeof raw.name !== 'string' || !isSafeInt(raw.amount) || !isSafeInt(raw.billingDay)) return null
    if (raw.billingDay < 1 || raw.billingDay > 31) return null
    out.push({ name: raw.name, amount: raw.amount, billingDay: raw.billingDay })
  }
  return out
}

export function parseForecast(data: unknown): ForecastResponse {
  const fail = () => new ApiContractError('forecast')
  if (!isRecord(data)) throw fail()
  const { predictedMonthlyExpense, longTermMonthlyExpense, fixedBreakdownAvailable, fixedMonthlyTotal, variableDailyAverage, totalDailyAverage } = data
  // 예측 응답은 품질 필드가 최상위에 있다.
  const quality = parseForecastQuality(data)
  const fixedSchedule = parseSchedule(data.fixedSchedule)
  if (!quality || !fixedSchedule || typeof fixedBreakdownAvailable !== 'boolean') throw fail()
  if (!isNullable(predictedMonthlyExpense, isSafeInt) || !isSafeInt(longTermMonthlyExpense) || !isNullable(fixedMonthlyTotal, isSafeInt)) throw fail()
  if (!isNullable(variableDailyAverage, isAverage) || !isNullable(totalDailyAverage, isAverage)) throw fail()
  // 구분할 수 없으면 고정비 합계는 null, 일평균은 범위에 맞는 하나만 있다.
  if ((fixedMonthlyTotal === null) === fixedBreakdownAvailable) throw fail()
  const variable = quality.dailyAverageScope === 'VARIABLE_ONLY'
  if ((variableDailyAverage !== null) !== variable || (totalDailyAverage !== null) === variable) throw fail()
  return {
    predictedMonthlyExpense,
    longTermMonthlyExpense,
    fixedBreakdownAvailable,
    fixedMonthlyTotal,
    fixedSchedule,
    variableDailyAverage,
    totalDailyAverage,
    quality,
  }
}

export async function fetchForecast(signal?: AbortSignal): Promise<ForecastResponse> {
  const res = await request<unknown>('GET', FORECAST_PATH, { signal })
  return parseForecast(res.data)
}
