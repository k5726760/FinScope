import { describe, expect, it } from 'vitest'
import { ApiContractError } from '@/api/contract'
import { parseCategories } from '@/api/endpoints/categories'
import { parseSpendingSummary } from '@/api/endpoints/spending'
import { parseTransactionPage, toParams } from '@/api/endpoints/transactions'
import type { CategoryItem, SpendingSummary, TransactionItem } from '@/api/types'
import { ApiError } from '@/api/errors'
import { formatWon } from '@/utils/format'
import { amountSegments, amountTone, categoryLabel, KPI_FIT_BASE, kpiFitRatio, rowTags, signedAmount, typeLabel } from '../display'
import { advancedCount, emptyAdvanced, expenseTypeUsable, hasActiveFilter, toQuery } from '../filters'
import { toTxFeedback } from '../feedback'
import { TX_TEXT } from '../texts'
import { matchSummary, monthRange, validateRange } from '../period'

function tx(over: Partial<TransactionItem> = {}): TransactionItem {
  return {
    id: 1,
    transactedOn: '2026-12-01',
    description: '가맹점',
    amount: 10_000,
    txType: 'EXPENSE',
    entryKind: 'NORMAL',
    category: 'Shopping',
    accountName: null,
    source: 'CSV',
    expenseType: 'VARIABLE',
    isExcluded: false,
    exclusionReason: null,
    isAnomaly: false,
    editable: false,
    version: 0,
    ...over,
  }
}

function summary(over: Partial<SpendingSummary> = {}): SpendingSummary {
  return {
    period: 'THIS_MONTH',
    from: '2026-12-01',
    to: '2026-12-22',
    today: '2026-12-22',
    incomeTotal: 0,
    totalSpent: 0,
    netAmount: 0,
    analysisPending: false,
    computedAt: '2026-12-22T10:00:00+09:00',
    ...over,
  }
}

const rawSummary = (over: Record<string, unknown> = {}) => ({
  period: 'LAST_MONTH',
  from: '2026-11-01',
  to: '2026-11-30',
  today: '2026-12-22',
  totalSpent: 1_250_000,
  incomeTotal: 2_500_000,
  netAmount: 1_250_000,
  analysisPending: false,
  computedAt: '2026-12-22T10:00:00+09:00',
  categories: [],
  ...over,
})

describe('직접 선택 기간 검사', () => {
  it('시작일·종료일이 비었거나 없는 날짜면 거부한다', () => {
    expect(validateRange('', '2026-12-01')).toBe('fromRequired')
    expect(validateRange('2026-02-30', '2026-03-01')).toBe('fromInvalid')
    expect(validateRange('2026-02-01', '')).toBe('toRequired')
    expect(validateRange('2026-02-01', '2026-13-01')).toBe('toInvalid')
  })

  it('시작일이 종료일보다 뒤면 거부하고 같은 날은 허용한다', () => {
    expect(validateRange('2026-12-02', '2026-12-01')).toBe('order')
    expect(validateRange('2026-12-01', '2026-12-01')).toBeNull()
    expect(validateRange('2025-12-31', '2026-01-01')).toBeNull()
  })

  it('월 선택은 그 달 1일~말일(윤년 2월 포함)', () => {
    expect(monthRange('2028-02')).toEqual({ from: '2028-02-01', to: '2028-02-29' })
    expect(monthRange('2026-02')).toEqual({ from: '2026-02-01', to: '2026-02-28' })
    expect(monthRange('2026-12')).toEqual({ from: '2026-12-01', to: '2026-12-31' })
    expect(monthRange('2026-13')).toBeNull()
    expect(monthRange('')).toBeNull()
  })
})

describe('직접 선택 KPI 매칭', () => {
  it('기간이 정확히 같은 S1만 쓴다', () => {
    const last = summary({ period: 'LAST_MONTH', from: '2026-11-01', to: '2026-11-30' })
    expect(matchSummary([last], { from: '2026-11-01', to: '2026-11-30' })).toBe(last)
    expect(matchSummary([last], { from: '2026-11-01', to: '2026-11-29' })).toBeNull()
    expect(matchSummary([last], { from: '2026-11-02', to: '2026-11-30' })).toBeNull()
    expect(matchSummary([], { from: '2026-11-01', to: '2026-11-30' })).toBeNull()
  })

  it('서버 날짜가 바뀐 뒤에는 이전 날짜에 받은 S1을 쓰지 않는다', () => {
    const old = summary({ period: 'THIS_MONTH', from: '2026-12-01', to: '2026-12-21', today: '2026-12-21' })
    const fresh = summary({ period: 'LAST_MONTH', from: '2026-11-01', to: '2026-11-30', today: '2026-12-22' })
    expect(matchSummary([old, fresh], { from: '2026-12-01', to: '2026-12-21' })).toBeNull()
    expect(matchSummary([old, fresh], { from: '2026-11-01', to: '2026-11-30' })).toBe(fresh)
  })
})

