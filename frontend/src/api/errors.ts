// 서버 공통 오류 형식(AGENTS §7)을 화면에서 쓰는 한 가지 모양으로 바꾼다. 로그를 남기지 않는다.
import axios from 'axios'

export type ApiErrorKind =
  | 'http' // 서버가 상태 코드로 응답함
  | 'network' // 응답 없음(연결 실패 등)
  | 'timeout'
  | 'canceled' // 화면 이동·중복 요청 등으로 취소
  | 'stale' // 이전 세션 세대의 응답(버림)

export interface FieldError {
  field: string
  reason: string
  message: string | null
}

export class ApiError extends Error {
  readonly kind: ApiErrorKind
  readonly status: number | null
  readonly code: string | null
  readonly serverMessage: string | null
  readonly traceId: string | null
  readonly fieldErrors: FieldError[]
  readonly retryAfterSeconds: number | null

  constructor(init: {
    kind: ApiErrorKind
    status?: number | null
    code?: string | null
    serverMessage?: string | null
    traceId?: string | null
    fieldErrors?: FieldError[]
    retryAfterSeconds?: number | null
  }) {
    super(init.serverMessage ?? init.code ?? init.kind)
    this.name = 'ApiError'
    this.kind = init.kind
    this.status = init.status ?? null
    this.code = init.code ?? null
    this.serverMessage = init.serverMessage ?? null
    this.traceId = init.traceId ?? null
    this.fieldErrors = init.fieldErrors ?? []
    this.retryAfterSeconds = init.retryAfterSeconds ?? null
  }

  /** 화면이 무시해야 하는 오류(취소·이전 세대). */
  get isIgnorable(): boolean {
    return this.kind === 'canceled' || this.kind === 'stale'
  }
}

export function isApiError(e: unknown): e is ApiError {
  return e instanceof ApiError
}

/**
 * Retry-After 값(초 정수 또는 HTTP 날짜)을 남은 초로 바꾼다. 소수는 올림, 음수·지난 날짜는 0, 해석 불가는 null.
 */
export function parseRetryAfter(value: unknown, nowMs: number = Date.now()): number | null {
  if (typeof value !== 'string' && typeof value !== 'number') return null
  const text = String(value).trim()
  if (text === '') return null
  if (/^\d+(\.\d+)?$/.test(text)) {
    return Math.max(0, Math.ceil(Number(text)))
  }
  // HTTP 날짜(IMF-fixdate)만 받는다. Date.parse는 "-5" 같은 값도 날짜로 해석하므로 형식을 먼저 확인한다.
  if (!/^[A-Za-z]{3}, \d{2} [A-Za-z]{3} \d{4} \d{2}:\d{2}:\d{2} GMT$/.test(text)) return null
  const at = Date.parse(text)
  if (Number.isNaN(at)) return null
  return Math.max(0, Math.ceil((at - nowMs) / 1000))
}

function asString(v: unknown): string | null {
  return typeof v === 'string' && v.length > 0 ? v : null
}

function parseFieldErrors(v: unknown): FieldError[] {
  if (!Array.isArray(v)) return []
  return v.flatMap((item) => {
    if (typeof item !== 'object' || item === null) return []
    const r = item as Record<string, unknown>
    const field = asString(r.field)
    const reason = asString(r.reason)
    if (field === null || reason === null) return []
    return [{ field, reason, message: asString(r.message) }]
  })
}

function header(headers: unknown, name: string): unknown {
  if (headers && typeof headers === 'object') {
    const h = headers as Record<string, unknown> & { get?: (n: string) => unknown }
    if (typeof h.get === 'function') {
      const v = h.get(name)
      if (v !== undefined && v !== null) return v
    }
    return h[name] ?? h[name.toLowerCase()]
  }
  return undefined
}

/** axios 오류 또는 임의 예외를 ApiError로. */
export function toApiError(e: unknown, nowMs: number = Date.now()): ApiError {
  if (e instanceof ApiError) return e
  if (axios.isCancel(e)) return new ApiError({ kind: 'canceled' })
  if (axios.isAxiosError(e)) {
    if (e.code === 'ECONNABORTED' || e.code === 'ETIMEDOUT') return new ApiError({ kind: 'timeout' })
    const res = e.response
    if (!res) return new ApiError({ kind: 'network' })
    const body = (typeof res.data === 'object' && res.data !== null ? res.data : {}) as Record<string, unknown>
    return new ApiError({
      kind: 'http',
      status: res.status,
      code: asString(body.code),
      serverMessage: asString(body.message),
      traceId: asString(body.traceId) ?? asString(header(res.headers, 'X-Request-Id')),
      fieldErrors: parseFieldErrors(body.errors),
      retryAfterSeconds: parseRetryAfter(header(res.headers, 'Retry-After'), nowMs),
    })
  }
  return new ApiError({ kind: 'network' })
}
