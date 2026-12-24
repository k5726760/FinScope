// 홈 대시보드 조회 모듈: 요청 모양과 응답 계약 검사(API §5.0·§5.2·§5.6·§5.8). 실제 API를 부르지 않는다.
import { AxiosHeaders, type InternalAxiosRequestConfig } from 'axios'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { ApiContractError, addDays, addMonths } from '@/api/contract'
import { analysisDay, fetchDailyBudget, parseDailyBudget } from '@/api/endpoints/budget'
import { parseForecastQuality } from '@/api/endpoints/forecastQuality'
import { fetchRunway, parseRunway } from '@/api/endpoints/runway'
import { fetchSpendingOverview, parseSpendingOverview } from '@/api/endpoints/spending'
import { fetchRecentTransactions } from '@/api/endpoints/transactions'
import { http } from '@/api/http'

type Over = Record<string, unknown>

const quality = (over: Over = {}) => ({
  source: 'ANALYTICS',
  fallbackReason: null,
  degraded: false,
  lowConfidence: false,
  dailyAverageScope: 'VARIABLE_ONLY',
  targetMonth: '2026-11',
  resultTargetMonth: '2026-11',
  snapshotMonth: null,
  dataAsOfDate: '2026-11-30',
  generatedAt: null,
  computedAt: '2026-12-23T10:00:00+09:00',
  analysisIntegrity: 'OK',
  forecastRefreshFailed: false,
  ...over,
})
const balances = (first = '2026-11', n = 60) => Array.from({ length: n }, (_, i) => ({ month: addMonths(first, i), endBalance: 1_000_000 - i }))
const runway = (over: Over = {}) => ({
  status: 'SUSTAINABLE',
  monthlyIncome: 2_500_000,
  longTermMonthlyExpense: 1_800_000,
  netCashflow: 700_000,
  startDate: '2026-12-01',
  depletionDate: null,
  depletionMonth: null,
  depletesBeyondHorizon: false,
  shortageDate: null,
  minBalance: -5,
  recoveryDate: null,
  runwayDays: null,
  runwayMonths: null,
  monthlyBalances: balances(),
  forecast: quality(),
  staleBalance: false,
  incomeBasis: 'CONFIRMED',
  expectedMonthlyIncome: null,
  expectedNetCashflow: null,
  ...over,
})
const DEPLETED = { status: 'DEPLETING', depletionDate: '2027-06-03', depletionMonth: '2027-06', runwayDays: 185, runwayMonths: '6.0' }
const day = (date: string, over: Over = {}) => ({ date, variableSpent: 10_000, remaining: 20_000, exceeded: false, ...over })
const week = (over: Over = {}) => [-6, -5, -4, -3, -2, -1, 0].map((n) => day(addDays('2026-11-30', n)!, over))
const budget = (over: Over = {}) => ({
  analysisDate: '2026-11-30',
  today: '2026-12-23',
  targetMonth: '2026-11',
  dailyBudget: 30_000,
  budgetBasis: 'CONFIRMED',
  days: week(),
  staleBalance: false,
  forecast: quality(),
  ...over,
})
const spending = (over: Over = {}) => ({
  period: 'THIS_MONTH',
  from: '2026-12-01',
  to: '2026-12-23',
  today: '2026-12-23',
  totalSpent: 30_000,
  fixedSpent: 10_000,
  variableSpent: 15_000,
  unclassifiedSpent: 5_000,
  anomalySpent: 0,
  anomalyCount: 0,
  incomeTotal: 0,
  netAmount: -30_000,
  categories: [
    { category: 'Groceries', displayName: '장보기', amount: 20_000, share: '66.67', count: 2 },
    { category: 'New', displayName: null, amount: 10_000, share: '33.33', count: 1 },
  ],
  monthlyTrend: ['2026-07', '2026-08', '2026-09', '2026-10', '2026-11', '2026-12'].map((month, i) => ({ month, totalSpent: i, partial: i === 5 })),
  observedDays: 20,
  periodDays: 23,
  analysisPending: true,
  analysisIntegrity: 'OK',
  computedAt: '2026-12-23T01:00:00.123456Z',
  ...over,
})

describe('날짜 도우미', () => {
  it('달·날짜를 연도와 윤년을 넘어 잇고 없는 날짜는 null이다', () => {
    expect(addMonths('2026-11', 2)).toBe('2027-01')
    expect(addMonths('2027-01', -1)).toBe('2026-12')
    expect(addDays('2028-02-28', 1)).toBe('2028-02-29')
    expect(addDays('2026-02-30', 0)).toBeNull()
  })
})

