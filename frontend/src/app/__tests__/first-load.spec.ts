// 첫 진입: 이동과 접근 판단이 끝나기 전에는 어떤 화면 틀도 그리지 않는다(잘못된 앱 메뉴가 잠깐 보이는 문제).
import { afterEach, describe, expect, it, vi } from 'vitest'
import { bootApp, byText, cleanUp, okMe, protectedCalls, q, until, type Reply, type Server } from './bootApp'

const TIMEOUT = 15_000
const LANDING = '@/features/landing/LandingView.vue'

function shell(): 'app' | 'public' | 'none' {
  if (document.querySelector('.shell')) return 'app'
  return document.querySelector('.public__header') ? 'public' : 'none'
}

/** 마운트부터 지금까지 화면에 있었던 틀을 순서대로 모은다. */
function watchShells(): string[] {
  const seen: string[] = []
  const observer = new MutationObserver(() => {
    const now = shell()
    if (seen[seen.length - 1] !== now) seen.push(now)
  })
  observer.observe(document.documentElement, { childList: true, subtree: true })
  stop = () => observer.disconnect()
  return seen
}
let stop = () => {}

/** 점검 상태 응답을 붙잡아 첫 이동을 멈춰 둔다. */
function holdStatus(rest: Server = () => undefined) {
  let release: (r: Reply) => void = () => {}
  const held = new Promise<Reply>((r) => (release = r))
  const server: Server = (c) => (c.url === '/service-status' ? held : rest(c))
  return { server, release: (r: Reply = { status: 200, data: { mode: 'OFF', message: null, expectedEndAt: null, checkedAt: '2026-12-23T10:00:00+09:00' } }) => release(r) }
}

afterEach(() => {
  stop()
  vi.doUnmock(LANDING)
  cleanUp()
})

describe('첫 진입에서 이동이 끝나기 전', () => {
  it.each([
    ['비로그인', '/', null, 'public'],
    ['비로그인', '/notices', null, 'public'],
    ['비로그인', '/login', null, 'public'],
    ['비로그인', '/finance', null, 'public'],
    ['비로그인', '/maintenance', null, 'public'],
    ['비로그인', '/email-verification', null, 'public'],
    ['비로그인', '/password-reset', null, 'public'],
    ['로그인', '/', 'h.p.s', 'public'],
    ['로그인', '/notices', 'h.p.s', 'app'],
    ['로그인', '/home', 'h.p.s', 'app'],
    ['로그인', '/finance', 'h.p.s', 'app'],
  ] as const)('%s %s: 화면 틀을 그리지 않다가 맞는 틀만 그린다', async (_who, path, token, expected) => {
    const hold = holdStatus(({ url }) => (url === '/me' ? okMe() : undefined))
    const seen = watchShells()
    const { calls } = await bootApp(path, hold.server, token)
    await until(() => expect(calls).toContain('GET /service-status'))
    expect(shell()).toBe('none')
    expect(calls).toEqual(['GET /service-status'])

    hold.release()
    await until(() => expect(shell()).toBe(expected))
    expect(seen.filter((s) => s !== 'none')).toEqual([expected])
  }, TIMEOUT)

  it('만료된 세션으로 메인 홈페이지에 들어오면 비로그인 공개 화면만 그린다', async () => {
    const seen = watchShells()
    await bootApp('/', ({ url }) => (url === '/me' ? { status: 401, data: { code: 'UNAUTHORIZED', message: 'x' } } : undefined))
    await until(() => byText('로그인', '.public__nav'))
    expect(seen.filter((s) => s !== 'none')).toEqual(['public'])
  }, TIMEOUT)

  it('점검 상태와 내 정보가 모두 실패해도 화면이 열리고 요청은 한 번씩만 보낸다', async () => {
    const { calls } = await bootApp('/finance', ({ url }) =>
      url === '/service-status' || url === '/me' ? { status: 500, data: { code: 'INTERNAL_ERROR', message: 'x' } } : undefined,
    )
    await until(() => byText('다시 시도', '#main'))
    expect(shell()).toBe('app')
    expect(calls).toEqual(['GET /service-status', 'GET /me'])
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)
})

describe('첫 이동이 오류로 끝났을 때(화면 파일을 불러오지 못함)', () => {
  it.each([
    ['비로그인', null, 'public'],
    ['로그인', 'h.p.s', 'app'],
  ] as const)('%s: 빈 화면에 머물지 않고 메뉴로 다른 화면에 갈 수 있다', async (_who, token, expected) => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    vi.doMock(LANDING, () => {
      throw new Error('화면 파일 없음')
    })
    await bootApp('/', ({ url }) => (url === '/me' ? okMe() : undefined), token)
    await until(() => expect(shell()).toBe(expected))
    byText('공지사항').click()
    await until(() => expect(window.location.pathname).toBe('/notices'))
    await until(() => q('#main h1, #main h2, .topbar__title'))
  }, TIMEOUT)
})