describe('필터 → 목록 쿼리', () => {
  it('기간은 받은 그대로, 빈 필터는 보내지 않는다', () => {
    expect(toQuery({ from: '2026-11-01', to: '2026-11-30' }, 'ALL', emptyAdvanced())).toEqual({ from: '2026-11-01', to: '2026-11-30' })
  })

  it('유형·분류·카테고리·이상 지출·검색어(앞뒤 공백 제거)·제외 포함', () => {
    const q = toQuery({ from: 'a', to: 'b' }, 'EXPENSE', {
      expenseType: 'FIXED',
      category: 'Restaurants',
      isAnomaly: 'false',
      q: '  카페  ',
      includeExcluded: true,
    })
    expect(q).toEqual({ from: 'a', to: 'b', txType: 'EXPENSE', expenseType: 'FIXED', category: 'Restaurants', isAnomaly: false, includeExcluded: true, q: '카페' })
  })

  it('공백만 있는 검색어는 필터가 아니다', () => {
    const f = { ...emptyAdvanced(), q: '   ' }
    expect(toQuery({ from: 'a', to: 'b' }, 'ALL', f).q).toBeUndefined()
    expect(advancedCount(f)).toBe(0)
    expect(hasActiveFilter('ALL', f)).toBe(false)
    expect(hasActiveFilter('INCOME', f)).toBe(true)
  })

  it('요청 파라미터: limit·기간 항상, 커서는 있을 때만', () => {
    expect(toParams({ from: 'a', to: 'b' }, null, 50)).toEqual({ limit: 50, from: 'a', to: 'b' })
    expect(toParams({ from: 'a', to: 'b', isAnomaly: false }, 'c1', 50)).toEqual({ limit: 50, from: 'a', to: 'b', cursor: 'c1', isAnomaly: false })
  })
})

describe('거래 한 줄 표시', () => {
  it('수입 +·지출 −, 취소 행과 모르는 유형은 부호·색 없이', () => {
    expect(amountTone(tx({ txType: 'INCOME' }))).toBe('income')
    expect(signedAmount(tx({ txType: 'INCOME', amount: 500 }))).toEqual({ value: 500, showPlus: true })
    expect(signedAmount(tx({ txType: 'EXPENSE', amount: 500 }))).toEqual({ value: -500, showPlus: false })
    expect(amountTone(tx({ entryKind: 'REFUND' }))).toBe('plain')
    expect(signedAmount(tx({ entryKind: 'REFUND', amount: 500 }))).toEqual({ value: 500, showPlus: false })
    expect(amountTone(tx({ txType: 'TRANSFER' }))).toBe('plain')
    expect(amountTone(tx({ entryKind: 'UNKNOWN' }))).toBe('plain')
  })

  it('카테고리는 서버 목록의 표시명, 목록에 없거나 표시명이 없으면 코드 그대로', () => {
    const cats: CategoryItem[] = [
      { code: 'Restaurants', displayName: '외식' },
      { code: 'Music', displayName: null },
    ]
    expect(categoryLabel('Restaurants', cats)).toBe('외식')
    expect(categoryLabel('Music', cats)).toBe('Music')
    expect(categoryLabel('Pet Supplies', cats)).toBe('Pet Supplies')
    expect(categoryLabel('Restaurants', [])).toBe('Restaurants')
  })

  it('직접 입력·취소·집계 제외 사유는 글자로, 모르는 사유는 사유 없이', () => {
    expect(rowTags(tx({ source: 'MANUAL' }))).toEqual(['직접 입력'])
    expect(rowTags(tx({ entryKind: 'REFUND', isExcluded: true, exclusionReason: 'REFUND_MATCHED' }))).toEqual(['취소 거래'])
    expect(rowTags(tx({ isExcluded: true, exclusionReason: 'CARD_PAYMENT' }))).toEqual(['카드 대금 · 집계 제외'])
    expect(rowTags(tx({ isExcluded: true, exclusionReason: 'SOMETHING_NEW' }))).toEqual(['집계 제외'])
    expect(rowTags(tx())).toEqual([])
  })
})

