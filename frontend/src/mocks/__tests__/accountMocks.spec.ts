// 마이페이지 Mock이 백엔드 계약과 같은 상태·code를 주는지(실제 연동 검증이 아니다).
import { beforeEach, expect, it } from 'vitest'
import { handleAccountMock, mockMe, setMockAccountScenario } from '../accountMocks'
import { mockAccountByToken, registerMockAccount, setMockSecret } from '../authMocks'

let n = 0
let token = ''
beforeEach(() => {
  setMockAccountScenario('normal')
  token = `mock.t${++n}.dev`
  registerMockAccount(token, { userId: 7000 + n, email: `t${n}@example.test`, nickname: '처음', role: 'ROLE_USER', emailVerified: n % 2 === 1 })
})
const call = (method: string, url: string, data?: unknown, ifMatch?: string) => handleAccountMock(method, url, data, ifMatch, token, false, async (f) => f)
const etag = () => mockMe(token).headers!.etag!

it('If-Match 누락 400, 불일치 409, 같은 값이면 버전 유지', async () => {
  expect((await call('patch', '/me', { nickname: '새이름' }))?.status).toBe(400)
  expect((await call('patch', '/me', { nickname: '새이름' }, '"9"'))?.status).toBe(409)
  expect((await call('patch', '/me', { nickname: '처음' }, etag()))?.headers?.etag).toBe('"0"')
  expect((await call('patch', '/me', { nickname: '새이름' }, etag()))?.headers?.etag).toBe('"1"')
})

it('미인증이면 사진 등록만 403이다', async () => {
  const verified = mockAccountByToken(token)!.emailVerified
  const form = new FormData()
  form.append('file', new Blob(['x']))
  expect((await call('put', '/me/profile-image', form, etag()))?.status).toBe(verified ? 200 : 403)
  expect((await call('delete', '/me/profile-image', undefined, etag()))?.status).toBe(200)
})

it('모든 기기 로그아웃 뒤 이전 토큰은 401, 응답 유실이어도 처리는 끝나 있다', async () => {
  setMockAccountScenario('lost')
  expect((await call('post', '/me/logout-all'))?.network).toBe(true)
  setMockAccountScenario('normal')
  expect(mockMe(token).status).toBe(401)
})

it('비밀번호 확인은 204·400만 답하고 토큰·계정을 바꾸지 않으며, 점검 중에는 503이다', async () => {
  const secret = 'test-only-value'
  setMockSecret(token, secret)
  const before = JSON.stringify(mockMe(token))
  expect((await call('post', '/me/password-verification', { currentPassword: secret }))?.status).toBe(204)
  expect(await call('post', '/me/password-verification', { currentPassword: 'x' })).toMatchObject({
    status: 400,
    data: { code: 'CURRENT_PASSWORD_MISMATCH', message: '현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.' },
  })
  expect(JSON.stringify(mockMe(token))).toBe(before)
  expect((await handleAccountMock('post', '/me/password-verification', { currentPassword: secret }, undefined, token, true, async (f) => f))?.status).toBe(503)
})

it('모르는 경로는 처리하지 않는다', async () => {
  expect(await call('get', '/me/budget/daily')).toBeNull()
})
