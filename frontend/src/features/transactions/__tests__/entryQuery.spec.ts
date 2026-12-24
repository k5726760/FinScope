// 주소로 받는 거래 내역 조건(P7-7 D6). 쓸 수 없는 값은 그 값만 기본값으로 둔다.
import { describe, expect, it } from 'vitest'
import { categorySpendingRoute, entryFromQuery, periodFromQuery } from '../filters'

const DEFAULT = { period: 'THIS_MONTH', type: 'ALL', category: '' }

describe('entryFromQuery', () => {
  it('소비 분석이 만든 주소를 그대로 읽는다', () => {
    const { query } = categorySpendingRoute('LAST_3_MONTHS', 'Food & Dining')
    expect(entryFromQuery(query)).toEqual({ period: 'LAST_3_MONTHS', type: 'EXPENSE', category: 'Food & Dining' })
  })

  it.each([
    ['없음', {}],
    ['빈 값', { period: '', type: '', category: '' }],
    ['값 없는 이름', { period: null, type: null, category: null }],
    ['모르는 값', { period: 'CUSTOM', type: 'expense', category: '   ' }],
    ['여러 개', { period: ['LAST_MONTH', 'THIS_MONTH'], type: ['EXPENSE'], category: ['a', 'b'] }],
    ['너무 긴 카테고리', { category: 'a'.repeat(51) }],
    ['제어 문자', { category: 'a\u0000b' }],
    ['객체 속성 이름', { period: 'constructor', type: '__proto__' }],
  ])('기본값: %s', (_, query) => {
    expect(entryFromQuery(query)).toEqual(DEFAULT)
  })

  it('하나가 잘못돼도 나머지는 쓴다', () => {
    expect(entryFromQuery({ period: 'WRONG', type: 'EXPENSE', category: '주거비' })).toEqual({ period: 'THIS_MONTH', type: 'EXPENSE', category: '주거비' })
    expect(entryFromQuery({ period: 'LAST_MONTH', category: 'a'.repeat(50) }).category).toHaveLength(50)
  })

  it('소비 분석의 기간도 같은 규칙으로 읽는다', () => {
    expect([periodFromQuery('LAST_MONTH'), periodFromQuery('CUSTOM'), periodFromQuery(['LAST_MONTH']), periodFromQuery(undefined)]).toEqual(['LAST_MONTH', null, null, null])
  })
})
