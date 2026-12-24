// 소득 변화 시뮬레이션 (API §5.4). 서버가 저장하지 않는 계산이라 멱등 키가 없다. 화면에서 다시 계산하지 않고, 입력·결과를 로그에 남기지 않는다.
import { ApiContractError, isNullable, isOneOf, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { IncomeSimulationRequest, IncomeSimulationResponse } from '../types'
import { parseForecastQuality } from './forecastQuality'
import { parseRunwayResult } from './runway'

export const INCOME_SIMULATION_PATH = '/me/income-simulations'

const CHANGES = ['UNCHANGED', 'STOPPED', 'INCREASE', 'DECREASE'] as const
const SAVINGS = ['NO_TARGET', 'ACHIEVABLE', 'NOT_ACHIEVABLE'] as const
const AMOUNTS = [
  'currentMonthlyIncome',
  'requestedMonthlyIncome',
  'effectiveMonthlyIncome',
  'simulatedPayAmount',
  'incomeChange',
  'currentNetCashflow',
  'newNetCashflow',
  'existingDeficit',
  'newMonthlyDeficit',
  'targetSavings',
  'savingsShortfall',
  'monthlySurplusAfterSavings',
  'extraMonthlyBudget',
  'extraDailyBudget',
] as const

export function parseIncomeSimulation(data: unknown): IncomeSimulationResponse {
  const fail = () => new ApiContractError('income simulation')
  if (!isRecord(data)) throw fail()
  const amounts = {} as Record<(typeof AMOUNTS)[number], number>
  for (const k of AMOUNTS) {
    const v = data[k]
    if (!isSafeInt(v)) throw fail()
    amounts[k] = v
  }
  const { changeType, savingsStatus, requiredExpenseReduction: need, newRunway, expectedMonthlyIncome } = data
  if (!isOneOf(changeType, CHANGES) || !isOneOf(savingsStatus, SAVINGS) || typeof data.staleBalance !== 'boolean') throw fail()
  if (!isRecord(need) || !isSafeInt(need.toBreakEven) || !isSafeInt(need.toMeetSavings) || !isNullable(expectedMonthlyIncome, isSafeInt)) throw fail()
  const forecast = parseForecastQuality(data.forecast)
  const runway = forecast && isRecord(newRunway) ? parseRunwayResult(newRunway, forecast.targetMonth) : null
  if (!forecast || !runway) throw fail()
  return {
    ...amounts,
    changeType,
    savingsStatus,
    requiredExpenseReduction: { toBreakEven: need.toBreakEven, toMeetSavings: need.toMeetSavings },
    newRunway: runway,
    forecast,
    staleBalance: data.staleBalance,
    expectedMonthlyIncome,
  }
}

export async function simulateIncome(body: IncomeSimulationRequest, signal?: AbortSignal): Promise<IncomeSimulationResponse> {
  const res = await request<unknown>('POST', INCOME_SIMULATION_PATH, { data: body, signal })
  return parseIncomeSimulation(res.data)
}
