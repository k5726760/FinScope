// 실제 라우터·가드·HTTP 훅·스토어로 확인: 상단 사진 연동, 토큰 무효 뒤 이동과 안내, 다른 기기의 화면이 끝나는 시점.
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { bootApp, byText, cleanUp, okMe, q, type, until, type Server } from './bootApp'

const PHOTO = { hasProfileImage: true, profileImageUpdatedAt: '2026-12-24T10:00:00Z' }
beforeEach(() => {
  URL.createObjectURL = vi.fn<() => string>(() => 'blob:test/1')
  URL.revokeObjectURL = vi.fn<(u: string) => void>()
})
afterEach(cleanUp)
const count = (calls: string[], c: string) => calls.filter((x) => x === c).length
const body = () => document.body.textContent ?? ''

it('상단 메뉴와 마이페이지가 같은 사진을 쓰고 요청은 한 번이다', async () => {
  const { calls } = await bootApp('/mypage', ({ method, url }) => {
    if (url === '/me') return okMe(PHOTO)
    if (method === 'GET' && url === '/me/profile-image') return { status: 200, data: new Blob(['a']) }
  })
  await until(() => expect(document.querySelectorAll('img[src="blob:test/1"]')).toHaveLength(2))
  expect(count(calls, 'GET /me/profile-image')).toBe(1)
})

it('비밀번호를 바꾸면 로그인 화면에 이유를 보여 주고 이전 토큰으로 더 요청하지 않는다', async () => {
  const { calls } = await bootApp('/mypage', ({ method, url }) => {
    if (method === 'PUT' && url === '/me/password') return { status: 204 }
    if (url === '/me') return okMe()
  })
  await until(() => q('#mypage'))
  byText('비밀번호 변경').click()
  await until(() => q('input[name="currentPassword"]'))
  type('input[name="currentPassword"]', 'a')
  type('input[name="newPassword"]', 'b')
  type('input[name="newPasswordConfirm"]', 'b')
  await until(() => byText('변경', '[role="dialog"]'))
  byText('변경', '[role="dialog"]').click()
  await until(() => expect(window.location.pathname).toBe('/login'))
  await until(() => expect(body()).toContain('비밀번호가 변경되었습니다. 새 비밀번호로 로그인해 주세요.'))
  expect(window.location.search).toBe('')
  expect(count(calls, 'PUT /me/password')).toBe(1)
  expect(calls.slice(calls.indexOf('PUT /me/password') + 1).filter((c) => c.includes('/me'))).toEqual([])
})

it('탈퇴가 끝나면 메인 홈페이지에 한 번 안내한다', async () => {
  const { calls } = await bootApp('/mypage', ({ method, url }) => {
    if (method === 'POST' && (url === '/me/password-verification' || url === '/me/withdrawal')) return { status: 204 }
    if (url === '/me') return okMe()
  })
  await until(() => q('#mypage'))
  byText('회원 탈퇴').click()
  await until(() => q('input[name="agree"]'))
  type('input[name="currentPassword"]', 'a')
  q('input[name="agree"]').click()
  await until(() => expect((byText('다음', '[role="dialog"]') as HTMLButtonElement).disabled).toBe(false))
  byText('다음', '[role="dialog"]').click()
  await until(() => byText('회원 탈퇴', '[role="dialog"]'))
  byText('회원 탈퇴', '[role="dialog"]').click()
  await until(() => expect(q('[role="dialog"]').textContent).toContain('회원 탈퇴가 완료되었습니다.'))
  expect(q('[role="dialog"]').textContent).toContain('그동안 FinScope를 이용해 주셔서 감사합니다.')
  expect(window.location.pathname).toBe('/')
  expect(calls.filter((c) => c.startsWith('POST /me/'))).toEqual(['POST /me/password-verification', 'POST /me/withdrawal'])
  byText('확인', '[role="dialog"]').click()
  await until(() => expect(document.querySelector('[role="dialog"]')).toBeNull())
  expect(body()).not.toContain('회원 탈퇴가 완료되었습니다.')
})

it('다른 기기에서 모두 로그아웃해도 이 화면은 다음 요청에서 거부될 때 끝난다', async () => {
  let revoked = false
  const server: Server = ({ url }) => {
    if (url === '/service-status') return undefined
    if (revoked) return { status: 401, data: { code: 'UNAUTHORIZED', message: '로그인이 필요합니다.' } }
    if (url === '/me') return okMe()
  }
  await bootApp('/mypage', server)
  await until(() => q('#mypage'))
  revoked = true
  await new Promise((r) => setTimeout(r, 50))
  expect(window.location.pathname).toBe('/mypage')
  byText('닉네임 등록'.slice(4), '#mypage').click()
  await until(() => q('input[name="nickname"]'))
  type('input[name="nickname"]', '새이름')
  await until(() => expect((byText('등록', '[role="dialog"]') as HTMLButtonElement).disabled).toBe(false))
  byText('등록', '[role="dialog"]').click()
  await until(() => expect(window.location.pathname).toBe('/login'))
  expect(document.querySelector('[role="dialog"]')).toBeNull()
})
