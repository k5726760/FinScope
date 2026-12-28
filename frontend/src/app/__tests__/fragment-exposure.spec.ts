// 주소의 #에 온 메일 링크 토큰이 라우터 선택자·콘솔로 나가지 않는지(P7-9 보완 4). 실제 라우터·화면을 함께 실행하고, 토큰은 매번 만드는 합성 값이다.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { bootApp, cleanUp, go, q, type, until, type Server } from './bootApp'

const TIMEOUT = 20000
/** 실제 토큰과 같은 모양(URL에 쓸 수 있는 43자). 글자로 시작해 일반 앵커 이름과도 모양이 같다. */
const synthetic = () => `S${Array.from({ length: 42 }, () => 'ABCxyz019-_'[Math.floor(Math.random() * 11)]).join('')}`

const server: Server = ({ url }) => {
  if (url === '/auth/email-verification/confirm') return { status: 400, data: { code: 'INVALID_TOKEN', message: '링크가 만료되었거나 사용할 수 없습니다.' } }
  if (url === '/auth/login') return { status: 200, data: { accessToken: 'v.v.v', tokenType: 'Bearer', expiresIn: 3600 } }
  return undefined
}

let printed: string[]
let selected: string[]
beforeEach(() => {
  printed = []
  selected = []
  for (const level of ['log', 'info', 'warn', 'error', 'debug'] as const)
    vi.spyOn(console, level).mockImplementation((...args) => void printed.push(args.map((a) => (a instanceof Error ? `${a.message}\n${a.stack}` : String(a))).join(' ')))
  const query = document.querySelector.bind(document)
  vi.spyOn(document, 'querySelector').mockImplementation((s: string) => {
    selected.push(s)
    return query(s)
  })
  const byId = document.getElementById.bind(document)
  vi.spyOn(document, 'getElementById').mockImplementation((s: string) => {
    selected.push(s)
    return byId(s)
  })
})
afterEach(cleanUp)

/** 나간 곳의 이름만 돌려준다(단언 실패 메시지에도 값이 나오지 않게). */
function leaks(token: string): string[] {
  return [...(printed.some((line) => line.includes(token)) ? ['콘솔'] : []), ...(selected.some((s) => s.includes(token)) ? ['선택자'] : [])]
}
const settle = () => new Promise((r) => setTimeout(r, 50))

