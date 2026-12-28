// 개발 전용 마이페이지 Mock(FINSCOPE_DEV_MOCK). 백엔드 계약(API §2.4·§9.2·§10)의 상태·code·문구를 흉내 낼 뿐이며 실제 연동 검증이 아니다.
// 계정·비밀번호·토큰·사진은 모두 가짜 값이다. 비밀번호·모든 기기 로그아웃·탈퇴에 성공하면 그 토큰은 더 쓸 수 없다(다음 요청 401).
import type { MeResponse } from '@/api/types'
import { checkMockNewSecret, checkMockNickname, mockAccountByToken, mockSecretMatches, removeMockAccount, revokeMockTokens, setMockSecret, type MockReply } from './authMocks'

/**
 * - conflict: 다음 수정 1건이 409(그 전에 다른 곳에서 닉네임이 바뀐 것으로 만든다)
 * - lost: 서버는 처리했지만 응답이 오지 않음 / network: 처리되지 않고 연결 실패
 * - error: 500 / limit: 429(185초) / limitShort: 429(5초) / busy: 503 RESOURCE_BUSY / lastAdmin: 탈퇴 409 / accepted: 204 대신 202
 * - photoError: 사진 조회 500 / slow: 쓰기 요청이 3초 걸림
 */
export type MockAccountScenario = 'normal' | 'conflict' | 'lost' | 'network' | 'error' | 'limit' | 'limitShort' | 'busy' | 'lastAdmin' | 'accepted' | 'photoError' | 'slow'

interface Profile {
  version: number
  image: Blob | null
  imageAt: string | null
}

const profiles = new Map<number, Profile>()
let scenario: MockAccountScenario = 'normal'

export function setMockAccountScenario(next: MockAccountScenario): void {
  scenario = next
}

function profileOf(userId: number): Profile {
  let p = profiles.get(userId)
  if (!p) {
    p = { version: 0, image: null, imageAt: null }
    profiles.set(userId, p)
  }
  return p
}

function err(status: number, code: string, message: string, extra: Record<string, unknown> = {}, headers?: Record<string, string>): MockReply {
  return { status, data: { code, message, timestamp: new Date().toISOString(), traceId: 'dev-mock', ...extra }, headers }
}

const UNAUTHORIZED = () => err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')

/** GET /me 응답. 모르는 토큰이면 401. */
export function mockMe(token: string | null): MockReply {
  const account = mockAccountByToken(token)
  if (!account) return UNAUTHORIZED()
  const p = profileOf(account.userId)
  const data: MeResponse = { ...account, createdAt: '2026-12-01T10:00:00+09:00', hasProfileImage: p.image !== null, profileImageUpdatedAt: p.imageAt }
  return { status: 200, data, headers: { etag: `"${p.version}"` } }
}

/** 화면 확인용: 등록된 사진을 넣는다. */
export function setMockPhoto(token: string, image: Blob | null): void {
  const account = mockAccountByToken(token)
  if (!account) return
  const p = profileOf(account.userId)
  p.image = image
  p.imageAt = image ? new Date().toISOString() : null
  p.version += 1
}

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

export interface AccountReply extends MockReply {
  delayMs: number
}

