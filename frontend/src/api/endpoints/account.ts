// 내 정보·프로필 사진·비밀번호·모든 기기 로그아웃·회원 탈퇴(API §2.4·§9.2·§10). 비밀번호·이메일·파일 이름을 로그에 남기지 않는다.
// 쓰기 요청은 여기서도 화면에서도 자동으로 다시 보내지 않는다. 계약과 다른 성공 응답은 성공으로 처리하지 않는다(ApiContractError).
import { ApiContractError, isNullableString, isRecord, isSafeInt } from '../contract'
import { getShared, request, type HttpResult } from '../http'
import type { MeResponse } from '../types'

export interface MeResult {
  me: MeResponse
  /** ETag(profileVersion). 닉네임·사진 수정에서 If-Match로 쓴다. */
  etag: string | null
}

/** fresh: 진행 중인 같은 조회를 나눠 쓰지 않고 새로 읽는다(수정한 뒤의 조회). */
export async function fetchMe(fresh = false): Promise<MeResult> {
  const res = fresh ? await request<MeResponse>('GET', '/me') : await getShared<MeResponse>('/me')
  return { me: res.data, etag: res.headers['etag'] ?? null }
}

export interface MeUpdate {
  me: MeResponse
  etag: string
}

export function parseMe(data: unknown): MeResponse | null {
  if (!isRecord(data) || !isSafeInt(data.userId)) return null
  const r = data
  if (typeof r.email !== 'string' || typeof r.createdAt !== 'string') return null
  if (r.role !== 'ROLE_USER' && r.role !== 'ROLE_ADMIN') return null
  if (typeof r.emailVerified !== 'boolean' || typeof r.hasProfileImage !== 'boolean') return null
  if (!isNullableString(r.nickname) || !isNullableString(r.profileImageUpdatedAt)) return null
  return {
    userId: r.userId as number,
    email: r.email,
    createdAt: r.createdAt,
    role: r.role,
    emailVerified: r.emailVerified,
    nickname: r.nickname,
    hasProfileImage: r.hasProfileImage,
    profileImageUpdatedAt: r.profileImageUpdatedAt,
  }
}

function toUpdate(res: HttpResult<unknown>): MeUpdate {
  const me = parseMe(res.data)
  const etag = res.headers['etag']
  if (res.status !== 200 || !me || !etag) throw new ApiContractError('me update')
  return { me, etag }
}

/** 닉네임 등록·변경(문자열)과 비우기(null). */
export async function updateNickname(nickname: string | null, etag: string): Promise<MeUpdate> {
  return toUpdate(await request<unknown>('PATCH', '/me', { data: { nickname }, headers: { 'If-Match': etag } }))
}

export const PROFILE_IMAGE_PATH = '/me/profile-image'
/** 사진은 최대 2MB라 일반 요청(15초)보다 오래 기다린다. */
export const PHOTO_TIMEOUT_MS = 60_000

/** 등록한 사진(JPEG). 204 = 등록한 사진 없음(null). */
export async function fetchProfileImage(signal?: AbortSignal): Promise<Blob | null> {
  const res = await request<unknown>('GET', PROFILE_IMAGE_PATH, { responseType: 'blob', signal, headers: { Accept: 'image/jpeg' } })
  if (res.status === 204) return null
  if (res.status !== 200 || !(res.data instanceof Blob) || res.data.size === 0) throw new ApiContractError('profile image')
  return res.data
}

/** 파일 이름은 서버가 쓰지 않으므로 사용자의 원래 이름 대신 고정 이름을 보낸다. */
export async function uploadProfileImage(file: Blob, etag: string): Promise<MeUpdate> {
  const form = new FormData()
  form.append('file', file, 'profile')
  return toUpdate(await request<unknown>('PUT', PROFILE_IMAGE_PATH, { data: form, headers: { 'If-Match': etag }, timeoutMs: PHOTO_TIMEOUT_MS }))
}

export async function deleteProfileImage(etag: string): Promise<MeUpdate> {
  return toUpdate(await request<unknown>('DELETE', PROFILE_IMAGE_PATH, { headers: { 'If-Match': etag } }))
}

async function expectNoContent(method: 'PUT' | 'POST', url: string, data?: unknown): Promise<void> {
  const res = await request<unknown>(method, url, { data })
  if (res.status !== 204) throw new ApiContractError(url)
}

/** 204만 성공. 성공하면 지금 토큰을 포함한 모든 토큰이 무효가 된다. */
export function changePassword(currentPassword: string, newPassword: string): Promise<void> {
  return expectNoContent('PUT', '/me/password', { currentPassword, newPassword })
}

/** 204만 성공. 지금 토큰도 무효가 된다. */
export function logoutAll(): Promise<void> {
  return expectNoContent('POST', '/me/logout-all')
}

/** 204만 일치. 아무것도 바꾸지 않는 확인이며, 탈퇴·비밀번호 변경은 서버가 그 요청에서 다시 확인한다. */
export function verifyPassword(currentPassword: string): Promise<void> {
  return expectNoContent('POST', '/me/password-verification', { currentPassword })
}

/** 204만 탈퇴 완료다. */
export function withdraw(currentPassword: string): Promise<void> {
  return expectNoContent('POST', '/me/withdrawal', { currentPassword })
}