describe('주소의 # 토큰', () => {
  it.each([
    ['이메일 인증', '/email-verification', '#ev-title'],
    ['비밀번호 재설정', '/password-reset', 'h1'],
  ])('%s 링크: 콘솔·선택자에 남지 않고 주소에서도 지워진다', async (_n, path, ready) => {
    const token = synthetic()
    await bootApp(`${path}#token=${token}`, server, null)
    await until(() => q(ready))
    await settle()
    expect(window.location.pathname + window.location.hash).toBe(path)
    expect(leaks(token)).toEqual([])
  }, TIMEOUT)

  it('같은 화면에서 #만 바뀌어도 같다', async () => {
    const [first, second] = [synthetic(), synthetic()]
    const { calls } = await bootApp(`/email-verification#token=${first}`, server, null)
    await until(() => expect(calls.filter((c) => c.endsWith('/confirm'))).toHaveLength(1))
    await go(`/email-verification#token=${second}`)
    await until(() => expect(calls.filter((c) => c.endsWith('/confirm'))).toHaveLength(2))
    await settle()
    expect(window.location.hash).toBe('')
    expect(leaks(first)).toEqual([])
    expect(leaks(second)).toEqual([])
  }, TIMEOUT)

  it('열려 있는 화면에서 주소의 #만 깨진 값으로 바뀌어도(브라우저 이동) 남지 않는다', async () => {
    const token = synthetic()
    await bootApp('/password-reset', server, null)
    await until(() => q('h1'))
    window.history.replaceState(null, '', `/password-reset#token=${token}%E0%A4`)
    window.dispatchEvent(new PopStateEvent('popstate', { state: null }))
    await settle()
    expect(window.location.hash).toBe('')
    expect(leaks(token)).toEqual([])
  }, TIMEOUT)

  it.each([
    ['이름 없이 값만', (t: string) => `/email-verification#${t}`],
    ['끝에 / 가 붙은 주소', (t: string) => `/email-verification/#token=${t}`],
    ['이름이 다른 값', (t: string) => `/password-reset#reset-${t}`],
    ['다른 공개 화면', (t: string) => `/notices#token=${t}`],
    ['메인 홈페이지에 값만', (t: string) => `/#${t}`],
    ['없는 주소', (t: string) => `/no-such-page#token=${t}`],
    ['인코딩이 깨진 값', (t: string) => `/password-reset#token=${t}%E0%A4`],
  ])('비정상 fragment(%s)도 남지 않는다', async (_n, url) => {
    const token = synthetic()
    await bootApp(url(token), server, null)
    await until(() => q('main, h1'))
    await settle()
    expect(leaks(token)).toEqual([])
  }, TIMEOUT)

  it.each([
    ['/mypage', '/mypage'],
    ['/transactions?category=FOOD&from=2026-11-01', '/transactions?category=FOOD&from=2026-11-01'],
  ])('로그인이 필요한 화면(%s): 돌아올 주소·저장소·이동 기록에 # 값이 남지 않고 경로와 조건은 그대로다', async (path, back) => {
    const token = synthetic()
    await bootApp(`${path}#token=${token}`, server, null)
    await until(() => q('#login-title'))
    await settle()
    expect(Object.fromEntries(new URLSearchParams(window.location.search))).toEqual({ redirect: back })
    await go('/notices')
    await settle()
    const kept = [window.location.href, JSON.stringify(window.history.state), JSON.stringify({ ...sessionStorage }), JSON.stringify({ ...localStorage })]
    expect(kept.map((s) => decodeURIComponent(s).includes(token))).toEqual([false, false, false, false])
    expect(leaks(token)).toEqual([])
  }, TIMEOUT)

  it('로그인이 필요한 화면의 #에 온 값은 로그인 전후에도 콘솔·선택자에 남지 않는다', async () => {
    const token = synthetic()
    await bootApp(`/home#token=${token}`, (c) => (c.url === '/me' ? undefined : server(c)), null)
    await until(() => q('#login-title'))
    type('input[name="email"]', 'x@example.test')
    type('input[name="password"]', 'any-value')
    q('form').dispatchEvent(new Event('submit', { cancelable: true, bubbles: true }))
    await settle()
    await go(`/notices#token=${token}`)
    await settle()
    expect(leaks(token)).toEqual([])
  }, TIMEOUT)
})

describe('앵커와 스크롤', () => {
  it('정해 둔 앵커만 요소로 넘기고 나머지는 맨 위다', async () => {
    const { createAppRouter, scrollBehavior } = await import('../router')
    const { createPinia, setActivePinia } = await import('pinia')
    setActivePinia(createPinia())
    const router = createAppRouter()
    const at = (path: string) => scrollBehavior.call(router, router.resolve(path) as never, router.resolve('/') as never, { left: 0, top: 900 })
    expect(at('/#service')).toEqual({ el: '#service', top: 0 })
    expect(at('/home#main')).toEqual({ el: '#main', top: 0 })
    for (const path of ['/', '/notices', '/email-verification#token=x', `/#${synthetic()}`, '/#services', '/#service=1']) expect(at(path)).toEqual({ top: 0 })
  })

  it('서비스 소개 앵커는 그 영역으로 가고, 일반 이동은 맨 위로 간다', async () => {
    await bootApp('/notices', server, null)
    await until(() => q('main'))
    const scrollTo = vi.mocked(window.scrollTo)
    scrollTo.mockClear()
    await go('/#service')
    await until(() => expect(scrollTo).toHaveBeenCalled())
    expect(selected).toContain('service')
    scrollTo.mockClear()
    await go('/notices')
    await until(() => expect(scrollTo).toHaveBeenCalledWith({ top: 0 }))
  }, TIMEOUT)
})
