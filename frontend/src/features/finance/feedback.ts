// 재무정보 화면의 서버 오류 표시. 분기는 상태·code·errors[].field로만 하고 message 문자열로 판별하지 않는다(API §1.5). 로그를 남기지 않는다.
import { isApiError } from '@/api/errors'
import { ProfileContractError } from '@/api/endpoints/profile'
import { PROFILE_FIELDS, type FieldErrors, type ProfileField } from './profileForm'
import { FINANCE_TEXT } from './texts'

export type FinanceFeedback =
  | { kind: 'ignore' }
  | { kind: 'notRegistered' }
  | { kind: 'conflict' }
  | { kind: 'fields'; fields: FieldErrors; form: string | null; traceId: string | null }
  | { kind: 'wait'; message: string; seconds: number | null }
  | { kind: 'maintenance'; message: string }
  | { kind: 'message'; message: string; traceId: string | null }

const WAIT_CODES = new Set(['RESOURCE_BUSY', 'SERVICE_STATUS_UNAVAILABLE'])

/** 서버가 If-Match 헤더 오류를 알리는 errors[].field 이름(API §1.5, ProfileService: 프로필이 있는데 If-Match가 없음). */
const IF_MATCH_FIELD = 'If-Match'

export interface FeedbackContext {
  /** 최초 등록 요청(If-Match를 보내지 않은 PUT)이었는지. 조회·수정은 false. */
  creating?: boolean
}

/**
 * F2(2026-12-22 승인): 최초 등록 동시 요청. 두 탭이 모두 미등록(404)을 보고 등록하면 늦은 쪽은 서버에 이미 프로필이 있어
 * 400 INVALID_REQUEST + errors[].field = "If-Match"를 받는다(서버 계약 그대로, 409가 아님).
 * If-Match를 보내지 않은 최초 등록에서 이 구조화된 오류가 오면 "그사이 다른 곳에서 등록됨"으로만 해석할 수 있으므로
 * 기존 409 흐름으로 보낸다. 문구 비교는 하지 않고, 수정 요청이나 다른 필드가 섞인 400은 충돌로 보지 않는다.
 */
function isCreateRace(e: { status: number | null; code: string | null; fieldErrors: readonly { field: string }[] }, ctx: FeedbackContext): boolean {
  return (
    ctx.creating === true &&
    e.status === 400 &&
    e.code === 'INVALID_REQUEST' &&
    e.fieldErrors.length > 0 &&
    e.fieldErrors.every((fe) => fe.field === IF_MATCH_FIELD)
  )
}

export function toFinanceFeedback(e: unknown, ctx: FeedbackContext = {}): FinanceFeedback {
  if (e instanceof ProfileContractError) return { kind: 'message', message: FINANCE_TEXT.serverError, traceId: null }
  if (!isApiError(e)) return { kind: 'message', message: FINANCE_TEXT.network, traceId: null }
  if (e.isIgnorable) return { kind: 'ignore' }
  if (e.kind !== 'http') return { kind: 'message', message: FINANCE_TEXT.network, traceId: null }
  // 401·미인증 403은 공통 HTTP 계층이 세션 종료·인증 안내로 보낸다. 화면은 따로 표시하지 않는다.
  if (e.status === 401 || (e.status === 403 && e.code === 'EMAIL_NOT_VERIFIED')) return { kind: 'ignore' }
  if (e.status === 404 && e.code === 'RESOURCE_NOT_FOUND') return { kind: 'notRegistered' }
  if (e.status === 409 && e.code === 'CONCURRENT_MODIFICATION') return { kind: 'conflict' }
  if (isCreateRace(e, ctx)) return { kind: 'conflict' }
  if (e.status === 429) return { kind: 'wait', message: e.serverMessage ?? FINANCE_TEXT.tooMany, seconds: e.retryAfterSeconds }
  if (e.status === 503 && e.code === 'SERVICE_MAINTENANCE') return { kind: 'maintenance', message: e.serverMessage ?? FINANCE_TEXT.serverError }
  if (e.status === 503 && e.code !== null && WAIT_CODES.has(e.code)) {
    return { kind: 'wait', message: e.serverMessage ?? FINANCE_TEXT.serverError, seconds: e.retryAfterSeconds }
  }
  if (e.status === 400 && e.fieldErrors.length > 0) {
    const fields: FieldErrors = {}
    let unmatched = false
    for (const fe of e.fieldErrors) {
      if ((PROFILE_FIELDS as readonly string[]).includes(fe.field)) {
        const f = fe.field as ProfileField
        if (!(f in fields)) fields[f] = fe.message ?? e.serverMessage ?? FINANCE_TEXT.serverError
      } else unmatched = true
    }
    // 입력란에 붙일 수 없는 오류(If-Match 등)는 폼 오류로, 확인 번호와 함께 보여 준다(P7_UI_DESIGN §13).
    const form = unmatched || Object.keys(fields).length === 0 ? (e.serverMessage ?? FINANCE_TEXT.serverError) : null
    return { kind: 'fields', fields, form, traceId: form ? e.traceId : null }
  }
  const showTrace = e.status === null || e.status >= 500 || e.status === 400 || e.status === 409 || e.status === 404
  return { kind: 'message', message: e.serverMessage ?? FINANCE_TEXT.serverError, traceId: showTrace ? e.traceId : null }
}
