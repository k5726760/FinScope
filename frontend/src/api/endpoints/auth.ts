// 인증·계정 토큰 API (API §2.4·§9.2). 비밀번호·토큰·이메일을 로그에 남기지 않는다.
// 인증이 필요 없는 API는 anonymous로 보내 이전 세션 토큰을 붙이지 않는다. 인증 메일 재요청만 JWT가 필요하다.
import { request } from '../http'
import type { AcceptedMessage, LoginResponse, SignupResponse } from '../types'

export interface Credentials {
  email: string
  password: string
}

export async function login(body: Credentials): Promise<LoginResponse> {
  const res = await request<LoginResponse>('POST', '/auth/login', { data: body, anonymous: true })
  return res.data
}

/** 닉네임이 비어 있으면 필드를 보내지 않는다(서버는 누락·null·빈 값을 같게 처리, API §2.4 Y1). */
export async function signup(body: Credentials & { nickname?: string }): Promise<SignupResponse> {
  const data: Record<string, string> = { email: body.email, password: body.password }
  if (body.nickname !== undefined && body.nickname.trim() !== '') data.nickname = body.nickname
  const res = await request<SignupResponse>('POST', '/auth/signup', { data, anonymous: true })
  return res.data
}

/** 202 = 발송 요청(본문 message), 204 = 이미 인증됨(본문 없음). */
export type VerificationRequestResult = { kind: 'accepted'; message: string | null } | { kind: 'alreadyVerified' }

export async function requestEmailVerification(): Promise<VerificationRequestResult> {
  const res = await request<AcceptedMessage | ''>('POST', '/auth/email-verification/request')
  if (res.status === 204) return { kind: 'alreadyVerified' }
  const message = typeof res.data === 'object' && res.data !== null && typeof res.data.message === 'string' ? res.data.message : null
  return { kind: 'accepted', message }
}

/** 204만 성공. */
export async function confirmEmailVerification(token: string): Promise<void> {
  await request<void>('POST', '/auth/email-verification/confirm', { data: { token }, anonymous: true })
}

/** 계정 존재와 관계없이 202와 같은 본문(API §9.2 X4). */
export async function requestPasswordReset(email: string): Promise<string | null> {
  const res = await request<AcceptedMessage>('POST', '/auth/password-reset/request', { data: { email }, anonymous: true })
  return typeof res.data?.message === 'string' ? res.data.message : null
}

/** 재설정 링크를 지금 쓸 수 있는지만 확인한다(204). 토큰을 소비하지 않으며, 최종 재설정이 토큰을 다시 검사한다. */
export async function verifyPasswordResetToken(token: string): Promise<void> {
  await request<void>('POST', '/auth/password-reset/verification', { data: { token }, anonymous: true })
}

/** 204만 성공. 새 토큰은 주지 않으며 기존 로그인 토큰은 모두 무효가 된다. */
export async function confirmPasswordReset(token: string, newPassword: string): Promise<void> {
  await request<void>('POST', '/auth/password-reset/confirm', { data: { token, newPassword }, anonymous: true })
}
