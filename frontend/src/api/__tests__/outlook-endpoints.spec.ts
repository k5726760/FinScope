// 예상 지출·소득 시뮬레이션 응답 검사(API §5.1·§5.4). 계약과 다른 응답을 성공으로 처리하지 않는지 본다.
import { describe, expect, it } from 'vitest'
import type { IncomeSimulationRequest } from '@/api/types'
import { handleOutlookMock } from '@/mocks/analysisMocks'
import { setMockAnalysisScenario, type MockAnalysisScenario } from '@/mocks/analysisState'
import { ApiContractError } from '../contract'
import { parseForecast } from '../endpoints/forecast'
import { parseIncomeSimulation } from '../endpoints/incomeSimulation'

type Data = Record<string, unknown>
const TOKEN = 'mock.user-a.dev'
function reply(url: string, scenario: MockAnalysisScenario, body?: IncomeSimulationRequest): Data {
  setMockAnalysisScenario(scenario)
  const r = handleOutlookMock(body ? 'post' : 'get', url, TOKEN, true, false, body)
  setMockAnalysisScenario('normal')
  return structuredClone(r!.data) as Data
}
const forecast = (s: MockAnalysisScenario = 'normal') => reply('/me/forecast', s)
const simulation = (s: MockAnalysisScenario = 'normal') => reply('/me/income-simulations', s, { requestedMonthlyIncome: 3_000_000, targetSavings: null })

describe('예상 지출', () => {
  it('최상위의 품질 필드와 고정비 일정을 그대로 옮긴다', () => {
    const f = parseForecast(forecast())
    expect(f.quality).toMatchObject({ source: 'ANALYTICS', analysisIntegrity: 'OK' })
    expect(f.fixedSchedule).toEqual([
      { name: '월세', amount: 650_000, billingDay: 5 },
      { name: '휴대폰 요금', amount: 55_000, billingDay: 20 },
    ])
    expect(f.fixedMonthlyTotal).toBe(705_000)
    expect(f.variableDailyAverage).toMatch(/^\d+\.\d{2}$/)
    expect(f.totalDailyAverage).toBeNull()
  })
  it('간단 평균은 고정비 구분 불가로, 직전 달 결과는 이번 달 예상 null로 남긴다', () => {
    expect(parseForecast(forecast('simpleAverage'))).toMatchObject({ fixedBreakdownAvailable: false, fixedMonthlyTotal: null, fixedSchedule: [], variableDailyAverage: null })
    expect(parseForecast(forecast('snapshotPrevious')).predictedMonthlyExpense).toBeNull()
  })
  it.each<[string, Data]>([
    ['고정비 합계 없음', { fixedMonthlyTotal: null }],
    ['구분 불가인데 합계 있음', { fixedBreakdownAvailable: false }],
    ['일평균이 숫자', { variableDailyAverage: 25_085.71 }],
    ['범위와 다른 일평균', { variableDailyAverage: null, totalDailyAverage: '10.00' }],
    ['예상 지출이 소수', { predictedMonthlyExpense: 1.5 }],
    ['장기 지출 없음', { longTermMonthlyExpense: null }],
    ['결제일 32일', { fixedSchedule: [{ name: 'x', amount: 1, billingDay: 32 }] }],
    ['일정이 배열이 아님', { fixedSchedule: null }],
    ['품질 값이 다름', { source: 'OTHER' }],
  ])('거부: %s', (_, over) => {
    expect(() => parseForecast({ ...forecast(), ...over })).toThrow(ApiContractError)
  })
})

describe('소득 시뮬레이션', () => {
  it('계산 결과와 60개월 잔액을 그대로 옮기고 런웨이 조회에만 있는 필드는 요구하지 않는다', () => {
    const raw = simulation()
    const s = parseIncomeSimulation(raw)
    expect(s).toEqual(raw)
    expect(s.newRunway.monthlyBalances).toHaveLength(60)
    expect('incomeBasis' in s.newRunway).toBe(false)
  })
  it.each<[string, Data]>([
    ['변화 유형', { changeType: 'UP' }],
    ['저축 상태', { savingsStatus: null }],
    ['금액 없음', { extraDailyBudget: null }],
    ['금액이 문자열', { incomeChange: '1' }],
    ['안전 정수 밖', { newNetCashflow: 2 ** 53 }],
    ['감소액 묶음 없음', { requiredExpenseReduction: { toBreakEven: 0 } }],
    ['예상 소득 형식', { expectedMonthlyIncome: '0' }],
    ['품질 없음', { forecast: null }],
    ['새 전망 없음', { newRunway: null }],
  ])('거부: %s', (_, over) => {
    expect(() => parseIncomeSimulation({ ...simulation(), ...over })).toThrow(ApiContractError)
  })
  it('새 전망도 기존 런웨이와 같은 규칙으로 검사한다(59개월, 달 건너뜀, 상태와 날짜 불일치)', () => {
    const base = simulation()
    const run = base.newRunway as Data
    const balances = run.monthlyBalances as Data[]
    const bad: Data[] = [{ monthlyBalances: balances.slice(1) }, { monthlyBalances: [...balances.slice(0, 59), balances[0]] }, { status: 'DEPLETING' }, { shortageDate: '2027-01-01' }]
    for (const over of bad) expect(() => parseIncomeSimulation({ ...base, newRunway: { ...run, ...over } })).toThrow(ApiContractError)
  })
})
