import { describe, expect, it } from 'vitest'
import type { TransactionItem } from '@/api/types'
import {
  bodyFingerprint,
  emptyTxForm,
  formDirty,
  formFromItem,
  isClassifiable,
  similarTransactions,
  toCreateBody,
  toPatch,
  validateTxForm,
  type TxForm,
} from '../transactionForm'

const TODAY = '2026-12-22'
const CODES = ['Groceries', 'Restaurants', 'Paycheck']

function valid(over: Partial<TxForm> = {}): TxForm {
  return { transactedOn: '2026-12-20', txType: 'EXPENSE', description: '동네 마트', amount: '38400', category: 'Groceries', accountName: '', ...over }
}

function item(over: Partial<TransactionItem> = {}): TransactionItem {
  return {
    id: 7,
    transactedOn: '2026-12-20',
    description: '동네 마트',
    amount: 38_400,
    txType: 'EXPENSE',
    entryKind: 'NORMAL',
    category: 'Groceries',
    accountName: null,
    source: 'MANUAL',
    expenseType: 'VARIABLE',
    isExcluded: false,
    exclusionReason: null,
    isAnomaly: false,
    editable: true,
    version: 3,
    ...over,
  }
}

describe('거래 입력 검사', () => {
  it('기본값: 오늘·지출, 나머지는 비어 있다', () => {
    expect(emptyTxForm(TODAY)).toEqual({ transactedOn: TODAY, txType: 'EXPENSE', description: '', amount: '', category: '', accountName: '' })
  })

  it('올바른 입력은 오류가 없다(오늘 날짜 포함)', () => {
    expect(validateTxForm(valid(), TODAY, CODES)).toEqual({})
    expect(validateTxForm(valid({ transactedOn: TODAY }), TODAY, CODES)).toEqual({})
  })

  it('거래일: 비어 있음·없는 날짜·미래', () => {
    expect(validateTxForm(valid({ transactedOn: '' }), TODAY, CODES).transactedOn).toBe('거래일을 입력해 주세요.')
    expect(validateTxForm(valid({ transactedOn: '2026-02-30' }), TODAY, CODES).transactedOn).toBe('거래일을 올바른 날짜로 입력해 주세요.')
    expect(validateTxForm(valid({ transactedOn: '2026-12-23' }), TODAY, CODES).transactedOn).toBe('거래일은 오늘 이후 날짜로 입력할 수 없습니다.')
  })

  it('거래 내용: 공백만·200자 경계·글자나 숫자 없음', () => {
    expect(validateTxForm(valid({ description: '   ' }), TODAY, CODES).description).toBe('거래 내용을 입력해 주세요.')
    expect(validateTxForm(valid({ description: '가'.repeat(200) }), TODAY, CODES).description).toBeUndefined()
    expect(validateTxForm(valid({ description: '가'.repeat(201) }), TODAY, CODES).description).toBe('거래 내용은 200자 이하로 입력해 주세요.')
    expect(validateTxForm(valid({ description: '---' }), TODAY, CODES).description).toBe('거래 내용에 글자나 숫자를 1개 이상 넣어 주세요.')
    expect(validateTxForm(valid({ description: '  7-Eleven  ' }), TODAY, CODES).description).toBeUndefined()
  })

  it('금액: 비어 있음·0원·1원·최댓값·한 자리 초과', () => {
    expect(validateTxForm(valid({ amount: '' }), TODAY, CODES).amount).toBe('금액을 입력해 주세요.')
    expect(validateTxForm(valid({ amount: '0' }), TODAY, CODES).amount).toBe('금액은 1원 이상 999,999,999,999원 이하로 입력해 주세요.')
    expect(validateTxForm(valid({ amount: '1' }), TODAY, CODES).amount).toBeUndefined()
    expect(validateTxForm(valid({ amount: '999999999999' }), TODAY, CODES).amount).toBeUndefined()
    expect(validateTxForm(valid({ amount: '1000000000000' }), TODAY, CODES).amount).toBe('금액은 1원 이상 999,999,999,999원 이하로 입력해 주세요.')
    expect(validateTxForm(valid({ amount: '12a' }), TODAY, CODES).amount).toBe('금액은 숫자만 입력해 주세요.')
  })

  it('거래 유형·카테고리·결제 수단', () => {
    expect(validateTxForm(valid({ txType: '' }), TODAY, CODES).txType).toBe('거래 유형을 선택해 주세요.')
    expect(validateTxForm(valid({ category: '' }), TODAY, CODES).category).toBe('카테고리를 선택해 주세요.')
    expect(validateTxForm(valid({ category: 'Unknown' }), TODAY, CODES).category).toBe('카테고리를 선택해 주세요.')
    // 카테고리 목록을 못 받았으면 서버가 판정한다.
    expect(validateTxForm(valid({ category: 'Unknown' }), TODAY, []).category).toBeUndefined()
    expect(validateTxForm(valid({ accountName: 'a'.repeat(50) }), TODAY, CODES).accountName).toBeUndefined()
    expect(validateTxForm(valid({ accountName: 'a'.repeat(51) }), TODAY, CODES).accountName).toBe('결제 수단은 50자 이하로 입력해 주세요.')
  })
})