describe('예측 품질 객체', () => {
  it('실시간·스냅샷·단순 평균을 값 그대로 돌려준다', () => {
    const snapshot = quality({ source: 'SNAPSHOT', fallbackReason: 'ANALYTICS_OUTAGE', degraded: true, snapshotMonth: '2026-10', generatedAt: '2026-10-31T10:00:00+09:00' })
    const average = quality({ source: 'SIMPLE_AVERAGE', fallbackReason: 'INPUT_LIMIT', degraded: true, lowConfidence: true, dailyAverageScope: 'TOTAL_EXPENSE' })
    for (const q of [quality(), snapshot, average]) expect(parseForecastQuality(q)).toEqual(q)
  })

  it.each([
    ['모르는 source', { source: 'NEW' }],
    ['실시간인데 폴백 이유', { fallbackReason: 'INPUT_LIMIT' }],
    ['폴백인데 이유 없음', { source: 'SIMPLE_AVERAGE' }],
    ['스냅샷이 아닌데 생성 시각', { generatedAt: '2026-12-01T00:00:00+09:00' }],
    ['오프셋 없는 시각', { computedAt: '2026-12-23T10:00:00' }],
    ['없는 달', { targetMonth: '2026-13' }],
    ['빠진 필드', { forecastRefreshFailed: undefined }],
    ['모르는 정합성 값', { analysisIntegrity: 'COMPLETE' }],
  ])('%s이면 거부한다', (_, over) => {
    expect(parseForecastQuality(quality(over))).toBeNull()
  })
})

describe('런웨이 응답', () => {
  it('상태 네 가지와 음수 잔액·예상 소득을 바꾸지 않고 돌려준다', () => {
    for (const r of [
      runway(),
      runway({ status: 'CASH_SHORTAGE', shortageDate: '2026-12-10', recoveryDate: '2026-12-25' }),
      runway({ status: 'CASH_SHORTAGE', shortageDate: '2026-12-10' }),
      runway(DEPLETED),
      runway({ status: 'DEPLETING', depletesBeyondHorizon: true, netCashflow: -1 }),
      runway({ expectedMonthlyIncome: 0, expectedNetCashflow: -1_800_000 }),
    ])
      expect(parseRunway(r)).toEqual(r)
  })

  it('월별 잔액은 잔액 기준일이 속한 달부터 이어진 60개여야 한다(기준일이 말일이면 시작일은 다음 달)', () => {
    expect(parseRunway(runway()).monthlyBalances[0]!.month).toBe('2026-11')
    expect(parseRunway(runway()).startDate).toBe('2026-12-01')
    const gap = balances()
    gap[30] = gap[31]!
    for (const monthlyBalances of [balances('2026-11', 59), balances('2026-11', 61), balances('2026-12'), gap, [], null]) {
      expect(() => parseRunway(runway({ monthlyBalances }))).toThrow(ApiContractError)
    }
  })

  it.each([
    ['유지 상태에 소진일', { depletionDate: '2027-01-01' }],
    ['소진 상태에 소진일 없음', { ...DEPLETED, depletionDate: null }],
    ['소진 상태에 남은 기간 없음', { ...DEPLETED, runwayMonths: null }],
    ['기간 밖 소진인데 소진 정보', { ...DEPLETED, depletesBeyondHorizon: true }],
    ['유지 상태인데 기간 밖 소진', { depletesBeyondHorizon: true }],
    ['부족 상태에 부족일 없음', { status: 'CASH_SHORTAGE' }],
    ['유지 상태에 회복일', { recoveryDate: '2027-01-01' }],
    ['모르는 상태', { status: 'NEW' }],
    ['예상 소득만 있음', { expectedMonthlyIncome: 0 }],
    ['안전 정수 밖 금액', { minBalance: Number.MAX_SAFE_INTEGER + 1 }],
    ['금액이 null', { netCashflow: null }],
    ['숫자로 온 남은 개월', { ...DEPLETED, runwayMonths: 6 }],
    ['품질 객체 없음', { forecast: null }],
  ])('%s이면 거부한다', (_, over) => {
    expect(() => parseRunway(runway(over))).toThrow(ApiContractError)
  })
})

