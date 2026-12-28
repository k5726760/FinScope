// 이메일 인증 상태 자동 갱신(P7-11B). 다른 탭·다른 기기에서 인증한 뒤 새로고침 없이 이어서 쓸 수 있어야 한다.
// main.ts를 그대로 실행하고 보낸 요청을 센다. 창 전환은 jsdom이 재현하지 못하므로 브라우저가 보내는 이벤트(focus·visibilitychange)를 보낸다.
import { afterEach, describe, expect, it } from 'vitest'
import { TOKEN_KEY, bootApp, byText, cleanUp, okMe, protectedCalls, q, type, until, type Reply } from './bootApp'

const TIMEOUT = 20000
const path = () => window.location.pathname
const meCount = (calls: string[]) => calls.filter((c) => c === 'GET /me').length
const settle = () => new Promise((r) => setTimeout(r, 30))
const focusWindow = () => window.dispatchEvent(new Event('focus'))
const showTab = () => document.dispatchEvent(new Event('visibilitychange'))
const unverified = () => okMe({ emailVerified: false })
const limit: Reply = { status: 429, data: { code: 'TOO_MANY_REQUESTS', message: '잠시 기다려 주세요.' }, headers: { 'retry-after': '30' } }
const error: Reply = { status: 500, data: { code: 'INTERNAL_ERROR', message: '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.' } }

/** 미인증으로 화면을 연 뒤 서버의 내 정보 응답을 바꿀 수 있는 앱. */
async function openUnverified(at: string, ready: string) {
  const server = { me: unverified as () => Reply | Promise<Reply> }
  const { calls } = await bootApp(at, ({ url, token }) => {
    if (url === '/me') return token === 'v.v.v' ? okMe({ userId: 2, email: 'b@example.test', emailVerified: false }) : server.me()
    if (url === '/auth/login') return { status: 200, data: { accessToken: 'v.v.v', tokenType: 'Bearer', expiresIn: 3600 } }
    return undefined
  })
  await until(() => q(ready))
  return { calls, server }
}

function logout(): void {
  q('.account__trigger').click()
  byText('로그아웃', '.account').click()
}

afterEach(cleanUp)

describe('창이 다시 포커스를 받으면(나란히 둔 창에서 인증)', () => {
  it('홈이 인증 뒤 내용으로 바뀌고, 금융 요청은 확인 뒤에만 나간다', async () => {
    const { calls, server } = await openUnverified('/home', '#home-unverified')
    server.me = () => okMe()
    expect(protectedCalls(calls)).toEqual([])
    focusWindow()
    await until(() => q('#home-recent'))
    expect(meCount(calls)).toBe(2)
    expect(calls.indexOf('GET /me/transactions')).toBeGreaterThan(calls.lastIndexOf('GET /me'))
  }, TIMEOUT)

  it('인증 안내 화면은 홈으로 이동한다', async () => {
    const { server } = await openUnverified('/verify-required', '#verify-headline')
    server.me = () => okMe()
    focusWindow()
    await until(() => expect(path()).toBe('/home'))
  }, TIMEOUT)

  it('마이페이지의 인증 표시와 사진 등록 제한이 함께 풀린다', async () => {
    const { server } = await openUnverified('/mypage', '#mypage-profile')
    expect((byText('사진 등록') as HTMLButtonElement).disabled).toBe(true)
    server.me = () => okMe()
    focusWindow()
    await until(() => expect((byText('사진 등록') as HTMLButtonElement).disabled).toBe(false))
    expect(document.body.textContent).not.toContain('이메일 인증하기')
    q('img[alt="인증된 이메일"]')
  }, TIMEOUT)

  it('탭으로 돌아올 때 두 이벤트가 함께 와도 한 번만 조회한다', async () => {
    const { calls } = await openUnverified('/home', '#home-unverified')
    showTab()
    focusWindow()
    await settle()
    expect(meCount(calls)).toBe(2)
    q('#home-unverified')
  }, TIMEOUT)

  it('이미 인증된 회원은 다시 조회하지 않는다', async () => {
    const { calls } = await bootApp('/home', ({ url }) => (url === '/me' ? okMe() : undefined))
    await until(() => q('#home-recent'))
    showTab()
    focusWindow()
    byText('거래 내역', '.sidebar').click()
    await until(() => expect(path()).toBe('/transactions'))
    await settle()
    expect(meCount(calls)).toBe(1)
  }, TIMEOUT)

  it('화면을 떠난 뒤에는 조회하지 않는다', async () => {
    const { calls } = await openUnverified('/home', '#home-unverified')
    byText('마이페이지', '.sidebar').click()
    await until(() => q('#mypage-profile'))
    const before = meCount(calls)
    focusWindow()
    await settle()
    expect(meCount(calls)).toBe(before + 1)
  }, TIMEOUT)
})

