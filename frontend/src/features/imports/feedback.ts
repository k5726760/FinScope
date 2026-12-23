// 업로드 접수·상태 확인 오류의 분류. 분기는 HTTP 상태·code·field로만 한다(API §1.5). 로그를 남기지 않는다.
import { ApiContractError } from '@/api/contract'
import { isApiError } from '@/api/errors'
import type { ImportField } from './importForm'
import { IMPORT_TEXT as T, IMPORT_VALIDATION as V } from './texts'

const WAIT_CODES = new Set(['RESOURCE_BUSY', 'SERVICE_STATUS_UNAVAILABLE'])
const FIELDS: readonly string[] = ['sourceType', 'exchangeRate', 'file'] satisfies ImportField[]

export type UploadFailure =
  | { kind: 'ignore' }
  | { kind: 'field'; field: ImportField; message: string }
  | { kind: 'inProgress' }
  | { kind: 'keyReused'; message: string }
  | { kind: 'wait'; message: string; seconds: number | null }
  | { kind: 'maintenance'; message: string }
  /** 서버가 접수했는지 알 수 없음(응답 없음·5xx·계약 위반). 같은 키로 다시 보낼 수 있다 */
  | { kind: 'unknown'; message: string | null; traceId: string | null }
  | { kind: 'message'; message: string; traceId: string | null }

type Common = Extract<UploadFailure, { kind: 'ignore' | 'wait' | 'maintenance' }>

/** 두 요청에 공통인 처리. 해당하지 않으면 null. */
function common(e: unknown): Common | null {
  if (!isApiError(e)) return null
  if (e.isIgnorable) return { kind: 'ignore' }
  // 401·미인증 403은 공통 HTTP 계층이 세션 종료·인증 안내로 보낸다.
  if (e.status === 401 || (e.status === 403 && e.code === 'EMAIL_NOT_VERIFIED')) return { kind: 'ignore' }
  if (e.status === 429) return { kind: 'wait', message: e.serverMessage ?? T.tooMany, seconds: e.retryAfterSeconds }
  if (e.status === 503 && e.code === 'SERVICE_MAINTENANCE') return { kind: 'maintenance', message: e.serverMessage ?? T.serverError }
  if (e.status === 503 && e.code !== null && WAIT_CODES.has(e.code)) {
    return { kind: 'wait', message: e.serverMessage ?? T.serverError, seconds: e.retryAfterSeconds }
  }
  return null
}

/** 서버 문구에 화면과 다른 데이터 유형 이름이 들어 있는 두 오류만 화면 문구로 바꾼다(API §4.1의 field·reason으로 판별). */
function fieldText(field: string, reason: string): string | null {
  if (field === 'sourceType') return V.sourceType
  if (field === 'exchangeRate' && reason === 'must be empty for KRW files') return V.rateNotAllowed
  return null
}

export function toUploadFailure(e: unknown): UploadFailure {
  const c = common(e)
  if (c) return c
  if (!isApiError(e)) return { kind: 'unknown', message: null, traceId: null }
  if (e.kind !== 'http' || e.status === null) return { kind: 'unknown', message: T.network, traceId: null }
  if (e.status >= 500) return { kind: 'unknown', message: null, traceId: e.traceId }
  if (e.code === 'IMPORT_IN_PROGRESS') return { kind: 'inProgress' }
  if (e.code === 'IDEMPOTENCY_KEY_REUSED') return { kind: 'keyReused', message: e.serverMessage ?? T.keyReusedDetail }
  const message = e.serverMessage ?? T.serverError
  if (e.code === 'INVALID_FILE_FORMAT' || e.code === 'FILE_TOO_LARGE') return { kind: 'field', field: 'file', message }
  const fe = e.fieldErrors.find((f) => FIELDS.includes(f.field))
  if (e.status === 400 && fe) return { kind: 'field', field: fe.field as ImportField, message: fieldText(fe.field, fe.reason) ?? fe.message ?? message }
  return { kind: 'message', message, traceId: e.traceId }
}

export type PollFailure =
  | Common
  | { kind: 'notFound' }
  /** 잠깐의 장애일 수 있어 몇 번은 자동으로 다시 확인한다 */
  | { kind: 'transient'; message: string; traceId: string | null }
  | { kind: 'fatal'; message: string; traceId: string | null }

export function toPollFailure(e: unknown): PollFailure {
  const c = common(e)
  if (c) return c
  if (e instanceof ApiContractError || !isApiError(e)) return { kind: 'fatal', message: T.serverError, traceId: null }
  if (e.kind !== 'http' || e.status === null) return { kind: 'transient', message: T.network, traceId: null }
  if (e.status === 404) return { kind: 'notFound' }
  return { kind: e.status >= 500 ? 'transient' : 'fatal', message: e.serverMessage ?? T.serverError, traceId: e.traceId }
}
