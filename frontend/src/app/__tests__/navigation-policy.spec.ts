// P7-6 이동 정책 A안(P7_FINAL_UI_SPEC §8.1.0·§8.1.0a). 실제 라우터·가드·화면을 함께 실행한다.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { TOKEN_KEY, bootApp, byText, cleanUp, okMe, protectedCalls, q, redirectParam, type, until, type Reply, type Server } from './bootApp'

const path = () => window.location.pathname
const session = () => window.sessionStorage.getItem(TOKEN_KEY)
const TIMEOUT = 20000
const settle = () => new Promise((r) => setTimeout(r))

let loginAs = 'v.v.v'
/** 토큰 n.n.n은 미인증 계정, 그 밖은 인증 완료 계정이다. */
const server: Server = ({ url, token }) => {
  if (url === '/auth/login') return { status: 200, data: { accessToken: loginAs, tokenType: 'Bearer', expiresIn: 3600 } }
  if (url === '/me') return token === 'n.n.n' ? okMe({ userId: 2, email: 'n@example.test', emailVerified: false }) : okMe({ email: 'v@example.test' })
  return undefined
}

async function signIn(token: string) {
  loginAs = token
  type('input[name="email"]', 'x@example.test')
  type('input[name="password"]', 'any-value')
  q('form').dispatchEvent(new Event('submit', { cancelable: true, bubbles: true }))
}

function clickLogout(): void {
  q('.account__trigger').click()
  byText('로그아웃', '.account').click()
}

afterEach(cleanUp)