describe('요청 본문', () => {
  it('등록 본문: 앞뒤 공백을 지우고 빈 결제 수단은 null, 금액은 정수', () => {
    expect(toCreateBody(valid({ description: '  동네 마트 ', accountName: '   ' }))).toEqual({
      transactedOn: '2026-12-20',
      description: '동네 마트',
      amount: 38_400,
      txType: 'EXPENSE',
      category: 'Groceries',
      accountName: null,
    })
    expect(toCreateBody(valid({ accountName: ' 현금 ' })).accountName).toBe('현금')
  })

  it('수정 본문: 바뀐 필드만, 같으면 빈 객체, 결제 수단을 지우면 null', () => {
    const original = item({ accountName: '현금' })
    expect(toPatch(formFromItem(original), original)).toEqual({})
    expect(toPatch({ ...formFromItem(original), amount: '40000', description: '동네 마트 ' }, original)).toEqual({ amount: 40_000 })
    expect(toPatch({ ...formFromItem(original), accountName: '' }, original)).toEqual({ accountName: null })
    expect(toPatch({ ...formFromItem(original), txType: 'INCOME', category: 'Paycheck' }, original)).toEqual({ txType: 'INCOME', category: 'Paycheck' })
  })

  it('같은 본문이면 같은 지문, 하나라도 다르면 다른 지문', () => {
    const a = toCreateBody(valid())
    expect(bodyFingerprint(a)).toBe(bodyFingerprint({ ...a }))
    expect(bodyFingerprint(a)).not.toBe(bodyFingerprint({ ...a, amount: 38_401 }))
    expect(bodyFingerprint(a)).not.toBe(bodyFingerprint({ ...a, accountName: '현금' }))
  })

  it('입력 변경 여부: 앞뒤 공백만 다른 것은 변경이 아니다', () => {
    const init = emptyTxForm(TODAY)
    expect(formDirty({ ...init, description: '  ' }, init)).toBe(false)
    expect(formDirty({ ...init, amount: '1' }, init)).toBe(true)
  })
})

describe('분류 확정 대상과 비슷한 거래', () => {
  it('지출·일반 거래·카드 대금 아님만 분류 확정 대상', () => {
    expect(isClassifiable(item())).toBe(true)
    expect(isClassifiable(item({ txType: 'INCOME' }))).toBe(false)
    expect(isClassifiable(item({ entryKind: 'REFUND' }))).toBe(false)
    expect(isClassifiable(item({ exclusionReason: 'CARD_PAYMENT', isExcluded: true }))).toBe(false)
    expect(isClassifiable(item({ exclusionReason: 'REFUND_MATCHED', isExcluded: true }))).toBe(true)
  })

  it('U5: 같은 날짜·금액·유형인 일반 거래만 고른다', () => {
    const body = toCreateBody(valid())
    const found = [
      item({ id: 1 }),
      item({ id: 2, amount: 38_401 }),
      item({ id: 3, txType: 'INCOME' }),
      item({ id: 4, transactedOn: '2026-12-19' }),
      item({ id: 5, entryKind: 'REFUND' }),
    ]
    expect(similarTransactions(found, body).map((t) => t.id)).toEqual([1])
  })
})
