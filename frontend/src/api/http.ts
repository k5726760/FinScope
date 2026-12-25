// 공통 HTTP 클라이언트. Axios는 이 파일에서만 import한다(ESLint no-restricted-imports).
// - 상대 경로만: baseURL '/api/v1', 절대 URL 요청 거부(allowAbsoluteUrls=false + 검사)
// - 인증 헤더는 등록된 토큰 공급자에서만 읽는다. 토큰·본문을 로그에 남기지 않는다.
// - 세션 세대: 요청마다 세대를 기록하고, 세대가 바뀌면 취소하고 늦은 응답은 'stale'로 버린다.
// - 401은 같은 세대에서 한 번만 세션 종료 처리를 부른다(이후 요청은 세대가 바뀌어 stale).
// - 403 EMAIL_NOT_VERIFIED는 같은 세대에서 한 번만 이메일 인증 안내 처리를 부른다(P7_FINAL_UI_SPEC §8.1).
// - 인증이 필요 없는 계정 API(로그인·가입·메일 링크 확인·재설정)는 anonymous로 보내 인증 헤더를 붙이지 않는다.
// - 같은 GET(세대+경로+쿼리)은 진행 중인 요청 하나를 공유한다.
import axios, { type AxiosProgressEvent, type AxiosRequestConfig, type AxiosResponse } from 'axios'
import { currentEpoch, epochSignal } from '@/app/session'
import { ApiError, toApiError } from './errors'

export interface HttpHooks {
  getToken: () => string | null
  /** 같은 세대의 첫 401에서 한 번 호출된다. */
  onUnauthorized: () => void
  /** 같은 세대의 첫 403 EMAIL_NOT_VERIFIED에서 한 번 호출된다. */
  onEmailNotVerified?: () => void
}

let hooks: HttpHooks = { getToken: () => null, onUnauthorized: () => {} }
let lastUnauthorizedEpoch = -1
let lastUnverifiedEpoch = -1

export function configureHttp(next: HttpHooks): void {
  hooks = next
}

export const API_BASE = '/api/v1'
export const REQUEST_TIMEOUT_MS = 15_000

export const http = axios.create({
  baseURL: API_BASE,
  timeout: REQUEST_TIMEOUT_MS,
  withCredentials: false,
  allowAbsoluteUrls: false,
  headers: { Accept: 'application/json' },
})

function isAbsoluteUrl(url: string): boolean {
  return /^[a-z][a-z\d+.-]*:/i.test(url) || url.startsWith('//') || url.startsWith('\\')
}

/**
 * 두 신호 중 하나라도 abort되면 abort되는 신호. (AbortSignal.any가 없는 환경 대비)
 * 세션 신호는 로그인하는 동안 계속 살아 있으므로 요청이 끝나면 release로 리스너를 뗀다(남으면 떠난 화면까지 메모리에 붙잡는다).
 */
function anySignal(a: AbortSignal, b?: AbortSignal | null): { signal: AbortSignal; release: () => void } {
  if (!b) return { signal: a, release: () => {} }
  const c = new AbortController()
  const abort = () => c.abort()
  if (a.aborted || b.aborted) c.abort()
  else {
    a.addEventListener('abort', abort, { once: true })
    b.addEventListener('abort', abort, { once: true })
  }
  const release = () => {
    a.removeEventListener('abort', abort)
    b.removeEventListener('abort', abort)
  }
  return { signal: c.signal, release }
}

export interface RequestOptions {
  params?: Record<string, string | number | boolean | null | undefined>
  data?: unknown
  headers?: Record<string, string>
  signal?: AbortSignal
  onUploadProgress?: (e: AxiosProgressEvent) => void
  timeoutMs?: number
  /** 파일 응답(프로필 사진)만 'blob'. 이때 오류 본문도 파일로 와서 code를 읽지 않으므로 화면은 상태만 쓴다. */
  responseType?: 'blob'
  /** true면 인증 헤더를 붙이지 않는다(인증이 필요 없는 계정 API). 401·403 세션 처리도 하지 않는다. */
  anonymous?: boolean
}

export interface HttpResult<T> {
  data: T
  status: number
  headers: Record<string, string>
}

function flattenHeaders(res: AxiosResponse): Record<string, string> {
  const out: Record<string, string> = {}
  const h = res.headers as Record<string, unknown> & { toJSON?: () => Record<string, unknown> }
  const plain = typeof h.toJSON === 'function' ? h.toJSON() : h
  for (const [k, v] of Object.entries(plain)) {
    if (typeof v === 'string') out[k.toLowerCase()] = v
  }
  return out
}

export async function request<T>(method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE', url: string, opts: RequestOptions = {}): Promise<HttpResult<T>> {
  if (isAbsoluteUrl(url)) {
    throw new ApiError({ kind: 'network', code: 'ABSOLUTE_URL_FORBIDDEN' })
  }
  const epoch = currentEpoch()
  const token = opts.anonymous ? null : hooks.getToken()
  const headers: Record<string, string> = { ...opts.headers }
  if (token) headers.Authorization = `Bearer ${token}`
  const { signal, release } = anySignal(epochSignal(), opts.signal)
  const config: AxiosRequestConfig = {
    method,
    url,
    params: opts.params,
    data: opts.data,
    headers,
    signal,
    timeout: opts.timeoutMs ?? REQUEST_TIMEOUT_MS,
    onUploadProgress: opts.onUploadProgress,
    ...(opts.responseType ? { responseType: opts.responseType } : {}),
  }
  try {
    const res = await http.request<T>(config)
    if (currentEpoch() !== epoch) throw new ApiError({ kind: 'stale' })
    return { data: res.data, status: res.status, headers: flattenHeaders(res) }
  } catch (e) {
    if (currentEpoch() !== epoch) throw new ApiError({ kind: 'stale' })
    const err = toApiError(e)
    if (err.status === 401 && token && lastUnauthorizedEpoch !== epoch) {
      lastUnauthorizedEpoch = epoch
      hooks.onUnauthorized()
    }
    if (err.status === 403 && err.code === 'EMAIL_NOT_VERIFIED' && token && lastUnverifiedEpoch !== epoch) {
      lastUnverifiedEpoch = epoch
      hooks.onEmailNotVerified?.()
    }
    throw err
  } finally {
    release()
  }
}

const inflight = new Map<string, Promise<HttpResult<unknown>>>()

function stableQuery(params: RequestOptions['params']): string {
  if (!params) return ''
  return Object.keys(params)
    .filter((k) => params[k] !== undefined && params[k] !== null)
    .sort()
    .map((k) => `${encodeURIComponent(k)}=${encodeURIComponent(String(params[k]))}`)
    .join('&')
}

/** 같은 세대·경로·쿼리의 GET이 진행 중이면 그 결과를 공유한다(중복 요청 방지). */
export function getShared<T>(url: string, params?: RequestOptions['params']): Promise<HttpResult<T>> {
  const key = `${currentEpoch()}|${url}?${stableQuery(params)}`
  const existing = inflight.get(key)
  if (existing) return existing as Promise<HttpResult<T>>
  const p = request<T>('GET', url, { params }).finally(() => inflight.delete(key))
  inflight.set(key, p)
  return p
}
