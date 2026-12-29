// 홈 카드의 표시 규칙: 예산 상태, 오래된 결과 안내, 상태 문장.
import { describe, expect, it } from 'vitest'
import type { DailyBudgetResponse, ForecastQuality } from '@/api/types'
import { budgetView, fitRatio, oldResultDate, qualityNotes, withoutShown } from '../display'
import { outlookSentence } from '../texts'

const forecast: ForecastQuality = {
  source: 'ANALYTICS',
  fallbackReason: null,
  degraded: false,
  lowConfidence: false,
  dailyAverageScope: 'VARIABLE_ONLY',
  targetMonth: '2026-12',
  resultTargetMonth: '2026-12',
  snapshotMonth: null,
  dataAsOfDate: '2026-12-23',
  generatedAt: null,
  computedAt: '2026-12-23T10:00:00+09:00',
  analysisIntegrity: 'OK',
  forecastRefreshFailed: false,
}

function budget(day: { variableSpent: number; remaining: number | null; exceeded: boolean }, over: Partial<DailyBudgetResponse> = {}): DailyBudgetResponse {
  const base = { analysisDate: '2026-12-23', today: '2026-12-23', dailyBudget: 10_000, forecast, ...over }
  return { ...base, days: [{ date: base.analysisDate, ...day }] } as DailyBudgetResponse
}

describe('일일 예산 상태', () => {
  it('정상: 막대는 사용한 비율만큼', () => {
    expect(budgetView(budget({ variableSpent: 2_500, remaining: 7_500, exceeded: false }))).toMatchObject({
      state: 'normal',
      title: '오늘의 예산',
      basis: null,
      remaining: 7_500,
      barWidth: 25,
    })
  })

  it('모두 사용·초과·0원·계산 불가를 서로 다른 상태로 나눈다', () => {
    expect(budgetView(budget({ variableSpent: 10_000, remaining: 0, exceeded: false }))).toMatchObject({ state: 'allUsed', barWidth: 100 })
    expect(budgetView(budget({ variableSpent: 15_000, remaining: -5_000, exceeded: true }))).toMatchObject({ state: 'exceeded', remaining: -5_000, barWidth: 100 })
    expect(budgetView(budget({ variableSpent: 3_000, remaining: -3_000, exceeded: true }, { dailyBudget: 0 }))).toMatchObject({
      state: 'zero',
      dailyBudget: 0,
      remaining: -3_000,
      barWidth: null,
    })
    expect(budgetView(budget({ variableSpent: 3_000, remaining: null, exceeded: false }, { dailyBudget: null }))).toMatchObject({
      state: 'unavailable',
      dailyBudget: null,
      spent: 3_000,
      reason: null,
      barWidth: null,
    })
  })

  it('초과는 서버 값으로만 정한다', () => {
    expect(budgetView(budget({ variableSpent: 15_000, remaining: 100, exceeded: false })).state).toBe('normal')
  })

  it('계산할 수 없는 이유는 서버 응답으로 알 수 있을 때만 적는다', () => {
    const none = { variableSpent: 0, remaining: null, exceeded: false }
    expect(budgetView(budget(none, { dailyBudget: null, forecast: { ...forecast, source: 'SIMPLE_AVERAGE' } })).reason).toBe('분석에 필요한 거래 정보가 부족합니다.')
    expect(budgetView(budget(none, { dailyBudget: null, forecast: { ...forecast, source: 'SNAPSHOT', snapshotMonth: '2026-11' } })).reason).toBe(
      '이번 달 분석 결과가 아직 없습니다.',
    )
  })

  it('기준일이 오늘이 아니면 제목과 기준일이 바뀐다', () => {
    expect(budgetView(budget({ variableSpent: 0, remaining: 10_000, exceeded: false }, { analysisDate: '2026-12-20' }))).toMatchObject({
      title: '일일 예산',
      basis: '2026.12.20 기준',
    })
  })
})

describe('분석 품질 안내', () => {
  const snap = (generatedAt: string) => oldResultDate({ source: 'SNAPSHOT', generatedAt, computedAt: '2026-12-23T10:00:00+09:00' })
  it('저장된 결과가 7일 이상 지났을 때만 만든 날을 준다', () => {
    expect(snap('2026-12-16T10:00:00+09:00')).toBe('2026.12.16')
    expect(snap('2026-12-16T10:00:01+09:00')).toBeNull()
    expect(oldResultDate(forecast)).toBeNull()
  })

  it('앞 카드와 같은 안내는 되풀이하지 않는다', () => {
    const a = { unresolved: true, oldDate: '2026.12.14' }
    expect(withoutShown(a, a)).toEqual({ unresolved: false, oldDate: null })
    expect(withoutShown(a, { unresolved: false, oldDate: null })).toEqual(a)
  })

  it('낮은 신뢰도는 서버 값 그대로 쓰고, 앞에서 알렸으면 그것만 뺀다', () => {
    expect(qualityNotes(forecast)).toEqual({ unresolved: false, low: false, oldDate: null })
    const both = qualityNotes({ ...forecast, lowConfidence: true, source: 'SNAPSHOT', generatedAt: '2026-12-14T10:00:00+09:00' })
    expect(both).toEqual({ unresolved: false, low: true, oldDate: '2026.12.14' })
    expect(withoutShown(both, { unresolved: false, low: true, oldDate: null })).toEqual({ unresolved: false, low: false, oldDate: '2026.12.14' })
    expect(withoutShown(both, { unresolved: false, low: false, oldDate: '2026.12.14' })).toEqual({ unresolved: false, low: true, oldDate: null })
  })
})

it('잔액 전망 문장은 상태마다 다르고 서버 날짜만 쓴다', () => {
  const r = { shortageDate: null, depletionDate: null, depletesBeyondHorizon: false }
  expect(outlookSentence({ ...r, status: 'SUSTAINABLE' })).toBe('현재 수입과 지출이 유지되면 잔액이 줄지 않을 것으로 예상됩니다.')
  expect(outlookSentence({ ...r, status: 'CASH_SHORTAGE', shortageDate: '2027-01-05' })).toBe('2027.01.05에 잔액이 부족해질 수 있습니다.')
  expect(outlookSentence({ ...r, status: 'DEPLETING', depletionDate: '2027-08-19' })).toBe('2027.08.19에 잔액이 소진될 것으로 예상됩니다.')
  expect(outlookSentence({ ...r, status: 'DEPLETING', depletesBeyondHorizon: true })).toBe('지출이 수입보다 많지만 앞으로 5년 안에는 잔액이 소진되지 않습니다.')
})

it('글자 크기 비율은 가장 긴 금액을 따르고 짧은 금액에서는 고정된다', () => {
  expect(fitRatio(['0원'])).toBe(6)
  expect(fitRatio([])).toBe(6)
  expect(fitRatio(['0원', '−999,999,999,999원'])).toBe(10.2)
})
