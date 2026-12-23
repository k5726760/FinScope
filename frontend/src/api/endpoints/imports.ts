// CSV 업로드 접수·처리 상태·이력 (API §4.1~§4.3). 접수(POST)만 파일을 보내고, 상태·이력은 조회(GET)만 한다.
// 응답이 계약과 다르면 ApiContractError. 파일 내용·이름을 로그에 남기지 않는다. 자동 재시도하지 않는다.
import { ApiContractError, isDate, isNullableString, isRecord, isSafeInt } from '@/api/contract'
import { request } from '@/api/http'
import type { CursorPage, ImportDetail, ImportFailedRow, ImportSourceType, ImportStatus, ImportSummary, ImportWarning } from '@/api/types'

export const IMPORTS_PATH = '/me/imports'
/** 10MB를 느린 회선으로 보내는 시간까지 기다린다(공통 15초로는 부족). 응답을 못 받으면 같은 키로 다시 보낼 수 있다. */
export const UPLOAD_TIMEOUT_MS = 180_000
/** 이력 한 번에 받는 수. 문서(기본 50)와 서버(기본 20)의 기본값이 달라 항상 명시한다. */
export const IMPORT_PAGE_SIZE = 20

const STATUSES: readonly string[] = ['PENDING', 'PROCESSING', 'COMPLETED', 'FAILED'] satisfies ImportStatus[]

export interface UploadInput {
  file: File
  sourceType: ImportSourceType
  /** 캐글 샘플일 때만. 국내 카드는 보내면 서버가 400으로 거부한다 */
  exchangeRate: string | null
}

/** 브라우저가 실제로 보낸 바이트. total을 모르면 null(비율을 만들지 않는다) */
export interface SentBytes {
  loaded: number
  total: number | null
}

export type UploadResult =
  | { kind: 'accepted'; importId: number }
  /** 이미 처리를 마친 같은 파일(200): importId = 기존 업로드 */
  | { kind: 'duplicate'; importId: number }

function isCount(v: unknown): v is number {
  return isSafeInt(v) && v >= 0
}

function isId(v: unknown): v is number {
  return isSafeInt(v) && v > 0
}

export async function uploadImport(
  input: UploadInput,
  idempotencyKey: string,
  opts: { signal?: AbortSignal; onSent?: (sent: SentBytes) => void } = {},
): Promise<UploadResult> {
  const form = new FormData()
  form.append('file', input.file, input.file.name)
  form.append('sourceType', input.sourceType)
  if (input.exchangeRate !== null) form.append('exchangeRate', input.exchangeRate)
  const res = await request<unknown>('POST', IMPORTS_PATH, {
    data: form,
    headers: { 'Idempotency-Key': idempotencyKey },
    signal: opts.signal,
    timeoutMs: UPLOAD_TIMEOUT_MS,
    onUploadProgress: (e) => opts.onSent?.({ loaded: e.loaded, total: typeof e.total === 'number' && e.total > 0 ? e.total : null }),
  })
  const d = res.data
  if (!isRecord(d) || !isId(d.importId)) throw new ApiContractError('import upload')
  if (res.status === 202 && d.duplicateOf === null) return { kind: 'accepted', importId: d.importId }
  if (res.status === 200 && isId(d.duplicateOf)) return { kind: 'duplicate', importId: d.duplicateOf }
  throw new ApiContractError('import upload')
}

function parseFailedRow(v: unknown): ImportFailedRow | null {
  return isRecord(v) && isCount(v.row) && typeof v.reason === 'string' ? { row: v.row, reason: v.reason } : null
}

function parseWarning(v: unknown): ImportWarning | null {
  if (!isRecord(v) || !isCount(v.row) || typeof v.type !== 'string') return null
  if (v.reason !== undefined && !isNullableString(v.reason)) return null
  return { type: v.type, row: v.row, reason: v.reason ?? null }
}

function parseList<T>(v: unknown, parse: (x: unknown) => T | null): T[] | null {
  if (!Array.isArray(v)) return null
  const out: T[] = []
  for (const x of v) {
    const p = parse(x)
    if (p === null) return null
    out.push(p)
  }
  return out
}

function isNullableDate(v: unknown): v is string | null {
  return v === null || isDate(v)
}

export function parseImportSummary(v: unknown): ImportSummary | null {
  if (!isRecord(v)) return null
  if (!isId(v.importId) || typeof v.sourceType !== 'string' || typeof v.originalFilename !== 'string') return null
  // 모르는 상태를 "처리 중"으로 짐작하면 끝나지 않는 확인이 된다.
  if (typeof v.status !== 'string' || !STATUSES.includes(v.status)) return null
  if (!isNullableString(v.exchangeRate) || !(v.totalRows === null || isCount(v.totalRows))) return null
  if (!isCount(v.insertedCount) || !isCount(v.skippedDuplicateCount) || !isCount(v.failedCount) || !isCount(v.warningCount)) return null
  if (!isNullableDate(v.periodStart) || !isNullableDate(v.periodEnd)) return null
  if (!isNullableString(v.errorMessage) || typeof v.createdAt !== 'string' || !isNullableString(v.completedAt)) return null
  return {
    importId: v.importId,
    sourceType: v.sourceType,
    originalFilename: v.originalFilename,
    status: v.status as ImportStatus,
    exchangeRate: v.exchangeRate,
    totalRows: v.totalRows,
    insertedCount: v.insertedCount,
    skippedDuplicateCount: v.skippedDuplicateCount,
    failedCount: v.failedCount,
    periodStart: v.periodStart,
    periodEnd: v.periodEnd,
    warningCount: v.warningCount,
    errorMessage: v.errorMessage,
    createdAt: v.createdAt,
    completedAt: v.completedAt,
  }
}

export function parseImportDetail(v: unknown): ImportDetail | null {
  const summary = parseImportSummary(v)
  if (!summary || !isRecord(v)) return null
  const failedRows = parseList(v.failedRows, parseFailedRow)
  const warnings = parseList(v.warnings, parseWarning)
  return failedRows && warnings ? { ...summary, failedRows, warnings } : null
}

export function parseImportPage(v: unknown): CursorPage<ImportSummary> {
  const items = isRecord(v) ? parseList(v.items, parseImportSummary) : null
  if (!isRecord(v) || !items || typeof v.hasNext !== 'boolean' || !isNullableString(v.nextCursor)) throw new ApiContractError('imports')
  if (v.hasNext && !v.nextCursor) throw new ApiContractError('imports')
  return { items, nextCursor: v.hasNext ? v.nextCursor : null, hasNext: v.hasNext }
}

/** 업로드 이력 한 쪽(최근 업로드가 먼저). 커서는 해석하지 않고 그대로 돌려보낸다. */
export async function fetchImportPage(cursor: string | null, signal?: AbortSignal): Promise<CursorPage<ImportSummary>> {
  const params = cursor === null ? { limit: IMPORT_PAGE_SIZE } : { limit: IMPORT_PAGE_SIZE, cursor }
  const res = await request<unknown>('GET', IMPORTS_PATH, { params, signal })
  if (res.status !== 200) throw new ApiContractError('imports')
  return parseImportPage(res.data)
}

export async function fetchImport(importId: number, signal?: AbortSignal): Promise<ImportDetail> {
  if (!isId(importId)) throw new ApiContractError('import id')
  const res = await request<unknown>('GET', `${IMPORTS_PATH}/${importId}`, { signal })
  const detail = res.status === 200 ? parseImportDetail(res.data) : null
  if (!detail || detail.importId !== importId) throw new ApiContractError('import')
  return detail
}
