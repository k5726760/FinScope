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

describe('첫 화면을 기다리는 동안(P7-11C2 R2)', () => {
  const notice = () => document.querySelector('.first-wait')?.textContent?.trim()

  it('1초가 지나면 불러오는 중, 10초가 지나면 늦어진다고 알리고, 다시 요청하지 않는다', async () => {
    const hold = holdStatus()
    vi.useFakeTimers()
    try {
      const { calls } = await bootApp('/', hold.server, null)
      await vi.advanceTimersByTimeAsync(999)
      expect(notice()).toBe('')
      await vi.advanceTimersByTimeAsync(1)
      expect(notice()).toBe('화면을 불러오고 있습니다.')
      await vi.advanceTimersByTimeAsync(9_000)
      expect(notice()).toBe('화면을 불러오는 데 시간이 걸리고 있습니다.잠시만 더 기다려 주세요.')
      expect(q('.first-wait').getAttribute('role')).toBe('status')
      expect(calls).toEqual(['GET /service-status'])
    } finally {
      vi.useRealTimers()
    }
    hold.release()
    await until(() => expect(shell()).toBe('public'))
    expect(document.querySelector('.first-wait')).toBeNull()
  }, TIMEOUT)

  it('첫 화면이 바로 열리면 안내가 나타나지 않는다', async () => {
    const texts: string[] = []
    const observer = new MutationObserver(() => texts.push(notice() ?? ''))
    observer.observe(document.documentElement, { childList: true, subtree: true })
    await bootApp('/', () => undefined, null)
    await until(() => expect(shell()).toBe('public'))
    observer.disconnect()
    expect(texts.join('')).toBe('')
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
