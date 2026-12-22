import { AxiosError, AxiosHeaders, type AxiosAdapter, type InternalAxiosRequestConfig } from 'axios'
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { advanceEpoch } from '@/app/session'
import { configureHttp, http, request } from '../http'

const seen: InternalAxiosRequestConfig[] = []
let reply: { status: number; data: unknown }
const adapter: AxiosAdapter = async (config) => {
  seen.push(config)
  const res = { data: reply.data, status: reply.status, statusText: '', headers: new AxiosHeaders({}), config, request: {} }
  if (reply.status >= 400) throw new AxiosError('x', undefined, config, {}, res)
  return res
}

let original: typeof http.defaults.adapter
let unauthorized: Mock<() => void>
let unverified: Mock<() => void>

beforeEach(() => {
  original = http.defaults.adapter
  http.defaults.adapter = adapter
  seen.length = 0
  unauthorized = vi.fn<() => void>()
  unverified = vi.fn<() => void>()
  configureHttp({ getToken: () => 'a.b.c', onUnauthorized: unauthorized, onEmailNotVerified: unverified })
  reply = { status: 200, data: {} }
  advanceEpoch()
})
afterEach(() => {
  http.defaults.adapter = original
})

describe('인증 관련 HTTP 처리 (P7-3)', () => {
  it('anonymous 요청은 로그인 상태여도 인증 헤더를 붙이지 않고, 401이어도 세션을 끝내지 않는다', async () => {
    reply = { status: 401, data: { code: 'INVALID_CREDENTIALS', message: '이메일 또는 비밀번호가 올바르지 않습니다.' } }
    await expect(request('POST', '/auth/login', { data: {}, anonymous: true })).rejects.toMatchObject({ status: 401, code: 'INVALID_CREDENTIALS' })
    expect(seen[0]?.headers.Authorization).toBeUndefined()
    expect(unauthorized).not.toHaveBeenCalled()
  })

  it('403 EMAIL_NOT_VERIFIED는 같은 세대에서 한 번만 안내 처리를 부른다', async () => {
    reply = { status: 403, data: { code: 'EMAIL_NOT_VERIFIED', message: 'x' } }
    await expect(request('GET', '/me/financial-profile')).rejects.toMatchObject({ status: 403 })
    await expect(request('GET', '/me/transactions')).rejects.toMatchObject({ status: 403 })
    expect(unverified).toHaveBeenCalledTimes(1)
    advanceEpoch()
    await expect(request('GET', '/me/transactions')).rejects.toMatchObject({ status: 403 })
    expect(unverified).toHaveBeenCalledTimes(2)
  })

  it('다른 403(FORBIDDEN)과 anonymous 요청의 403에는 이메일 인증 안내를 부르지 않는다', async () => {
    reply = { status: 403, data: { code: 'FORBIDDEN', message: 'x' } }
    await expect(request('GET', '/admin/users')).rejects.toMatchObject({ status: 403 })
    reply = { status: 403, data: { code: 'EMAIL_NOT_VERIFIED', message: 'x' } }
    await expect(request('POST', '/auth/login', { anonymous: true })).rejects.toMatchObject({ status: 403 })
    expect(unverified).not.toHaveBeenCalled()
  })
})