describe('로그인 뒤 이동', () => {
  it('일반 로그인은 /home으로 가고 메인 홈페이지를 거치지 않는다', async () => {
    await bootApp('/login', server, null)
    await until(() => q('#login-title'))
    const seen: string[] = []
    const original = window.history.replaceState.bind(window.history)
    vi.spyOn(window.history, 'replaceState').mockImplementation((state, title, url) => {
      if (url) seen.push(new URL(String(url), window.location.href).pathname)
      original(state, title, url)
    })
    await signIn('v.v.v')
    await until(() => q('#home-recent'))
    expect(path()).toBe('/home')
    expect(seen).toContain('/home')
    expect(seen).not.toContain('/')
  }, TIMEOUT)

  it('로그인 화면의 헤더는 내 정보를 기다리는 동안 로그인 상태 헤더로 바뀌지 않는다', async () => {
    let release: ((r: Reply) => void) | undefined
    await bootApp('/login', (c) => (c.url === '/me' ? new Promise<Reply>((r) => (release = r)) : server(c)), null)
    await until(() => q('#login-title'))
    await signIn('v.v.v')
    await until(() => expect(release).toBeTypeOf('function'))
    await settle()
    expect(session()).toBe('v.v.v')
    byText('로그인', '.public__nav')
    expect(document.querySelector('.account__trigger')).toBeNull()
    release!(okMe())
    await until(() => q('#home-recent'))
  }, TIMEOUT)

  it('보호 화면에서 온 로그인은 그 화면으로 돌아간다', async () => {
    await bootApp('/spending?period=LAST_MONTH', server, null)
    await until(() => q('#login-title'))
    expect(redirectParam()).toBe('/spending?period=LAST_MONTH')
    await signIn('v.v.v')
    await until(() => expect(path()).toBe('/spending'))
    expect(window.location.search).toBe('?period=LAST_MONTH')
  }, TIMEOUT)

  it('미인증 로그인은 /home 인증 안내로 가고 금융 요청이 없다. 금융 메뉴와 버튼은 /verify-required로 간다', async () => {
    const { calls } = await bootApp('/login', server, null)
    await until(() => q('#login-title'))
    await signIn('n.n.n')
    await until(() => q('#home-unverified'))
    expect(path()).toBe('/home')
    byText('거래 내역', '.sidebar').click()
    await until(() => expect(path()).toBe('/verify-required'))
    byText('홈', '.sidebar').click()
    await until(() => q('#home-unverified'))
    byText('이메일 인증하기').click()
    await until(() => expect(path()).toBe('/verify-required'))
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)

  it('미인증 로그인에 보호 화면 redirect가 있어도 인증 안내를 우회하지 않는다', async () => {
    const { calls } = await bootApp('/login?redirect=/transactions', server, null)
    await until(() => q('#login-title'))
    await signIn('n.n.n')
    await until(() => expect(path()).toBe('/verify-required'))
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)
})

describe('로그인 상태의 메인 홈페이지', () => {
  it('/를 /home으로 돌리지 않고, [홈으로 가기]로 왕복해도 세션이 유지되며 내 정보를 다시 묻지 않는다', async () => {
    const { calls } = await bootApp('/', server)
    await until(() => q('.hero'))
    expect(path()).toBe('/')
    expect(session()).toBe('h.p.s')
    byText('홈으로 가기', '.public__nav').click()
    await until(() => q('#home-recent'))
    expect(path()).toBe('/home')
    expect(session()).toBe('h.p.s')
    expect(calls.filter((c) => c === 'GET /me')).toHaveLength(1)
  }, TIMEOUT)
})

describe('명시적 로그아웃', () => {
  it('계정 메뉴의 로그아웃은 /로 가고 세션을 지우며 헤더가 비로그인 상태로 바뀐다. 포커스는 본문으로 간다', async () => {
    await bootApp('/home', server)
    await until(() => q('#home-recent'))
    clickLogout()
    await until(() => expect(session()).toBeNull())
    await until(() => byText('회원가입', '.public__nav'))
    expect(path() + window.location.search).toBe('/')
    expect(document.querySelector('.account')).toBeNull()
    await until(() => expect(document.activeElement?.id).toBe('main'))
  }, TIMEOUT)

  it('내 정보 응답이 오기 전에 로그아웃하면 늦은 응답을 버린다', async () => {
    let release: ((r: Reply) => void) | undefined
    let first = 2
    await bootApp('/home', ({ url }) => {
      if (url !== '/me') return undefined
      if (first-- > 1) return { status: 500, data: { code: 'INTERNAL_ERROR', message: 'x' } }
      return new Promise<Reply>((r) => (release = r))
    })
    await until(() => byText('다시 시도'))
    byText('다시 시도').click()
    await until(() => expect(release).toBeTypeOf('function'))
    clickLogout()
    await until(() => byText('로그인', '.public__nav'))
    release!(okMe({ email: 'late@example.test' }))
    await settle()
    expect(session()).toBeNull()
    expect(document.body.textContent).not.toContain('late@example.test')
    byText('로그인', '.public__nav')
  }, TIMEOUT)

  it('저장하지 않은 재무정보가 있으면 이탈 확인을 먼저 묻고, 머무르면 세션과 입력을 유지한다', async () => {
    const profile = {
      currentBalance: 5_000_000,
      balanceAsOf: '2026-01-15',
      payCycle: 'MONTHLY',
      payAmount: 2_500_000,
      payday: 25,
      payAnchorDate: null,
      targetSavings: 300_000,
      monthlyIncome: 2_500_000,
      staleBalance: false,
      updatedAt: '2026-01-15T10:00:00+09:00',
      workDays: null,
      expectedMonthlyIncome: null,
    }
    await bootApp('/finance', (c) => (c.url === '/me/financial-profile' ? { status: 200, data: profile, headers: { etag: '"1"' } } : server(c)))
    const field = '.finance input[inputmode="numeric"]'
    await until(() => expect(q<HTMLInputElement>(field).value.replace(/,/g, '')).toBe('5000000'))
    type(field, '1234567')
    await settle()
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false)
    clickLogout()
    await until(() => expect(confirm).toHaveBeenCalledTimes(1))
    await settle()
    expect(path()).toBe('/finance')
    expect(session()).toBe('h.p.s')
    expect(q<HTMLInputElement>(field).value.replace(/,/g, '')).toBe('1234567')
    expect(document.activeElement).toBe(q('.account__trigger'))
    confirm.mockReturnValue(true)
    clickLogout()
    await until(() => expect(session()).toBeNull())
    expect(path()).toBe('/')
    expect(confirm).toHaveBeenCalledTimes(2)
  }, TIMEOUT)

  it('로그아웃 뒤 다른 계정으로 로그인하면 이전 계정 정보가 남지 않는다', async () => {
    await bootApp('/verify-required', server, 'n.n.n')
    await until(() => expect(document.body.textContent).toContain('n@example.test'))
    clickLogout()
    await until(() => byText('로그인', '.public__nav'))
    byText('로그인', '.public__nav').click()
    await until(() => q('#login-title'))
    expect(redirectParam()).toBeNull()
    await signIn('v.v.v')
    await until(() => q('#home-recent'))
    expect(document.body.textContent).not.toContain('n@example.test')
  }, TIMEOUT)
})

describe('세션 만료는 로그아웃과 구분한다', () => {
  it('사용 중 401이면 /가 아니라 로그인 화면으로 가고 보던 화면을 기억한다', async () => {
    await bootApp('/finance', (c) => (c.url === '/me/financial-profile' ? { status: 401, data: { code: 'UNAUTHORIZED', message: 'x' } } : server(c)))
    await until(() => q('#login-title'))
    expect(redirectParam()).toBe('/finance')
    expect(document.body.textContent).toContain('로그인이 필요합니다.')
  }, TIMEOUT)
})
