import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/api/http', () => ({
  request: vi.fn<typeof import('@/api/http').request>(),
  getShared: vi.fn<typeof import('@/api/http').getShared>(),
}))
import { request } from '@/api/http'
import { ApiContractError } from '@/api/contract'
import { confirmExpenseType, createTransaction, deleteTransaction, fetchTransaction, updateTransaction } from '@/api/endpoints/transactions'
import { keyForSubmission, newIdempotencyKey } from '@/api/idempotency'
import type { CreateTransactionBody } from '@/api/types'

const DETAIL = {
  id: 7,
  transactedOn: '2026-12-20',
  description: '동네 마트',
  amount: 38_400,
  txType: 'EXPENSE',
  entryKind: 'NORMAL',
  category: 'Groceries',
  accountName: null,
  source: 'MANUAL',
  expenseType: 'UNCLASSIFIED',
  classificationReason: null,
  isUserOverridden: false,
  isExcluded: false,
  exclusionReason: null,
  isAnomaly: false,
  anomalyScore: null,
  originalAmount: null,
  originalCurrency: null,
  editable: true,
  version: 3,
}

const BODY: CreateTransactionBody = {
  transactedOn: '2026-12-20',
  description: '동네 마트',
  amount: 38_400,
  txType: 'EXPENSE',
  category: 'Groceries',
  accountName: null,
}

beforeEach(() => {
  vi.mocked(request).mockReset()
})

describe('Idempotency-Key', () => {
  it('UUID v4 형식이고 매번 다르다', () => {
    const a = newIdempotencyKey()
    expect(a).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
    expect(newIdempotencyKey()).not.toBe(a)
  })

  it('같은 본문의 재전송에만 같은 키, 본문이 바뀌면 새 키', () => {
    const first = keyForSubmission(null, 'A')
    expect(keyForSubmission(first, 'A')).toBe(first)
    const changed = keyForSubmission(first, 'B')
    expect(changed.key).not.toBe(first.key)
    expect(changed.fingerprint).toBe('B')
  })
})

describe('거래 쓰기 API 모듈(상대 경로, 헤더 원문 전달)', () => {
  it('등록: POST + Idempotency-Key, 201만 성공', async () => {
    vi.mocked(request).mockResolvedValue({ status: 201, headers: {}, data: { transaction: DETAIL, possibleDuplicates: [3, 5] } })
    const r = await createTransaction(BODY, 'key-1')
    expect(request).toHaveBeenCalledWith('POST', '/me/transactions', { data: BODY, headers: { 'Idempotency-Key': 'key-1' } })
    expect(r.item.id).toBe(7)
    expect(r.possibleDuplicates).toEqual([3, 5])
    vi.mocked(request).mockResolvedValue({ status: 200, headers: {}, data: { transaction: DETAIL, possibleDuplicates: [] } })
    await expect(createTransaction(BODY, 'key-1')).rejects.toBeInstanceOf(ApiContractError)
    vi.mocked(request).mockResolvedValue({ status: 201, headers: {}, data: { transaction: DETAIL, possibleDuplicates: ['3'] } })
    await expect(createTransaction(BODY, 'key-1')).rejects.toBeInstanceOf(ApiContractError)
  })

  it('상세: ETag 원문(따옴표 포함)을 그대로 돌려주고, 없거나 id가 다르면 계약 위반', async () => {
    vi.mocked(request).mockResolvedValue({ status: 200, headers: { etag: '"3"' }, data: DETAIL })
    const r = await fetchTransaction(7)
    expect(vi.mocked(request).mock.calls[0]!.slice(0, 2)).toEqual(['GET', '/me/transactions/7'])
    expect(r.etag).toBe('"3"')
    expect(r.item.isUserOverridden).toBe(false)
    vi.mocked(request).mockResolvedValue({ status: 200, headers: {}, data: DETAIL })
    await expect(fetchTransaction(7)).rejects.toBeInstanceOf(ApiContractError)
    vi.mocked(request).mockResolvedValue({ status: 200, headers: { etag: '"3"' }, data: DETAIL })
    await expect(fetchTransaction(8)).rejects.toBeInstanceOf(ApiContractError)
    await expect(fetchTransaction(0)).rejects.toBeInstanceOf(ApiContractError)
  })

  it('수정·삭제·분류 확정은 If-Match에 받은 ETag를 그대로 보낸다', async () => {
    vi.mocked(request).mockResolvedValueOnce({ status: 200, headers: { etag: '"4"' }, data: { ...DETAIL, amount: 40_000, version: 4 } })
    const u = await updateTransaction(7, { amount: 40_000 }, '"3"')
    expect(request).toHaveBeenLastCalledWith('PATCH', '/me/transactions/7', { data: { amount: 40_000 }, headers: { 'If-Match': '"3"' } })
    expect(u.etag).toBe('"4"')

    vi.mocked(request).mockResolvedValueOnce({ status: 204, headers: {}, data: '' })
    await deleteTransaction(7, '"4"')
    expect(request).toHaveBeenLastCalledWith('DELETE', '/me/transactions/7', { headers: { 'If-Match': '"4"' } })

    vi.mocked(request).mockResolvedValueOnce({ status: 200, headers: { etag: '"5"' }, data: { updatedCount: 2, transaction: { ...DETAIL, expenseType: 'FIXED', version: 5 } } })
    const c = await confirmExpenseType(7, { expenseType: 'FIXED', applyToSimilar: true }, '"4"')
    expect(request).toHaveBeenLastCalledWith('PATCH', '/me/transactions/7/expense-type', {
      data: { expenseType: 'FIXED', applyToSimilar: true },
      headers: { 'If-Match': '"4"' },
    })
    expect(c.updatedCount).toBe(2)
    expect(c.etag).toBe('"5"')
  })

  it('삭제 응답이 204가 아니면 계약 위반, 분류 확정 updatedCount 음수도 계약 위반', async () => {
    vi.mocked(request).mockResolvedValueOnce({ status: 200, headers: {}, data: '' })
    await expect(deleteTransaction(7, '"4"')).rejects.toBeInstanceOf(ApiContractError)
    vi.mocked(request).mockResolvedValueOnce({ status: 200, headers: { etag: '"5"' }, data: { updatedCount: -1, transaction: DETAIL } })
    await expect(confirmExpenseType(7, { expenseType: 'FIXED', applyToSimilar: false }, '"4"')).rejects.toBeInstanceOf(ApiContractError)
  })
})
