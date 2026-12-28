// 개발 전용 인증 Mock(FINSCOPE_DEV_MOCK). 실제 백엔드 계약(API §2.4·§9.2)의 상태·code·field·문구를 흉내 낼 뿐이며 실제 연동 검증이 아니다.
// 계정·비밀번호·토큰은 모두 가짜 값이다. 화면 확인용 시나리오는 아래 MOCK_AUTH_SCENARIOS 주석 참고.
import type { MeResponse } from '@/api/types'

/** 가짜 계정 공통 비밀번호(개발용 가짜 값, 실제 계정 아님). */
export const MOCK_SECRET = 'Passw0rd!'

/**
 * 화면 확인용 시나리오(이메일·토큰 값으로 고른다):
 * - 로그인: limit@example.test → 429(Retry-After 185), busy@example.test → 503 RESOURCE_BUSY(5초), error@example.test → 500, 그 밖 비밀번호 불일치 → 401
 * - 재설정 요청: limit@example.test → 429(Retry-After 3000), 그 밖은 계정 유무와 관계없이 같은 202
 * - 메일 링크: #token=mock-verify-ok(인증 완료) / mock-verify-limit(429) / 그 밖(INVALID_TOKEN), #token=mock-reset-ok(재설정 가능) / mock-reset-late(제출할 때 만료) / mock-reset-limit(429) / mock-reset-error(500)
 * - 인증 메일 재요청: 가입·이전 발급 뒤 60초 안 → 429 "1분 후…", 1시간 3회 → 429 "1시간 이후…", 이미 인증 → 204
 */
export const MOCK_AUTH_SCENARIOS = true

export type MockAccount = Pick<MeResponse, 'userId' | 'email' | 'nickname' | 'role' | 'emailVerified'>

interface Entry {
  account: MockAccount
  secret: string
  issued: number[]
}

const entries = new Map<string, Entry>()
let nextId = 9100
let lastSignupToken: string | null = null

export function registerMockAccount(token: string, account: MockAccount): void {
  entries.set(token, { account: { ...account }, secret: MOCK_SECRET, issued: [] })
}

export function mockAccountByToken(token: string | null): MockAccount | null {
  return token ? (entries.get(token)?.account ?? null) : null
}

/** 마이페이지 Mock(accountMocks)이 쓰는 계정 조작. 토큰을 새로 바꾸면 이전 토큰은 401이 된다. */
export function mockSecretMatches(token: string, value: unknown): boolean {
  return entries.get(token)?.secret === value
}

export function setMockSecret(token: string, value: string): void {
  const e = entries.get(token)
  if (e) e.secret = value
}

export function revokeMockTokens(token: string): void {
  const e = entries.get(token)
  if (!e) return
  entries.delete(token)
  entries.set(`mock.renewed-${nextId++}.dev`, e)
}

export function removeMockAccount(token: string): void {
  entries.delete(token)
}

function tokenByEmail(email: string): string | null {
  const lower = email.toLowerCase()
  for (const [t, e] of entries) if (e.account.email.toLowerCase() === lower) return t
  return null
}

export interface MockReply {
  status: number
  data?: unknown
  headers?: Record<string, string>
  network?: boolean
}

function err(status: number, code: string, message: string, extra: Record<string, unknown> = {}): MockReply {
  return { status, data: { code, message, timestamp: new Date().toISOString(), traceId: 'dev-mock', ...extra } }
}

function fieldErr(kind: 'FORMAT' | 'RANGE' | 'REQUIRED', field: string, reason: string, message: string): MockReply {
  const top =
    kind === 'FORMAT' ? '입력 형식이 올바르지 않습니다.' : kind === 'RANGE' ? '입력값이 허용 범위를 벗어났습니다.' : '필수 입력값이 누락되었습니다. 다시 입력해 주세요.'
  return err(400, 'INVALID_REQUEST', top, { errors: [{ field, reason, message }] })
}

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/

function checkEmail(v: unknown): MockReply | null {
  if (typeof v !== 'string' || v.trim() === '') return fieldErr('REQUIRED', 'email', 'must not be blank', '이메일을 입력해 주세요.')
  if (!EMAIL_RE.test(v) || v.length > 100) return fieldErr('FORMAT', 'email', 'must be a well-formed email address', '이메일을 name@example.com 같은 형식으로 입력해 주세요.')
  return null
}