describe('응답 계약 검사', () => {
  const item = (over: Record<string, unknown> = {}) => ({ ...tx(), classificationReason: null, isUserOverridden: false, anomalyScore: null, ...over })

  it('정상 목록은 그대로, hasNext=false면 커서를 버린다', () => {
    const page = parseTransactionPage({ items: [item()], nextCursor: null, hasNext: false })
    expect(page.items).toHaveLength(1)
    expect(page.items[0]!.amount).toBe(10_000)
    expect(parseTransactionPage({ items: [], nextCursor: 'x', hasNext: false }).nextCursor).toBeNull()
  })

  it('금액이 정수가 아니거나 필드가 빠지면 성공으로 처리하지 않는다', () => {
    expect(() => parseTransactionPage({ items: [item({ amount: 1.5 })], nextCursor: null, hasNext: false })).toThrow(ApiContractError)
    expect(() => parseTransactionPage({ items: [item({ amount: '1000' })], nextCursor: null, hasNext: false })).toThrow(ApiContractError)
    expect(() => parseTransactionPage({ items: [item({ transactedOn: '2026/12/01' })], nextCursor: null, hasNext: false })).toThrow(ApiContractError)
    expect(() => parseTransactionPage({ items: [], hasNext: true, nextCursor: null })).toThrow(ApiContractError)
    expect(() => parseTransactionPage({ items: null, hasNext: false, nextCursor: null })).toThrow(ApiContractError)
  })

  it('모르는 상태 문자열은 거부하지 않고 그대로 둔다(화면이 추측하지 않음)', () => {
    const page = parseTransactionPage({ items: [item({ txType: 'NEW_TYPE', category: 'New Category' })], nextCursor: null, hasNext: false })
    expect(page.items[0]!.txType).toBe('NEW_TYPE')
    expect(page.items[0]!.category).toBe('New Category')
  })

  it('S1: 요청한 기간과 응답 기간이 다르거나 금액이 정수가 아니면 거부', () => {
    expect(parseSpendingSummary(rawSummary(), 'LAST_MONTH').from).toBe('2026-11-01')
    expect(parseSpendingSummary(rawSummary({ netAmount: -1 }), 'LAST_MONTH').netAmount).toBe(-1)
    expect(() => parseSpendingSummary(rawSummary(), 'THIS_MONTH')).toThrow(ApiContractError)
    expect(() => parseSpendingSummary(rawSummary({ totalSpent: 1.2 }), 'LAST_MONTH')).toThrow(ApiContractError)
    expect(() => parseSpendingSummary(rawSummary({ from: '2026-12-01', to: '2026-11-30' }), 'LAST_MONTH')).toThrow(ApiContractError)
    expect(() => parseSpendingSummary(rawSummary({ incomeTotal: null }), 'LAST_MONTH')).toThrow(ApiContractError)
  })

  it('카테고리: 서버 순서 그대로, 중복·빈 코드는 거부', () => {
    const list = parseCategories({ items: [{ code: 'B', displayName: '나' }, { code: 'A', displayName: '가', fixedByRule: true }] })
    expect(list.map((c) => c.code)).toEqual(['B', 'A'])
    expect(() => parseCategories({ items: [{ code: 'A', displayName: '가' }, { code: 'A', displayName: '가' }] })).toThrow(ApiContractError)
    expect(() => parseCategories({ items: [{ code: '', displayName: '가' }] })).toThrow(ApiContractError)
    expect(() => parseCategories({})).toThrow(ApiContractError)
  })
})

// ── 2026-12-22 P7-5A 보완 회귀 ──
describe('KPI 금액 줄바꿈 조각(A1)', () => {
  const cases = [0, 1, -1, 999, 1_000, -38_400, 1_250_000, 999_999_999_999, -987_654_321_098, Number.MAX_SAFE_INTEGER, -Number.MAX_SAFE_INTEGER]
  it.each(cases)('%d: 조각을 이으면 원래 문자열과 같고, 마지막 조각은 숫자 묶음 둘 이상 + 원', (n) => {
    for (const plus of [false, true]) {
      const text = formatWon(n, plus)
      const segs = amountSegments(text)
      expect(segs.join('')).toBe(text)
      const last = segs[segs.length - 1]!
      expect(last.endsWith('원')).toBe(true)
      // 쉼표가 있으면 마지막 조각은 "묶음,묶음원"(숫자 묶음 하나나 "원"만 따로 남지 않음), 없으면 전체 한 조각.
      expect(last).toMatch(text.includes(',') ? /^[−+]?\d{1,3},\d{3}원$/ : /^[−+]?\d{1,3}원$/)
      for (const s of segs.slice(0, -1)) expect(s.endsWith(',')).toBe(true)
    }
  })

  it('16자리 음수는 쉼표 뒤에서만 나뉜다', () => {
    expect(amountSegments('−9,007,199,254,740,991원')).toEqual(['−9,', '007,', '199,', '254,', '740,991원'])
  })

  it('쉼표가 없으면 한 조각', () => {
    expect(amountSegments('0원')).toEqual(['0원'])
    expect(amountSegments('−999원')).toEqual(['−999원'])
  })
})

