// 개발용 분석 Mock이 실제 계약 검사를 통과하는지(브라우저 Mock 확인의 전제). 실제 백엔드 검증이 아니다.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { analysisDay, parseDailyBudget } from '@/api/endpoints/budget'
import { parseRunway } from '@/api/endpoints/runway'
import { parseSpendingOverview } from '@/api/endpoints/spending'
import type { SpendingPeriod } from '@/api/types'
import { handleAnalysisMock } from '../analysisMocks'
import { setMockAnalysisScenario, type MockAnalysisScenario } from '../analysisState'
import { mockProfileOf, seedFinanceMocks } from '../financeMocks'
import { handleTransactionMock, setMockTransactionScenario } from '../transactionMocks'

const A = 'mock.user-a.dev'
const B = 'mock.user-b.dev'
const ADMIN = 'mock.admin.dev'
const get = (url: string, token: string | null = A, verified: boolean | null = true, maintenance = false) =>
  handleAnalysisMock('get', url, token, verified, maintenance)!
const runway = (token = A) => parseRunway(get('/me/runway', token).data)
const budget = (token = A) => parseDailyBudget(get('/me/budget/daily', token).data)
const s1 = (token = A, period: SpendingPeriod = 'THIS_MONTH') =>
  parseSpendingOverview(handleTransactionMock('get', '/me/spending/summary', { period }, token, true, false)!.data, period)
const code = (r: { data?: unknown }) => (r.data as { code: string }).code

beforeEach(() => {
  vi.useFakeTimers({ now: new Date('2026-12-23T03:00:00Z') })
  seedFinanceMocks()
  setMockAnalysisScenario('normal')
  setMockTransactionScenario('normal')
})
afterEach(() => {
  setMockAnalysisScenario('normal')
  setMockTransactionScenario('normal')
  vi.useRealTimers()
})

describe('개발용 분석 Mock', () => {
  it.each<MockAnalysisScenario>([
    'normal',
    'snapshot',
    'snapshotOld',
    'snapshotPrevious',
    'simpleAverage',
    'unresolved',
    'refreshFailed',
    'lowConfidence',
    'shortage',
    'depleting',
    'depletingBeyond',
    'budgetExceeded',
    'budgetAllUsed',
    'budgetZero',
  ])('%s: 런웨이·일일 예산·소비 요약이 모두 계약 검사를 통과한다', (s) => {
    setMockAnalysisScenario(s)
    for (const token of [A, ADMIN]) {
      expect(() => [runway(token), budget(token), s1(token)]).not.toThrow()
    }
  })

  it('잔액 기준일이 말일이거나 연도가 바뀌어도 60개월이 이어진다', () => {
    for (const now of ['2027-01-02T03:00:00Z', '2028-03-02T03:00:00Z']) {
      vi.setSystemTime(new Date(now))
      seedFinanceMocks()
      expect(runway().monthlyBalances[0]!.month).toBe(mockProfileOf(A)!.balanceAsOf.slice(0, 7))
    }
  })

  it('시나리오 이름과 실제 상태가 맞는다', () => {
    const under = (s: MockAnalysisScenario) => {
      setMockAnalysisScenario(s)
      return { runway: runway(), budget: budget() }
    }
    expect(under('normal').runway.status).toBe('SUSTAINABLE')
    expect(under('shortage').runway.status).toBe('CASH_SHORTAGE')
    expect(under('depleting').runway.depletionDate).not.toBeNull()
    expect(under('depletingBeyond').runway.depletesBeyondHorizon).toBe(true)
    expect(analysisDay(under('budgetExceeded').budget)).toMatchObject({ exceeded: true, remaining: -12_300 })
    expect(analysisDay(under('budgetAllUsed').budget)).toMatchObject({ exceeded: false, remaining: 0 })
    expect(under('budgetZero').budget.dailyBudget).toBe(0)
    const previous = under('snapshotPrevious').budget
    expect([previous.dailyBudget, previous.forecast.snapshotMonth]).toEqual([null, '2026-11'])
  })

  it('판정 순서: 인증 → 점검 → 이메일 인증 → 재무정보 → 분석 대기 → 거래 부족', () => {
    setMockAnalysisScenario('pending')
    expect(get('/me/runway', null, null).status).toBe(401)
    expect(code(get('/me/runway', A, false, true))).toBe('SERVICE_MAINTENANCE')
    expect(code(get('/me/runway', A, false))).toBe('EMAIL_NOT_VERIFIED')
    expect(code(get('/me/runway', B))).toBe('PROFILE_REQUIRED')
    const waiting = get('/me/runway')
    expect([waiting.status, code(waiting), waiting.headers]).toEqual([503, 'ANALYSIS_IN_PROGRESS', {}])
    setMockAnalysisScenario('insufficient')
    expect(code(get('/me/budget/daily'))).toBe('INSUFFICIENT_TRANSACTION_DATA')
    expect(handleAnalysisMock('get', '/me/forecast', A, true, false)).toBeNull()
  })

  it('pendingThenReady: 세 조회가 같은 시각에 풀리고 계정끼리 섞이지 않는다', () => {
    setMockAnalysisScenario('pendingThenReady')
    expect(s1().analysisPending).toBe(true)
    vi.advanceTimersByTime(6_999)
    expect(get('/me/runway').status).toBe(503)
    expect(get('/me/runway', ADMIN).status).toBe(503)
    vi.advanceTimersByTime(1)
    expect([get('/me/runway').status, get('/me/budget/daily').status, s1().analysisPending]).toEqual([200, 200, false])
    expect(get('/me/runway', ADMIN).status).toBe(503)
  })

  it('dataChangedOnce는 조회마다 첫 요청만 409, 한쪽 실패는 그 조회만 500', () => {
    setMockAnalysisScenario('dataChangedOnce')
    expect(['/me/runway', '/me/runway', '/me/budget/daily'].map((u) => get(u).status)).toEqual([409, 200, 409])
    setMockAnalysisScenario('budgetError')
    expect([get('/me/runway').status, get('/me/budget/daily').status]).toEqual([200, 500])
  })
})

describe('개발용 소비 요약 Mock', () => {
  it('지출 구성과 카테고리 합이 총지출과 같고 기간별로 계약을 지킨다', () => {
    for (const token of [A, B, ADMIN]) {
      for (const period of ['THIS_MONTH', 'LAST_MONTH', 'LAST_3_MONTHS', 'LAST_6_MONTHS'] as const) {
        const s = s1(token, period)
        expect(s.fixedSpent + s.variableSpent + s.unclassifiedSpent).toBe(s.totalSpent)
        expect(s.categories.reduce((n, x) => n + x.amount, 0)).toBe(s.totalSpent)
        expect(s.monthlyTrend[5]!.partial).toBe(period !== 'LAST_MONTH')
      }
    }
    expect(s1().monthlyTrend[5]!.totalSpent).toBe(s1().totalSpent)
    expect(s1(B)).toMatchObject({ totalSpent: 0, categories: [], observedDays: 0 })
  })

  it('표시 확인용 고정 합계도 계약을 지킨다', () => {
    for (const s of ['kpiMax', 'kpiMinNegative', 'kpi12Negative'] as const) {
      setMockTransactionScenario(s)
      const v = s1()
      expect([v.variableSpent, v.categories[0]!.share]).toEqual([v.totalSpent, '100.00'])
    }
  })
})
