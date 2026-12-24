// 거래 목록 조회 (API §4.4·§1.6). 커서는 해석하지 않고 그대로 돌려보낸다. 필터는 다음 페이지에도 같은 값을 다시 보낸다.
// 응답 모양이 계약과 다르면 성공으로 처리하지 않는다(ApiContractError). 거래 내용을 로그에 남기지 않는다.
import { ApiContractError, isDate, isNullableString, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { CreateTransactionBody, CursorPage, TransactionDetail, TransactionItem, TransactionPatch } from '../types'

export const TRANSACTIONS_PATH = '/me/transactions'
/** 한 번에 받는 거래 수(서버 허용 1~100, 기본 50) */
export const TRANSACTION_PAGE_SIZE = 50

/** 목록 쿼리. 값이 없는 항목은 보내지 않는다(서버 기본값). */
export interface TransactionQuery {
  from: string
  to: string
  txType?: 'INCOME' | 'EXPENSE'
  expenseType?: 'FIXED' | 'VARIABLE' | 'UNCLASSIFIED'
  category?: string
  isAnomaly?: boolean
  includeExcluded?: boolean
  q?: string
}

export function parseTransaction(v: unknown): TransactionItem | null {
  if (!isRecord(v)) return null
  if (!isSafeInt(v.id) || !isDate(v.transactedOn) || typeof v.description !== 'string') return null
  if (!isSafeInt(v.amount) || typeof v.txType !== 'string' || typeof v.entryKind !== 'string') return null
  if (typeof v.category !== 'string' || !isNullableString(v.accountName) || typeof v.source !== 'string') return null
  if (!isNullableString(v.expenseType) || !isNullableString(v.exclusionReason)) return null
  if (typeof v.isExcluded !== 'boolean' || typeof v.isAnomaly !== 'boolean' || typeof v.editable !== 'boolean') return null
  if (!isSafeInt(v.version)) return null
  return {
    id: v.id,
    transactedOn: v.transactedOn,
    description: v.description,
    amount: v.amount,
    txType: v.txType,
    entryKind: v.entryKind,
    category: v.category,
    accountName: v.accountName,
    source: v.source,
    expenseType: v.expenseType,
    isExcluded: v.isExcluded,
    exclusionReason: v.exclusionReason,
    isAnomaly: v.isAnomaly,
    editable: v.editable,
    version: v.version,
  }
}

export function parseTransactionPage(data: unknown): CursorPage<TransactionItem> {
  if (!isRecord(data) || !Array.isArray(data.items) || typeof data.hasNext !== 'boolean' || !isNullableString(data.nextCursor)) {
    throw new ApiContractError('transactions')
  }
  if (data.hasNext && !data.nextCursor) throw new ApiContractError('transactions')
  const items: TransactionItem[] = []
  for (const raw of data.items) {
    const item = parseTransaction(raw)
    if (!item) throw new ApiContractError('transactions')
    items.push(item)
  }
  return { items, nextCursor: data.hasNext ? data.nextCursor : null, hasNext: data.hasNext }
}

export function toParams(query: TransactionQuery, cursor: string | null, limit: number): Record<string, string | number | boolean> {
  const p: Record<string, string | number | boolean> = { limit, from: query.from, to: query.to }
  if (cursor) p.cursor = cursor
  if (query.txType) p.txType = query.txType
  if (query.expenseType) p.expenseType = query.expenseType
  if (query.category) p.category = query.category
  if (query.isAnomaly !== undefined) p.isAnomaly = query.isAnomaly
  if (query.includeExcluded) p.includeExcluded = true
  if (query.q) p.q = query.q
  return p
}

export async function fetchTransactionPage(
  query: TransactionQuery,
  cursor: string | null,
  signal?: AbortSignal,
  limit: number = TRANSACTION_PAGE_SIZE,
): Promise<CursorPage<TransactionItem>> {
  const res = await request<unknown>('GET', TRANSACTIONS_PATH, { params: toParams(query, cursor, limit), signal })
  return parseTransactionPage(res.data)
}

/** 홈 "최근 거래" 건수 (명세 H01 limit=5) */
export const RECENT_TRANSACTION_COUNT = 5

/** 기간 없이 최신 거래 몇 건만 받는다. 순서는 서버 정렬(거래일·id 내림차순) 그대로다. */
export async function fetchRecentTransactions(signal?: AbortSignal): Promise<TransactionItem[]> {
  const res = await request<unknown>('GET', TRANSACTIONS_PATH, { params: { limit: RECENT_TRANSACTION_COUNT }, signal })
  return parseTransactionPage(res.data).items
}

// ── P7-5B 거래 등록·상세·수정·삭제·분류 확정 (API §4.4) ──
// 쓰기 요청은 자동 재시도하지 않는다. ETag는 서버 원문(따옴표 포함)을 그대로 If-Match로 보낸다(API §1.3).

/** 거래 한 건과 그 ETag(서버 원문). */
export interface TransactionWithEtag {
  item: TransactionDetail
  etag: string
}

export interface CreatedTransaction {
  item: TransactionDetail
  /** 서버가 판정한 같은 날짜·금액·정규화 가맹점의 기존 거래 ID(경고용, 저장은 이미 됨) */
  possibleDuplicates: number[]
}

export interface ConfirmedExpenseType extends TransactionWithEtag {
  updatedCount: number
}

export function parseTransactionDetail(v: unknown): TransactionDetail | null {
  const base = parseTransaction(v)
  if (!base || !isRecord(v)) return null
  if (typeof v.isUserOverridden !== 'boolean' || !isNullableString(v.originalAmount) || !isNullableString(v.originalCurrency)) return null
  return { ...base, isUserOverridden: v.isUserOverridden, originalAmount: v.originalAmount, originalCurrency: v.originalCurrency }
}

function etagOf(headers: Record<string, string>, what: string): string {
  const etag = headers['etag']
  if (typeof etag !== 'string' || etag === '') throw new ApiContractError(what)
  return etag
}

function expectStatus(status: number, expected: number, what: string): void {
  if (status !== expected) throw new ApiContractError(what)
}

function itemPath(id: number): string {
  if (!Number.isSafeInteger(id) || id <= 0) throw new ApiContractError('transaction id')
  return `${TRANSACTIONS_PATH}/${id}`
}

/** 수동 등록. 같은 키 재전송은 서버가 저장된 201 응답을 그대로 준다. */
export async function createTransaction(body: CreateTransactionBody, idempotencyKey: string): Promise<CreatedTransaction> {
  const res = await request<unknown>('POST', TRANSACTIONS_PATH, { data: body, headers: { 'Idempotency-Key': idempotencyKey } })
  expectStatus(res.status, 201, 'transaction create')
  const data = res.data
  if (!isRecord(data) || !Array.isArray(data.possibleDuplicates)) throw new ApiContractError('transaction create')
  const item = parseTransactionDetail(data.transaction)
  if (!item || !data.possibleDuplicates.every(isSafeInt)) throw new ApiContractError('transaction create')
  return { item, possibleDuplicates: data.possibleDuplicates }
}

export async function fetchTransaction(id: number, signal?: AbortSignal): Promise<TransactionWithEtag> {
  const res = await request<unknown>('GET', itemPath(id), { signal })
  expectStatus(res.status, 200, 'transaction')
  const item = parseTransactionDetail(res.data)
  if (!item || item.id !== id) throw new ApiContractError('transaction')
  return { item, etag: etagOf(res.headers, 'transaction') }
}

/** 수동 거래 수정: 바꾼 필드만 보낸다. 같은 값이면 서버는 200·버전 그대로다. */
export async function updateTransaction(id: number, patch: TransactionPatch, etag: string): Promise<TransactionWithEtag> {
  const res = await request<unknown>('PATCH', itemPath(id), { data: patch, headers: { 'If-Match': etag } })
  expectStatus(res.status, 200, 'transaction update')
  const item = parseTransactionDetail(res.data)
  if (!item || item.id !== id) throw new ApiContractError('transaction update')
  return { item, etag: etagOf(res.headers, 'transaction update') }
}

/** 수동 거래 삭제(소프트 삭제). 조회한 ETag를 보내 남이 바꾼 거래를 모르고 지우지 않는다(계획 C8). */
export async function deleteTransaction(id: number, etag: string): Promise<void> {
  const res = await request<unknown>('DELETE', itemPath(id), { headers: { 'If-Match': etag } })
  expectStatus(res.status, 204, 'transaction delete')
}

/** 분류 확정. applyToSimilar면 같은 정규화 가맹점의 다른 지출에도 적용한다. */
export async function confirmExpenseType(
  id: number,
  body: { expenseType: 'FIXED' | 'VARIABLE'; applyToSimilar: boolean },
  etag: string,
): Promise<ConfirmedExpenseType> {
  const res = await request<unknown>('PATCH', `${itemPath(id)}/expense-type`, { data: body, headers: { 'If-Match': etag } })
  expectStatus(res.status, 200, 'expense type')
  const data = res.data
  if (!isRecord(data) || !isSafeInt(data.updatedCount) || data.updatedCount < 0) throw new ApiContractError('expense type')
  const item = parseTransactionDetail(data.transaction)
  if (!item || item.id !== id) throw new ApiContractError('expense type')
  return { item, etag: etagOf(res.headers, 'expense type'), updatedCount: data.updatedCount }
}