// ── 2026-12-22 P7-5B 최종 보완 B11·B13 ──
describe('거래 유형 글자(B11)', () => {
  const base: TransactionItem = {
    id: 1, transactedOn: '2026-12-10', description: 'x', amount: 1_000, txType: 'EXPENSE', entryKind: 'NORMAL', category: 'Groceries',
    accountName: null, source: 'CSV', expenseType: 'VARIABLE', isExcluded: false, exclusionReason: null, isAnomaly: false, editable: false, version: 0,
  }
  it('일반 수입·지출만 글자를 붙이고, 금액 색·부호 기준과 같다', () => {
    expect(typeLabel({ ...base, txType: 'INCOME' })).toBe('수입')
    expect(typeLabel(base)).toBe('지출')
    expect(typeLabel({ ...base, exclusionReason: 'CARD_PAYMENT', isExcluded: true })).toBe('지출')
    expect(typeLabel({ ...base, entryKind: 'REFUND' })).toBeNull()
    expect(typeLabel({ ...base, txType: 'OTHER' as never })).toBeNull()
    for (const t of [{ ...base, txType: 'INCOME' as const }, base, { ...base, entryKind: 'REFUND' as const }]) {
      expect(typeLabel(t) === null).toBe(amountTone(t) === 'plain')
    }
  })
})

describe('KPI 글자 크기 비율(B13)', () => {
  it('세 값 중 가장 긴 문자열이 18자 이하면 승인값 10.6 그대로', () => {
    expect(kpiFitRatio([formatWon(0), formatWon(3_200_000), formatWon(-3_200_000, true)])).toBe(KPI_FIT_BASE)
    // 12자리 음수(17자)·13자리 양수(18자)도 그대로
    expect(kpiFitRatio([formatWon(-987_654_321_098, true)])).toBe(10.6)
    expect(kpiFitRatio([formatWon(1_000_002_710_899)])).toBe(10.6)
  })

  it('19자 이상이면 글자 수에 비례해 커진다(13자리 음수 19자 → 11.189)', () => {
    expect(formatWon(-1_000_002_710_899, true)).toHaveLength(19)
    expect(kpiFitRatio([formatWon(0), formatWon(1_000_002_710_899), formatWon(-1_000_002_710_899, true)])).toBe(11.189)
    expect(formatWon(-Number.MAX_SAFE_INTEGER, true)).toHaveLength(23)
    expect(kpiFitRatio([formatWon(-Number.MAX_SAFE_INTEGER, true)])).toBe(13.544)
  })

  it('금액 문자열은 바꾸지 않는다(크기 비율만 계산)', () => {
    const texts = [formatWon(-1_000_002_710_899, true)]
    kpiFitRatio(texts)
    expect(texts[0]).toBe('−1,000,002,710,899원')
  })
})

describe('지출 유형은 수입 탭에서 보내지 않는다(B4)', () => {
  const range = { from: '2026-12-01', to: '2026-12-22' }
  const f = { ...emptyAdvanced(), expenseType: 'FIXED' as const }
  it('전체·지출 탭은 보내고 수입 탭은 뺀다', () => {
    expect(expenseTypeUsable('ALL')).toBe(true)
    expect(expenseTypeUsable('EXPENSE')).toBe(true)
    expect(expenseTypeUsable('INCOME')).toBe(false)
    expect(toQuery(range, 'ALL', f)).toMatchObject({ expenseType: 'FIXED' })
    expect(toQuery(range, 'EXPENSE', f)).toMatchObject({ expenseType: 'FIXED' })
    expect(toQuery(range, 'INCOME', f)).toEqual({ ...range, txType: 'INCOME' })
  })
})

describe('건수 문구(B2)', () => {
  it('더 있음·전체·불확실', () => {
    expect(TX_TEXT.listCount(50, 'more')).toBe('50건 불러옴 · 더 있음')
    expect(TX_TEXT.listCount(37, 'complete')).toBe('전체 37건')
    expect(TX_TEXT.listCount(37, 'uncertain')).toBe('37건 불러옴')
  })
})

describe('오류 분류(B5·D5)', () => {
  it('점검 503은 maintenance(오류 확인 번호 없음), 상태 확인 불가 503은 대기, 429 방어 유지', () => {
    expect(toTxFeedback(new ApiError({ kind: 'http', status: 503, code: 'SERVICE_MAINTENANCE', serverMessage: '점검', traceId: 't' }))).toEqual({
      kind: 'maintenance',
      message: '점검',
    })
    expect(toTxFeedback(new ApiError({ kind: 'http', status: 503, code: 'SERVICE_STATUS_UNAVAILABLE', serverMessage: '상태', retryAfterSeconds: 30 }))).toEqual({
      kind: 'wait',
      message: '상태',
      seconds: 30,
    })
    expect(toTxFeedback(new ApiError({ kind: 'http', status: 429, code: 'TOO_MANY_REQUESTS', serverMessage: '많음', retryAfterSeconds: 7 }))).toEqual({
      kind: 'wait',
      message: '많음',
      seconds: 7,
    })
  })
})
