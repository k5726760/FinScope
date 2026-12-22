// 서버 오류를 인증 화면 표시로 바꾼다. 분기는 상태·code·errors[].field로만 하고 message 문자열로 판별하지 않는다(API §1.5).
// 로그·콘솔에 아무것도 남기지 않는다.
import { isApiError } from '@/api/errors'
import { AUTH_TEXT } from './texts'

export interface AuthFeedback {
  /** 화면이 무시해야 하는 결과(취소·이전 세션 응답). */
  ignore: boolean
  /** 입력란별 오류(field → 문구). */
  fields: Record<string, string>
  /** 폼 전체 오류(입력란에 붙일 수 없는 오류). */
  form: string | null
  /** 429·503 대기 안내. seconds는 서버 Retry-After만(없으면 null). */
  wait: { message: string; seconds: number | null } | null
  /** 503 SERVICE_MAINTENANCE: 점검 안내로 가는 링크를 함께 보여 준다. */
  maintenance: boolean
  status: number | null
  code: string | null
}

const WAIT_CODES = new Set(['RESOURCE_BUSY', 'SERVICE_STATUS_UNAVAILABLE'])

export function toAuthFeedback(e: unknown, knownFields: readonly string[], codeToField: Record<string, string> = {}): AuthFeedback {
  const out: AuthFeedback = { ignore: false, fields: {}, form: null, wait: null, maintenance: false, status: null, code: null }
  if (!isApiError(e)) {
    out.form = AUTH_TEXT.network
    return out
  }
  if (e.isIgnorable) {
    out.ignore = true
    return out
  }
  out.status = e.status
  out.code = e.code
  if (e.kind !== 'http') {
    out.form = AUTH_TEXT.network
    return out
  }
  if (e.status === 429) {
    out.wait = { message: e.serverMessage ?? AUTH_TEXT.tooMany, seconds: e.retryAfterSeconds }
    return out
  }
  if (e.status === 503 && e.code === 'SERVICE_MAINTENANCE') {
    out.form = e.serverMessage ?? AUTH_TEXT.serverError
    out.maintenance = true
    return out
  }
  if (e.status === 503 && e.code !== null && WAIT_CODES.has(e.code)) {
    out.wait = { message: e.serverMessage ?? AUTH_TEXT.serverError, seconds: e.retryAfterSeconds }
    return out
  }
  const mapped = e.code !== null ? codeToField[e.code] : undefined
  if (mapped) {
    out.fields[mapped] = e.serverMessage ?? AUTH_TEXT.serverError
    return out
  }
  if (e.status === 400 && e.fieldErrors.length > 0) {
    for (const fe of e.fieldErrors) {
      if (knownFields.includes(fe.field) && !(fe.field in out.fields)) {
        out.fields[fe.field] = fe.message ?? e.serverMessage ?? AUTH_TEXT.serverError
      }
    }
    // 입력란에 붙일 수 없는 오류(알 수 없는 필드 등)는 폼 오류로 보여 준다.
    if (Object.keys(out.fields).length === 0) out.form = e.serverMessage ?? AUTH_TEXT.serverError
    return out
  }
  out.form = e.serverMessage ?? AUTH_TEXT.serverError
  return out
}

/** 대기 안내 문구를 제목(첫 문장)과 나머지로 나눈다. 표시 위계용일 뿐 분기에 쓰지 않는다. */
export function splitNotice(message: string): { title: string; detail: string | null } {
  const i = message.indexOf('. ')
  if (i < 0) return { title: message, detail: null }
  return { title: message.slice(0, i + 1), detail: message.slice(i + 2).trim() || null }
}
