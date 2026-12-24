// 만료된 세션으로 첫 진입했을 때 머물 화면과 돌아올 주소(P7-6A).
import { afterEach, describe, expect, it } from 'vitest'
import { TOKEN_KEY, bootApp, cleanUp, protectedCalls, q, redirectParam, until } from './bootApp'

async function expiredAt(path: string) {
  const { calls } = await bootApp(path, ({ url }) => (url === '/me' ? { status: 401, data: { code: 'UNAUTHORIZED', message: '로그인이 필요합니다.' } } : undefined))
  await until(() => q('#login-title'))
  return { calls, redirect: redirectParam() }
}

/** 2026-12-23 승인 보완: 공개 화면은 세션만 정리하고 머문다(이전 기대값은 /login 이동). 상세는 public-session-expiry.spec. */
async function expiredPublic(path: string, screen: string) {
  await bootApp(path, ({ url }) => (url === '/me' ? { status: 401, data: { code: 'UNAUTHORIZED', message: '로그인이 필요합니다.' } } : undefined))
  await until(() => q(screen))
  return { at: window.location.pathname + window.location.search, token: window.sessionStorage.getItem(TOKEN_KEY) }
}

afterEach(cleanUp)

describe('만료된 세션으로 첫 진입', () => {
  it('보호 화면으로 들어왔으면 로그인 뒤 그 화면으로 돌아간다(메인 홈페이지가 아님)', async () => {
    const { redirect, calls } = await expiredAt('/transactions?type=EXPENSE')
    expect(window.location.pathname).toBe('/login')
    expect(redirect).toBe('/transactions?type=EXPENSE')
    expect(protectedCalls(calls)).toEqual([])
    expect(window.sessionStorage.getItem(TOKEN_KEY)).toBeNull()
  }, 15000)

  it('공개 화면(공지사항)으로 들어왔으면 로그인으로 보내지 않고 그 화면에 머문다', async () => {
    expect(await expiredPublic('/notices', '.notices')).toEqual({ at: '/notices', token: null })
  }, 15000)

  it('메인 홈페이지로 들어왔으면 로그인으로 보내지 않고 메인 홈페이지에 머문다', async () => {
    expect(await expiredPublic('/', '.hero')).toEqual({ at: '/', token: null })
  }, 15000)

  it('로그인 화면으로 들어왔으면 그 화면이 갖고 있던 돌아올 주소만 유지한다', async () => {
    expect((await expiredAt('/login?redirect=/finance')).redirect).toBe('/finance')
    expect((await expiredAt('/login')).redirect).toBeNull()
  }, 15000)

  it('외부 주소는 돌아올 주소로 넘기지 않는다', async () => {
    expect((await expiredAt('/login?redirect=//evil.test')).redirect).toBe('/home')
  }, 15000)
})
