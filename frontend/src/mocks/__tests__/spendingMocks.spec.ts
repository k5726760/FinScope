// 이상 지출 Mock이 실제 응답 검사를 통과하고 소비 요약 Mock의 건수와 맞는지.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { parseSpendingAnomalies, parseSpendingOverview, SPENDING_PERIODS } from '@/api/endpoints/spending'
import { handleSpendingMock, setMockSpendingScenario } from '../spendingMocks'
import { handleTransactionMock } from '../transactionMocks'

const A = 'mock.user-a.dev'
const ask = (params: Record<string, unknown>, token: string | null = A) => handleSpendingMock('get', '/me/spending/anomalies', params, token, true, false)!

beforeEach(() => vi.useFakeTimers({ now: new Date('2026-12-24T03:00:00Z') }))
afterEach(() => {
  setMockSpendingScenario('normal')
  vi.useRealTimers()
})

describe('이상 지출 Mock', () => {
  it.each(SPENDING_PERIODS)('%s: 목록 전체가 소비 요약의 건수·금액과 같다', (period) => {
    const list = parseSpendingAnomalies(ask({ period, limit: 100 }).data, period)
    const s1 = parseSpendingOverview(handleTransactionMock('get', '/me/spending/summary', { period }, A, true, false)!.data, period)
    expect(list.items).toHaveLength(s1.anomalyCount)
    expect(list.items.reduce((sum, i) => sum + i.amount, 0)).toBe(s1.anomalySpent)
  })

  it('여러 쪽을 빠짐없이 한 번씩 준다', () => {
    setMockSpendingScenario('many')
    const ids: number[] = []
    for (let cursor: string | null = null, limit = 5; ; limit = 20) {
      const p = parseSpendingAnomalies(ask({ period: 'THIS_MONTH', limit, ...(cursor ? { cursor } : {}) }).data, 'THIS_MONTH')
      ids.push(...p.items.map((i) => i.transactionId))
      cursor = p.nextCursor
      if (cursor === null) break
    }
    expect([ids.length, new Set(ids).size]).toEqual([23, 23])
  })

  it('비교 상태 6가지와 잘못된 요청', () => {
    setMockSpendingScenario('baselines')
    expect(new Set(parseSpendingAnomalies(ask({ period: 'THIS_MONTH', limit: 20 }).data, 'THIS_MONTH').items.map((i) => i.baselineStatus)).size).toBe(6)
    expect([ask({ period: 'CUSTOM' }).status, ask({ period: 'THIS_MONTH', cursor: 'x' }).status, ask({ period: 'THIS_MONTH' }, null).status]).toEqual([400, 400, 401])
    expect(handleSpendingMock('get', '/me/spending/summary', {}, A, true, false)).toBeNull()
  })
})