function checkNewSecret(v: unknown, field: 'password' | 'newPassword'): MockReply | null {
  const label = field === 'password' ? '비밀번호' : '새 비밀번호'
  const object = field === 'password' ? '비밀번호를' : '새 비밀번호를'
  if (typeof v !== 'string' || v === '') return fieldErr('REQUIRED', field, 'must not be null', `${object} 입력해 주세요.`)
  if (!/^[\x21-\x7e]*$/.test(v)) return fieldErr('FORMAT', field, 'must contain only ASCII letters, digits and symbols without spaces', `${label}는 영문, 숫자, 특수문자만 사용할 수 있습니다.`)
  if (v.length < 8) return fieldErr('RANGE', field, 'must be at least 8 characters', `${label}는 8자 이상으로 입력해 주세요.`)
  if (v.length > 20) return fieldErr('RANGE', field, 'must be at most 20 characters', `${label}는 20자 이하로 입력해 주세요.`)
  return null
}

const RESERVED = ['관리자', '운영자', '시스템', '핀스코프', 'finscope', 'admin', 'administrator', 'system', 'operator']

function checkNickname(v: unknown): MockReply | null {
  if (v === undefined || v === null) return null
  if (typeof v !== 'string') return fieldErr('FORMAT', 'nickname', 'must be a string', '닉네임을 올바른 형식으로 입력해 주세요.')
  const s = v.normalize('NFC').trim()
  if (s === '') return null
  if (/\s/.test(s)) return fieldErr('FORMAT', 'nickname', 'must not contain spaces', '닉네임 중간에는 공백을 사용할 수 없습니다.')
  const n = Array.from(s).length
  if (n < 2 || n > 12) return fieldErr('RANGE', 'nickname', 'must be between 2 and 12 characters', '닉네임은 2~12자로 입력해 주세요.')
  if (!/^[가-힣A-Za-z0-9_-]+$/.test(s))
    return fieldErr('FORMAT', 'nickname', "must contain only Korean, letters, digits, '_' or '-'", '닉네임에는 한글, 영문, 숫자, 밑줄(_), 하이픈(-)만 사용할 수 있습니다.')
  if (RESERVED.includes(s.toLowerCase())) return fieldErr('FORMAT', 'nickname', 'is reserved', '사용할 수 없는 닉네임입니다. 다른 닉네임을 입력해 주세요.')
  return null
}

export { checkNewSecret as checkMockNewSecret, checkNickname as checkMockNickname }

const TOO_MANY = '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.'
const BUSY = '다른 작업이 진행 중이라 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.'

function body(data: unknown): Record<string, unknown> {
  if (typeof data === 'string') {
    try {
      return JSON.parse(data) as Record<string, unknown>
    } catch {
      return {}
    }
  }
  return (data ?? {}) as Record<string, unknown>
}