function failure(): MockReply | null {
  if (scenario === 'network') return { status: 0, network: true }
  if (scenario === 'error') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
  if (scenario === 'limit' || scenario === 'limitShort')
    return err(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', {}, { 'retry-after': scenario === 'limit' ? '185' : '5' })
  if (scenario === 'busy') return err(503, 'RESOURCE_BUSY', '다른 작업이 진행 중이라 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', {}, { 'retry-after': '5' })
  return null
}

const MISMATCH = () => err(400, 'CURRENT_PASSWORD_MISMATCH', '현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.')

/** 내 정보 수정·사진·비밀번호·모든 기기 로그아웃·탈퇴면 응답을, 아니면 null을 돌려준다. */
export async function handleAccountMock(
  method: string,
  url: string,
  data: unknown,
  ifMatch: string | undefined,
  token: string | null,
  maintenanceOn: boolean,
  /** 서버가 저장할 모습의 사진을 만든다(브라우저에서만 쓴다). 읽을 수 없으면 null */
  store: (file: Blob) => Promise<Blob | null>,
): Promise<AccountReply | null> {
  const key = `${method.toUpperCase()} ${url}`
  const known = ['PATCH /me', 'GET /me/profile-image', 'PUT /me/profile-image', 'DELETE /me/profile-image', 'PUT /me/password', 'POST /me/logout-all', 'POST /me/password-verification', 'POST /me/withdrawal']
  if (!known.includes(key)) return null
  const reply = (r: MockReply): AccountReply => ({ ...r, delayMs: scenario === 'slow' && method !== 'get' ? 3000 : 300 })
  /** 처리는 됐지만 응답만 잃어버리는 상황 */
  const applied = (r: MockReply): AccountReply => reply(scenario === 'lost' ? { status: 0, network: true } : r)

  const account = mockAccountByToken(token)
  if (!token || !account) return reply(UNAUTHORIZED())
  const allowedInMaintenance = key === 'PUT /me/password' || key === 'POST /me/logout-all'
  if (maintenanceOn && !allowedInMaintenance) return reply(err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.'))
  const p = profileOf(account.userId)

  if (key === 'GET /me/profile-image') {
    if (scenario === 'photoError') return reply(err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'))
    return reply(p.image ? { status: 200, data: p.image, headers: { 'content-type': 'image/jpeg' } } : { status: 204 })
  }
  if (key === 'PUT /me/profile-image' && !account.emailVerified)
    return reply(err(403, 'EMAIL_NOT_VERIFIED', '이메일 인증이 필요한 기능입니다. 이메일을 인증한 뒤 이용해 주세요.'))
  const failed = failure()
  if (failed) return reply(failed)

  if (key === 'PATCH /me' || key.endsWith('/me/profile-image')) {
    if (!ifMatch) return reply(err(400, 'INVALID_REQUEST', '필수 입력값이 누락되었습니다. 다시 입력해 주세요.', { errors: [{ field: 'If-Match', reason: 'required', message: null }] }))
    if (scenario === 'conflict') {
      scenario = 'normal'
      account.nickname = '다른기기'
      p.version += 1
    }
    if (ifMatch !== `"${p.version}"`)
      return reply(err(409, 'CONCURRENT_MODIFICATION', '최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.'))
    if (key === 'PATCH /me') {
      const b = body(data)
      const problem = checkMockNickname(b.nickname)
      if (problem) return reply(problem)
      const next = typeof b.nickname === 'string' && b.nickname.trim() !== '' ? b.nickname.normalize('NFC').trim() : null
      if (next !== account.nickname) {
        account.nickname = next
        p.version += 1
      }
    } else if (key.startsWith('PUT')) {
      const file = data instanceof FormData ? data.get('file') : null
      const stored = file instanceof Blob ? await store(file) : null
      if (!stored)
        return reply(err(400, 'INVALID_REQUEST', '입력 형식이 올바르지 않습니다.', { errors: [{ field: 'file', reason: 'unreadable', message: '사진을 읽을 수 없습니다. 다른 사진을 선택해 주세요.' }] }))
      p.image = stored
      p.imageAt = new Date().toISOString().slice(0, 19) + 'Z'
      p.version += 1
    } else if (p.image) {
      p.image = null
      p.imageAt = null
      p.version += 1
    }
    return applied(mockMe(token))
  }

  const b = body(data)
  if (key === 'PUT /me/password') {
    const problem = checkMockNewSecret(b.newPassword, 'newPassword')
    if (problem) return reply(problem)
    if (!mockSecretMatches(token, b.currentPassword)) return reply(MISMATCH())
    if (b.currentPassword === b.newPassword)
      return reply(err(400, 'INVALID_REQUEST', '입력 형식이 올바르지 않습니다.', { errors: [{ field: 'newPassword', reason: 'must differ', message: '현재 비밀번호와 다른 비밀번호를 입력해 주세요.' }] }))
    setMockSecret(token, String(b.newPassword))
    revokeMockTokens(token)
  } else if (key === 'POST /me/logout-all') {
    revokeMockTokens(token)
  } else if (key === 'POST /me/password-verification') {
    if (!mockSecretMatches(token, b.currentPassword)) return reply(MISMATCH())
  } else {
    if (!mockSecretMatches(token, b.currentPassword)) return reply(MISMATCH())
    if (scenario === 'lastAdmin')
      return reply(err(409, 'LAST_ADMIN_REQUIRED', '관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 탈퇴해 주세요.'))
    removeMockAccount(token)
    profiles.delete(account.userId)
  }
  return applied({ status: scenario === 'accepted' ? 202 : 204 })
}