describe('미인증 회원이 인증이 필요한 화면으로 이동하면(다른 기기에서 인증)', () => {
  it('서버가 인증 완료라고 답하면 그 화면을 바로 연다', async () => {
    const { calls, server } = await openUnverified('/home', '#home-unverified')
    server.me = () => okMe()
    byText('거래 내역', '.sidebar').click()
    await until(() => expect(protectedCalls(calls)).toContain('GET /me/transactions'))
    expect(path()).toBe('/transactions')
    expect(meCount(calls)).toBe(2)
    expect(calls.indexOf('GET /me/transactions')).toBeGreaterThan(calls.lastIndexOf('GET /me'))
  }, TIMEOUT)

  it('아직 미인증이면 한 번만 확인하고 금융 요청 없이 인증 안내로 간다', async () => {
    const { calls } = await openUnverified('/home', '#home-unverified')
    byText('거래 내역', '.sidebar').click()
    await until(() => q('#verify-headline'))
    await settle()
    expect(path()).toBe('/verify-required')
    expect(meCount(calls)).toBe(2)
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)

  it('인증이 필요 없는 화면으로 갈 때는 다시 조회하지 않는다', async () => {
    const { calls } = await openUnverified('/home', '#home-unverified')
    byText('마이페이지', '.sidebar').click()
    await until(() => q('#mypage-profile'))
    byText('홈', '.sidebar').click()
    await until(() => q('#home-unverified'))
    expect(meCount(calls)).toBe(1)
  }, TIMEOUT)

  it('확인에 실패하면 미인증 상태를 그대로 두고, 429 대기 중에는 다시 요청하지 않는다', async () => {
    const { calls, server } = await openUnverified('/home', '#home-unverified')
    server.me = () => error
    byText('거래 내역', '.sidebar').click()
    await until(() => q('#verify-headline'))
    server.me = () => limit
    focusWindow()
    await until(() => expect(meCount(calls)).toBe(3))
    await settle()
    focusWindow()
    byText('소비 분석', '.sidebar').click()
    await settle()
    expect(meCount(calls)).toBe(3)
    expect(path()).toBe('/verify-required')
    expect(window.sessionStorage.getItem(TOKEN_KEY)).toBe('h.p.s')
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)

  it('점검 중에는 확인하지 않고 점검 안내로 간다', async () => {
    let on = false
    const { calls } = await bootApp('/verify-required', ({ url }) => {
      if (url === '/me') return unverified()
      if (url === '/service-status') return { status: 200, data: { mode: on ? 'ON' : 'OFF', message: null, expectedEndAt: null, checkedAt: '2026-12-28T10:00:00+09:00' } }
      return undefined
    })
    await until(() => q('#verify-headline'))
    on = true
    const { useServiceStatusStore } = await import('@/stores/serviceStatus')
    await useServiceStatusStore().refresh()
    byText('거래 내역', '.sidebar').click()
    await until(() => expect(path()).toBe('/maintenance'))
    expect(meCount(calls)).toBe(1)
  }, TIMEOUT)

  it('확인 중 401이면 로그인으로 가고 가려던 화면을 기억한다', async () => {
    const { calls, server } = await openUnverified('/home', '#home-unverified')
    server.me = () => ({ status: 401, data: { code: 'UNAUTHORIZED', message: 'x' } })
    byText('거래 내역', '.sidebar').click()
    await until(() => q('#login-title'))
    expect(new URLSearchParams(window.location.search).get('redirect')).toBe('/transactions')
    expect(window.sessionStorage.getItem(TOKEN_KEY)).toBeNull()
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)
})

describe('[이메일 인증하기]를 누르면(P7-11C2 M1)', () => {
  const FAILED = '이메일 인증 상태를 확인하지 못했습니다.'
  it.each([
    ['/home', '#home-unverified', '#home-recent'],
    ['/mypage', '#mypage-profile', 'img[alt="인증된 이메일"]'],
  ])('%s: 이미 인증했으면 안내로 가지 않고 인증된 화면으로 바뀐다', async (at, ready, done) => {
    const { calls, server } = await openUnverified(at, ready)
    server.me = () => okMe()
    byText('이메일 인증하기', '#main').click()
    await until(() => q(done))
    expect(path()).toBe(at)
    expect(meCount(calls)).toBe(2)
    expect(calls.filter((c) => c.startsWith('POST'))).toEqual([])
  }, TIMEOUT)

  it.each([
    ['/home', '#home-unverified'],
    ['/mypage', '#mypage-profile'],
  ])('%s: 아직 미인증이면 한 번 확인하고 안내로 가며 메일을 보내지 않는다', async (at, ready) => {
    const { calls } = await openUnverified(at, ready)
    byText('이메일 인증하기', '#main').click()
    await until(() => q('#verify-headline'))
    await settle()
    expect(path()).toBe('/verify-required')
    expect(meCount(calls)).toBe(2)
    expect(calls.filter((c) => c.startsWith('POST'))).toEqual([])
  }, TIMEOUT)

  it('연달아 누르거나 창 복귀와 겹쳐도 한 번만 조회한다', async () => {
    const { calls, server } = await openUnverified('/home', '#home-unverified')
    let release: ((r: Reply) => void) | undefined
    server.me = () => new Promise<Reply>((r) => (release = r))
    focusWindow()
    const link = byText('이메일 인증하기', '#main')
    link.click()
    link.click()
    focusWindow()
    await until(() => expect(release).toBeTypeOf('function'))
    await settle()
    expect(meCount(calls)).toBe(2)
    release!(okMe())
    await until(() => q('#home-recent'))
    expect(path()).toBe('/home')
  }, TIMEOUT)

  it('서버 오류면 이동하지 않고 확인하지 못했다고 알리며, 다시 누르면 확인한다', async () => {
    const { calls, server } = await openUnverified('/home', '#home-unverified')
    server.me = () => error
    byText('이메일 인증하기', '#main').click()
    await until(() => expect(q('#main').textContent).toContain(FAILED))
    expect(path()).toBe('/home')
    expect(protectedCalls(calls)).toEqual([])
    server.me = () => okMe()
    byText('이메일 인증하기', '#main').click()
    await until(() => q('#home-recent'))
  }, TIMEOUT)

  it('429면 대기 시간 동안 다시 조회하지 않는다', async () => {
    const { calls, server } = await openUnverified('/home', '#home-unverified')
    server.me = () => limit
    byText('이메일 인증하기', '#main').click()
    await until(() => expect(q('#main').textContent).toContain(FAILED))
    byText('이메일 인증하기', '#main').click()
    await settle()
    expect(meCount(calls)).toBe(2)
    expect(path()).toBe('/home')
  }, TIMEOUT)

  it('401이면 로그인으로 간다', async () => {
    const { server } = await openUnverified('/home', '#home-unverified')
    server.me = () => ({ status: 401, data: { code: 'UNAUTHORIZED', message: 'x' } })
    byText('이메일 인증하기', '#main').click()
    await until(() => q('#login-title'))
    expect(window.sessionStorage.getItem(TOKEN_KEY)).toBeNull()
  }, TIMEOUT)

  it('확인 중 로그아웃하면 늦은 응답으로 이동하지 않는다', async () => {
    const { server } = await openUnverified('/home', '#home-unverified')
    let release: ((r: Reply) => void) | undefined
    server.me = () => new Promise<Reply>((r) => (release = r))
    byText('이메일 인증하기', '#main').click()
    await until(() => expect(release).toBeTypeOf('function'))
    logout()
    await until(() => byText('로그인', '.public__nav'))
    release!(unverified())
    await settle()
    expect(path()).toBe('/')
    expect(window.sessionStorage.getItem(TOKEN_KEY)).toBeNull()
  }, TIMEOUT)
})

describe('확인 중 로그아웃·계정 전환', () => {
  it('로그아웃한 뒤 늦게 온 인증 완료 응답은 버린다', async () => {
    const { calls, server } = await openUnverified('/home', '#home-unverified')
    let release: ((r: Reply) => void) | undefined
    server.me = () => new Promise<Reply>((r) => (release = r))
    focusWindow()
    await until(() => expect(release).toBeTypeOf('function'))
    logout()
    await until(() => byText('로그인', '.public__nav'))
    release!(okMe())
    await settle()
    expect(path()).toBe('/')
    expect(window.sessionStorage.getItem(TOKEN_KEY)).toBeNull()
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)

  it('다른 계정으로 로그인하면 이전 계정의 늦은 응답이 새 계정에 섞이지 않는다', async () => {
    const { calls, server } = await openUnverified('/verify-required', '#verify-headline')
    let release: ((r: Reply) => void) | undefined
    server.me = () => new Promise<Reply>((r) => (release = r))
    focusWindow()
    await until(() => expect(release).toBeTypeOf('function'))
    logout()
    await until(() => byText('로그인', '.public__nav'))
    byText('로그인', '.public__nav').click()
    await until(() => q('#login-title'))
    type('input[name="email"]', 'b@example.test')
    type('input[name="password"]', 'any-value')
    q('form').dispatchEvent(new Event('submit', { cancelable: true, bubbles: true }))
    await until(() => q('#home-unverified'))
    release!(okMe())
    await settle()
    q('#home-unverified')
    byText('마이페이지', '.sidebar').click()
    await until(() => q('#mypage-profile'))
    expect(q('#main').textContent).toContain('b@example.test')
    expect(q('#main').textContent).not.toContain('a@example.test')
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)
})