describe('일일 예산 응답', () => {
  it('정상·초과·0원과 예산 없음(null)을 구분해 그대로 돌려준다', () => {
    for (const b of [
      budget(),
      budget({ days: week({ remaining: -5_000, exceeded: true }) }),
      budget({ dailyBudget: 0, days: week({ remaining: -10_000 }) }),
      budget({ dailyBudget: null, days: week({ remaining: null, exceeded: null }) }),
    ])
      expect(parseDailyBudget(b)).toEqual(b)
  })

  it('기준일 값은 배열 위치가 아니라 날짜로 찾는다', () => {
    const b = parseDailyBudget(budget())
    b.days.reverse()
    expect(analysisDay(b).date).toBe('2026-11-30')
    expect(() => analysisDay({ ...b, days: [] })).toThrow(ApiContractError)
  })

  it.each([
    ['예산이 있는데 남은 예산 null', { days: week({ remaining: null }) }],
    ['예산이 없는데 남은 예산', { dailyBudget: null }],
    ['예산이 없는데 초과 판정', { dailyBudget: null, days: week({ remaining: null, exceeded: false }) }],
    ['6일', { days: week().slice(1) }],
    ['역순', { days: week().reverse() }],
    ['음수 예산', { dailyBudget: -1 }],
    ['소수 예산', { dailyBudget: 0.5 }],
    ['기준일과 다른 대상 월', { targetMonth: '2026-12' }],
    ['예산과 품질 객체의 대상 월이 다름', { forecast: quality({ targetMonth: '2026-10' }) }],
    ['모르는 산정 기준', { budgetBasis: 'NEW' }],
  ])('%s이면 거부한다', (_, over) => {
    expect(() => parseDailyBudget(budget(over))).toThrow(ApiContractError)
  })
})

describe('소비 요약 전체 응답', () => {
  it('카테고리 순서·비율 문자열·6개월을 그대로 돌려준다', () => {
    expect(parseSpendingOverview(spending(), 'THIS_MONTH')).toEqual(spending())
    expect(parseSpendingOverview(spending({ categories: [], totalSpent: 0 }), 'THIS_MONTH').categories).toEqual([])
  })

  it.each([
    ['미분류 금액 없음', { unclassifiedSpent: undefined }],
    ['숫자로 온 비율', { categories: [{ category: 'A', displayName: null, amount: 1, share: 100, count: 1 }] }],
    ['중복 카테고리', { categories: [spending().categories[0], spending().categories[0]] }],
    ['5개월', { monthlyTrend: spending().monthlyTrend.slice(1) }],
    ['이어지지 않은 달', { monthlyTrend: [...spending().monthlyTrend].reverse() }],
    ['모르는 정합성 값', { analysisIntegrity: 'COMPLETE' }],
    ['요청과 다른 기간', { period: 'LAST_MONTH' }],
    ['음수 건수', { anomalyCount: -1 }],
  ])('%s이면 거부한다', (_, over) => {
    expect(() => parseSpendingOverview(spending(over), 'THIS_MONTH')).toThrow(ApiContractError)
  })
})

describe('요청 모양', () => {
  const original = http.defaults.adapter
  let seen: InternalAxiosRequestConfig[] = []
  let body: unknown

  beforeEach(() => {
    seen = []
    http.defaults.adapter = async (config) => {
      seen.push(config)
      return { data: body, status: 200, statusText: '200', headers: new AxiosHeaders(), config, request: {} }
    }
  })
  afterEach(() => {
    http.defaults.adapter = original
  })

  it('경로와 쿼리가 계약과 같고 본문 없는 GET이다', async () => {
    body = runway()
    await fetchRunway()
    body = budget()
    await fetchDailyBudget()
    body = spending()
    await fetchSpendingOverview('THIS_MONTH')
    body = { items: [], nextCursor: null, hasNext: false }
    expect(await fetchRecentTransactions()).toEqual([])
    expect(seen.map((c) => [c.method, c.url, c.params, c.data])).toEqual([
      ['get', '/me/runway', undefined, undefined],
      ['get', '/me/budget/daily', undefined, undefined],
      ['get', '/me/spending/summary', { period: 'THIS_MONTH' }, undefined],
      ['get', '/me/transactions', { limit: 5 }, undefined],
    ])
  })

  it('200이어도 계약과 다르면 성공으로 돌려주지 않는다', async () => {
    body = {}
    await expect(fetchRunway()).rejects.toBeInstanceOf(ApiContractError)
    await expect(fetchDailyBudget()).rejects.toBeInstanceOf(ApiContractError)
    await expect(fetchSpendingOverview('THIS_MONTH')).rejects.toBeInstanceOf(ApiContractError)
    await expect(fetchRecentTransactions()).rejects.toBeInstanceOf(ApiContractError)
  })
})
