// 거래 등록·수정·삭제·분류 확정 오류 표시. 분기는 상태·code·errors[].field로만 하고 message로 판별하지 않는다(API §1.5). 로그를 남기지 않는다.
import { ApiContractError } from '@/api/contract'
import { isApiError } from '@/api/errors'
import { TX_EDIT_TEXT as E } from './texts'
import { TX_FORM_FIELDS, type TxFieldErrors, type TxFormField } from './transactionForm'

export type EditFeedback =
  | { kind: 'ignore' }
  /** 409 CONCURRENT_MODIFICATION */
  | { kind: 'conflict' }
  /** 409 TRANSACTION_NOT_EDITABLE */
  | { kind: 'notEditable'; message: string }
  /** 404 RESOURCE_NOT_FOUND */
  | { kind: 'notFound'; message: string }
  /** 409 IDEMPOTENCY_KEY_REUSED: 키를 새로 만들어야 한다 */
  | { kind: 'keyReused'; message: string; traceId: string | null }
  /** 400 입력 오류. 입력란에 붙이지 못한 오류는 form으로 */
  | { kind: 'fields'; fields: TxFieldErrors; form: string | null; traceId: string | null }
  | { kind: 'wait'; message: string; seconds: number | null }
  | { kind: 'maintenance'; message: string }
  /** 응답을 받지 못함(네트워크·시간 초과): 처리됐는지 알 수 없다 */
  | { kind: 'uncertain' }
  | { kind: 'message'; message: string; traceId: string | null }

const WAIT_CODES = new Set(['RESOURCE_BUSY', 'SERVICE_STATUS_UNAVAILABLE'])

export function toEditFeedback(e: unknown): EditFeedback {
  if (e instanceof ApiContractError) return { kind: 'message', message: E.serverError, traceId: null }
  if (!isApiError(e)) return { kind: 'message', message: E.network, traceId: null }
  if (e.isIgnorable) return { kind: 'ignore' }
  if (e.kind === 'network' || e.kind === 'timeout') return { kind: 'uncertain' }
  if (e.kind !== 'http') return { kind: 'message', message: E.network, traceId: null }
  // 401·미인증 403은 공통 HTTP 계층이 세션 종료·인증 안내로 보낸다.
  if (e.status === 401 || (e.status === 403 && e.code === 'EMAIL_NOT_VERIFIED')) return { kind: 'ignore' }
  if (e.status === 409 && e.code === 'CONCURRENT_MODIFICATION') return { kind: 'conflict' }
  if (e.status === 409 && e.code === 'TRANSACTION_NOT_EDITABLE') return { kind: 'notEditable', message: e.serverMessage ?? E.notEditableTitle }
  if (e.status === 409 && e.code === 'IDEMPOTENCY_KEY_REUSED') {
    return { kind: 'keyReused', message: e.serverMessage ?? E.idemReusedTitle, traceId: e.traceId }
  }
  if (e.status === 404 && e.code === 'RESOURCE_NOT_FOUND') return { kind: 'notFound', message: e.serverMessage ?? E.notFoundTitle }
  if (e.status === 429) return { kind: 'wait', message: e.serverMessage ?? E.tooMany, seconds: e.retryAfterSeconds }
  if (e.status === 503 && e.code === 'SERVICE_MAINTENANCE') return { kind: 'maintenance', message: e.serverMessage ?? E.serverError }
  if (e.status === 503 && e.code !== null && WAIT_CODES.has(e.code)) {
    return { kind: 'wait', message: e.serverMessage ?? E.serverError, seconds: e.retryAfterSeconds }
  }
  if (e.status === 400 && e.fieldErrors.length > 0) {
    const fields: TxFieldErrors = {}
    let unmatched = false
    for (const fe of e.fieldErrors) {
      if ((TX_FORM_FIELDS as readonly string[]).includes(fe.field)) {
        const f = fe.field as TxFormField
        if (!(f in fields)) fields[f] = fe.message ?? e.serverMessage ?? E.formInvalid
      } else unmatched = true
    }
    // 입력란에 붙일 수 없는 오류(If-Match·Idempotency-Key 헤더, expenseType 등)는 폼 오류와 확인 번호로(P7_UI_DESIGN §13).
    const form = unmatched || Object.keys(fields).length === 0 ? (e.serverMessage ?? E.formInvalid) : null
    return { kind: 'fields', fields, form, traceId: form ? e.traceId : null }
  }
  const showTrace = e.status === null || e.status >= 500 || e.status === 400 || e.status === 409 || e.status === 404
  return { kind: 'message', message: e.serverMessage ?? E.serverError, traceId: showTrace ? e.traceId : null }
}