/** 인증 API면 응답을, 아니면 null을 돌려준다. maintenanceOn이면 가입은 점검 503(API §9.2: 점검 중 가입 차단). */
export function handleAuthMock(method: string, url: string, data: unknown, token: string | null, maintenanceOn: boolean, now = Date.now()): MockReply | null {
  if (method !== 'post' || !url.startsWith('/auth/')) return null
  const b = body(data)

  if (url === '/auth/login') {
    const email = typeof b.email === 'string' ? b.email : ''
    if (email === 'limit@example.test') return { ...err(429, 'TOO_MANY_REQUESTS', TOO_MANY), headers: { 'retry-after': '185' } }
    if (email === 'busy@example.test') return { ...err(503, 'RESOURCE_BUSY', BUSY), headers: { 'retry-after': '5' } }
    if (email === 'error@example.test') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
    if (email === 'net@example.test') return { status: 0, network: true }
    if (email.trim() === '') return fieldErr('REQUIRED', 'email', 'must not be blank', '이메일을 입력해 주세요.')
    if (typeof b.password !== 'string' || b.password === '') return fieldErr('REQUIRED', 'password', 'must not be blank', '비밀번호를 입력해 주세요.')
    const t = tokenByEmail(email)
    const entry = t ? entries.get(t) : undefined
    if (!t || !entry || entry.secret !== b.password) return err(401, 'INVALID_CREDENTIALS', '이메일 또는 비밀번호가 올바르지 않습니다.')
    return { status: 200, data: { accessToken: t, tokenType: 'Bearer', expiresIn: 3600 } }
  }

  if (url === '/auth/signup') {
    if (maintenanceOn) return err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.')
    const unknown = Object.keys(b).find((k) => !['email', 'password', 'nickname'].includes(k))
    if (unknown) return err(400, 'INVALID_REQUEST', '지원하지 않는 입력 항목입니다.', { errors: [{ field: unknown, reason: 'unknown or not allowed field', message: '이 요청에서 지원하지 않는 입력 항목입니다.' }] })
    const problem = checkEmail(b.email) ?? checkNewSecret(b.password, 'password') ?? checkNickname(b.nickname)
    if (problem) return problem
    const email = String(b.email)
    if (tokenByEmail(email)) return err(409, 'EMAIL_ALREADY_EXISTS', '이미 등록된 이메일입니다. 다른 이메일을 입력해 주세요.')
    const userId = nextId++
    const t = `mock.signup-${userId}.dev`
    const nick = typeof b.nickname === 'string' && b.nickname.trim() !== '' ? b.nickname.normalize('NFC').trim() : null
    entries.set(t, { account: { userId, email, nickname: nick, role: 'ROLE_USER', emailVerified: false }, secret: String(b.password), issued: [now] })
    lastSignupToken = t
    return { status: 201, data: { userId, email, createdAt: '2026-12-22T10:00:00+09:00' }, headers: { location: '/api/v1/me' } }
  }

  if (url === '/auth/email-verification/request') {
    const entry = token ? entries.get(token) : undefined
    if (!entry) return err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
    if (entry.account.emailVerified) return { status: 204 }
    const hourAgo = now - 3600_000
    entry.issued = entry.issued.filter((at) => at > hourAgo)
    const last = entry.issued[entry.issued.length - 1]
    const minuteLeft = last !== undefined ? Math.ceil((last + 60_000 - now) / 1000) : 0
    const hourLeft = entry.issued.length >= 3 ? Math.ceil((entry.issued[0]! + 3600_000 - now) / 1000) : 0
    if (hourLeft > 0) return { ...err(429, 'TOO_MANY_REQUESTS', '1시간 이후 다시 요청해 주세요.'), headers: { 'retry-after': String(Math.max(hourLeft, minuteLeft)) } }
    if (minuteLeft > 0) return { ...err(429, 'TOO_MANY_REQUESTS', '1분 후 다시 요청해 주세요.'), headers: { 'retry-after': String(minuteLeft) } }
    entry.issued.push(now)
    return {
      status: 202,
      data: { message: '인증 메일 발송을 요청했습니다. 메일이 오지 않으면 스팸 메일함을 확인하거나 1분 후 다시 요청해 주세요. 인증 메일은 1시간 이내 최대 3회 발급할 수 있습니다.' },
    }
  }

  if (url === '/auth/email-verification/confirm') {
    const value = b.token
    if (typeof value !== 'string' || value.trim() === '')
      return fieldErr('REQUIRED', 'token', 'must not be blank', '인증 토큰을 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.')
    if (value === 'mock-verify-limit') return { ...err(429, 'TOO_MANY_REQUESTS', TOO_MANY), headers: { 'retry-after': '600' } }
    if (value !== 'mock-verify-ok') return err(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.')
    const target = entries.get(lastSignupToken ?? 'mock.unverified.dev')
    if (target) target.account.emailVerified = true
    return { status: 204 }
  }

  if (url === '/auth/password-reset/request') {
    const problem = checkEmail(b.email)
    if (problem) return problem
    if (b.email === 'limit@example.test') return { ...err(429, 'TOO_MANY_REQUESTS', TOO_MANY), headers: { 'retry-after': '3000' } }
    return { status: 202, data: { message: '입력한 이메일로 안내를 보냈습니다. 메일이 오지 않으면 잠시 후 다시 요청해 주세요.' } }
  }

  if (url === '/auth/password-reset/verification') {
    const value = b.token
    if (typeof value !== 'string' || value.trim() === '')
      return fieldErr('REQUIRED', 'token', 'must not be blank', '인증 토큰을 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.')
    if (value === 'mock-reset-limit') return { ...err(429, 'TOO_MANY_REQUESTS', TOO_MANY), headers: { 'retry-after': '600' } }
    if (value === 'mock-reset-error') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
    // mock-reset-late: 확인할 때는 유효했지만 제출할 때는 만료된 링크
    if (value !== 'mock-reset-ok' && value !== 'mock-reset-late') return err(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.')
    return { status: 204 }
  }

  if (url === '/auth/password-reset/confirm') {
    const value = b.token
    if (typeof value !== 'string' || value.trim() === '')
      return fieldErr('REQUIRED', 'token', 'must not be blank', '인증 토큰을 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.')
    const problem = checkNewSecret(b.newPassword, 'newPassword')
    if (problem) return problem
    if (value !== 'mock-reset-ok') return err(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.')
    return { status: 204 }
  }

  return err(404, 'RESOURCE_NOT_FOUND', '개발용 Mock에 없는 요청입니다.')
}
