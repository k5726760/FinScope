// 공개 화면의 세션 만료(2026-12-23 사용자 승인 보완): 세션만 정리하고 그 화면에 머문다. 보호 화면은 기존처럼 로그인으로 간다.
import { afterEach, describe, expect, it } from 'vitest'
import { TOKEN_KEY, bootApp, byText, cleanUp, go, okMe, protectedCalls, q, redirectParam, until, type Reply, type Server } from './bootApp'

const TIMEOUT = 20000
const EXPIRED: Reply = { status: 401, data: { code: 'UNAUTHORIZED', message: '로그인이 필요합니다.' } }
const NOTICE = { id: 3, title: '점검 결과 안내', content: '본문', pinned: false, publishedAt: '2026-12-01T10:00:00+09:00', updatedAt: '2026-12-01T10:00:00+09:00' }
const EMPTY_PAGE: Reply = { status: 200, data: { pinned: [], items: [], nextCursor: null, hasNext: false } }

const expired: Server = ({ url }) => {
  if (url === '/me') return EXPIRED
  if (url === '/notices') return EMPTY_PAGE
  if (url === '/notices/3') return { status: 200, data: NOTICE }
  return undefined
}
const here = () => window.location.pathname + window.location.search
const session = () => window.sessionStorage.getItem(TOKEN_KEY)
const guestHeader = () => {
  byText('로그인', '.public__nav')
  byText('회원가입', '.public__nav')
  expect(document.querySelector('.account__trigger')).toBeNull()
}

afterEach(cleanUp)

describe('만료된 세션으로 공개 화면에 들어오면', () => {
  it.each([
    ['/', '.hero'],
    ['/notices?tab=maintenance', '.notices'],
    ['/notices/3', '.public__main'],
    ['/no-such-page', '.public__main'],
  ])(
    '%s 에 머무르고 세션을 지우며 헤더는 비로그인이다',
    async (path, screen) => {
      const { calls } = await bootApp(path, expired)
      await until(() => q(screen))
      await until(guestHeader)
      expect(here()).toBe(path)
      expect(session()).toBeNull()
      expect(calls.filter((c) => c === 'GET /me')).toHaveLength(1)
      expect(protectedCalls(calls)).toEqual([])
      expect(document.body.textContent).not.toContain('로그인이 필요합니다.')
    },
    TIMEOUT,
  )

  it('그 뒤 로그인 화면으로 가도 만료 안내나 돌아올 주소가 남아 있지 않다', async () => {
    await bootApp('/', expired)
    await until(guestHeader)
    byText('로그인', '.public__nav').click()
    await until(() => q('#login-title'))
    expect(redirectParam()).toBeNull()
    expect(document.body.textContent).not.toContain('로그인이 필요합니다.')
  }, TIMEOUT)
})

describe('사용 중 만료', () => {
  it('보호 화면의 늦은 401이 공개 화면으로 옮긴 뒤 와도 공개 화면에 머물고, 공지 조회는 이어진다', async () => {
    const release: ((r: Reply) => void)[] = []
    let noticeCalls = 0
    await bootApp('/finance', ({ url }) => {
      if (url === '/me') return okMe()
      if (url === '/me/financial-profile') return new Promise<Reply>((r) => release.push(r))
      if (url === '/notices') return ++noticeCalls === 1 ? new Promise<Reply>(() => {}) : EMPTY_PAGE
      return undefined
    })
    await until(() => expect(release).toHaveLength(1))
    q('.account__trigger') // 앱 셸
    await go('/')
    await until(() => q('.hero'))
    await until(() => expect(noticeCalls).toBe(1))
    release[0]!(EXPIRED)
    await until(guestHeader)
    expect(here()).toBe('/')
    expect(session()).toBeNull()
    await until(() => expect(document.body.textContent).toContain('등록된 공지사항이 없습니다.'))
  }, TIMEOUT)

  it('공개 화면에서 보호 화면으로 이동하다 만료를 알게 되면 로그인으로 가고, 가려던 화면을 기억한다', async () => {
    let first = true
    await bootApp('/', ({ url }) => {
      if (url === '/me') {
        if (!first) return EXPIRED
        first = false
        return { status: 500, data: { code: 'INTERNAL_ERROR', message: 'x' } }
      }
      return url === '/notices' ? EMPTY_PAGE : undefined
    })
    await until(() => byText('홈으로 가기', '.public__nav'))
    byText('홈으로 가기', '.public__nav').click()
    await until(() => q('#login-title'))
    expect(redirectParam()).toBe('/home')
    expect(document.body.textContent).toContain('로그인이 필요합니다.')
    expect(session()).toBeNull()
  }, TIMEOUT)

  it('보호 화면에서 공개 화면으로 이동하다 만료를 알게 되면 가려던 공개 화면으로 간다', async () => {
    let first = 2
    await bootApp('/mypage', ({ url }) => {
      if (url === '/me') return first-- > 1 ? { status: 500, data: { code: 'INTERNAL_ERROR', message: 'x' } } : EXPIRED
      return url === '/notices' ? EMPTY_PAGE : undefined
    })
    await until(() => q('#pending-title')) // 첫 화면이 열린 뒤에 이동한다
    byText('공지사항', '.sidebar').click()
    await until(guestHeader)
    expect(here()).toBe('/notices')
    expect(session()).toBeNull()
  }, TIMEOUT)
})

describe('함께 지켜야 하는 기존 정책', () => {
  it.each(['/email-verification', '/password-reset'])('%s 메일 링크 화면은 만료된 세션이 있어도 그대로 열린다', async (path) => {
    const { calls } = await bootApp(path, expired)
    await until(() => q('.public__main h1'))
    await until(guestHeader)
    expect(window.location.pathname).toBe(path)
    expect(session()).toBeNull()
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)

  it('점검 중 만료된 세션으로 보호 화면에 들어오면 기존처럼 점검 안내로 간다', async () => {
    const on: Reply = { status: 200, data: { mode: 'ON', message: null, expectedEndAt: null, checkedAt: '2026-12-23T10:00:00+09:00' } }
    const { calls } = await bootApp('/finance', (c) => (c.url === '/service-status' ? on : expired(c)))
    await until(() => q('.public__main h1'))
    await new Promise((r) => setTimeout(r, 200))
    expect(session()).toBeNull()
    expect(protectedCalls(calls)).toEqual([])
    expect(here()).toBe('/maintenance')
  }, TIMEOUT)

  it('관리자 화면은 역할을 확인하지 못하면 열리지 않고, 만료면 로그인으로 간다', async () => {
    await bootApp('/admin', ({ url }) => (url === '/me' ? { status: 500, data: { code: 'INTERNAL_ERROR', message: 'x' } } : undefined))
    await until(() => expect(document.body.textContent).toContain('내 정보를 불러오지 못했습니다.'))
    expect(here()).toBe('/home')
    cleanUp()
    await bootApp('/admin', expired)
    await until(() => q('#login-title'))
    expect(redirectParam()).toBe('/admin')
  }, TIMEOUT)
})
