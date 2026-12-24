// 이상 지출 S4 응답 검사(API §5.7).
import { describe, expect, it } from 'vitest'
import { parseSpendingAnomalies } from '../endpoints/spending'

const item = (over: Record<string, unknown> = {}) => ({
  transactionId: 812,
  transactedOn: '2026-11-18',
  description: '합성식당 단체',
  category: 'Restaurants',
  displayName: '외식',
  amount: 420_000,
  baselineStatus: 'AVAILABLE',
  baselineAverage: '13961.54',
  excessAmount: 406_038,
  baselineSize: 39,
  ...over,
})
const page = (over: Record<string, unknown> = {}) => ({
  period: 'LAST_MONTH',
  from: '2026-11-01',
  to: '2026-11-30',
  items: [item()],
  nextCursor: null,
  hasNext: false,
  analysisPending: false,
  analysisIntegrity: 'OK',
  ...over,
})
const none = { baselineAverage: null, excessAmount: null, baselineSize: null }
const parse = (data: unknown) => parseSpendingAnomalies(data, 'LAST_MONTH')

describe('이상 지출 응답', () => {
  it('값을 그대로 옮긴다', () => {
    const r = parse(page({ nextCursor: 'c', hasNext: true }))
    expect([r.nextCursor, r.items[0]!.excessAmount, r.items[0]!.baselineAverage]).toEqual(['c', 406_038, '13961.54'])
  })

  it.each(['ANALYSIS_PENDING', 'ANALYSIS_UNRESOLVED', 'INSUFFICIENT_BASELINE', 'BASELINE_CHANGED', 'SOMETHING_NEW'])('%s은 비교 값이 null이다', (baselineStatus) => {
    expect(parse(page({ items: [item({ baselineStatus, ...none })] })).items[0]!.excessAmount).toBeNull()
  })

  it.each([
    ['비교 가능인데 증가액이 없음', { items: [item(none)] }],
    ['비교할 수 없는데 증가액이 있음', { items: [item({ baselineStatus: 'ANALYSIS_PENDING' })] }],
    ['평균이 숫자', { items: [item({ baselineAverage: 13961.54 })] }],
    ['금액이 소수', { items: [item({ amount: 1.5 })] }],
    ['기간 밖 거래', { items: [item({ transactedOn: '2026-12-01' })] }],
    ['다른 기간의 응답', { period: 'THIS_MONTH' }],
    ['다음 쪽이 있다면서 커서가 없음', { hasNext: true }],
    ['시작일이 종료일보다 뒤', { from: '2026-12-01' }],
    ['목록이 없음', { items: null }],
    ['분석 상태가 없음', { analysisPending: undefined }],
  ])('거부: %s', (_, over) => {
    expect(() => parse(page(over))).toThrow('contract violation')
  })
})
