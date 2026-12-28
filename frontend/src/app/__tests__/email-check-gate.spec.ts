// 금융 화면은 이메일 인증이 확인된 뒤에만 만든다(2026-12-23 사용자 승인 보완). 확인 전에는 금융 API 요청이 0건이어야 한다.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { TOKEN_KEY, bootApp, byText, cleanUp, okMe, protectedCalls, q, until, type Reply, type Server } from './bootApp'

const TIMEOUT = 20000
const ERROR: Reply = { status: 500, data: { code: 'INTERNAL_ERROR', message: '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.' } }
const LIMIT: Reply = { status: 429, data: { code: 'TOO_MANY_REQUESTS', message: '요청이 많습니다. 잠시 후 다시 시도해 주세요.' }, headers: { 'retry-after': '30' } }
const path = () => window.location.pathname
const session = () => window.sessionStorage.getItem(TOKEN_KEY)
const meCount = (calls: string[]) => calls.filter((c) => c === 'GET /me').length
const failed = () => expect(document.body.textContent).toContain('내 정보를 불러오지 못했습니다.')
const settle = () => new Promise((r) => setTimeout(r, 20))
const meServer =
  (me: () => Reply | Promise<Reply>): Server =>
  ({ url }) =>
    url === '/me' ? me() : undefined

afterEach(() => {
  vi.useRealTimers()
  cleanUp()
})

describe('인증 여부를 확인하지 못한 금융 화면', () => {
  it.each(['/transactions', '/transactions/import', '/finance', '/spending', '/balance', '/income-simulation', '/alerts'])(
    '%s: 직접 열어도 금융 요청 없이 안내와 다시 시도만 보여 주고 세션과 주소를 유지한다',
    async (at) => {
      const { calls } = await bootApp(at, meServer(() => ERROR))
      await until(failed)
      await settle()
      expect(protectedCalls(calls)).toEqual([])
      expect(path()).toBe(at)
      expect(session()).toBe('h.p.s')
      expect(document.querySelector('#home-unverified')).toBeNull()
      byText('다시 시도', '#main')
    },
    TIMEOUT,
  )

  it('다시 시도로 인증이 확인된 뒤에만 그 화면의 금융 조회를 시작한다', async () => {
    let reply = ERROR
    const { calls } = await bootApp('/finance', meServer(() => reply))
    await until(failed)
    byText('다시 시도', '#main').click()
    await until(() => expect(document.body.textContent).toContain('서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'))
    expect(protectedCalls(calls)).toEqual([])
    reply = okMe()
    await until(() => expect((byText('다시 시도', '#main') as HTMLButtonElement).disabled).toBe(false))
    byText('다시 시도', '#main').click()
    // 상단 알림의 점(P7-10)도 인증이 확인된 뒤에만 한 번 조회한다.
    await until(() => expect(protectedCalls(calls).sort()).toEqual(['GET /me/alerts', 'GET /me/financial-profile']))
    expect(path()).toBe('/finance')
    expect(calls.indexOf('GET /me/financial-profile')).toBeGreaterThan(calls.lastIndexOf('GET /me'))
  }, TIMEOUT)

  it('다시 시도 결과가 미인증이면 금융 요청 없이 이메일 인증 안내로 간다', async () => {
    let reply = ERROR
    const { calls } = await bootApp('/transactions', meServer(() => reply))
    await until(failed)
    reply = okMe({ emailVerified: false })
    byText('다시 시도', '#main').click()
    await until(() => expect(path()).toBe('/verify-required'))
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)

  it('다시 시도를 연달아 눌러도 요청은 한 번이다', async () => {
    let release: ((r: Reply) => void) | undefined
    let hold = false
    const { calls } = await bootApp('/finance', meServer(() => (hold ? new Promise<Reply>((r) => (release = r)) : ERROR)))
    await until(failed)
    hold = true
    const before = meCount(calls)
    const button = byText('다시 시도', '#main')
    button.click()
    button.click()
    await until(() => expect(release).toBeTypeOf('function'))
    button.click()
    await settle()
    expect(meCount(calls)).toBe(before + 1)
  }, TIMEOUT)
})

describe('429 대기 시간', () => {
  it('첫 응답이 429면 바로 대기 안내를 보이고, 대기 중에는 메뉴를 옮겨도 내 정보를 다시 요청하지 않는다', async () => {
    const { calls } = await bootApp('/finance', meServer(() => LIMIT))
    await until(failed)
    await until(() => q('.retry-notice'))
    expect((byText('다시 시도', '#main') as HTMLButtonElement).disabled).toBe(true)
    byText('거래 내역', '.sidebar').click()
    await until(() => expect(path()).toBe('/transactions'))
    byText('홈', '.sidebar').click()
    await until(() => expect(path()).toBe('/home'))
    await until(() => q('.retry-notice'))
    expect(meCount(calls)).toBe(1)
    expect(protectedCalls(calls)).toEqual([])
    expect(session()).toBe('h.p.s')
  }, TIMEOUT)

  it('대기 시간이 지나면 다시 요청할 수 있다', async () => {
    let reply = LIMIT
    const { calls } = await bootApp('/spending', meServer(() => reply))
    await until(() => q('.retry-notice'))
    const real = Date.now()
    vi.spyOn(Date, 'now').mockImplementation(() => real + 31_000)
    reply = okMe()
    await until(() => expect((byText('다시 시도', '#main') as HTMLButtonElement).disabled).toBe(false))
    byText('다시 시도', '#main').click()
    await until(() => q('#spending-total'))
    expect(meCount(calls)).toBe(2)
  }, TIMEOUT)

  it('대기는 그 세션에만 적용된다(로그아웃하고 다른 계정으로 로그인하면 바로 조회)', async () => {
    const { calls } = await bootApp('/finance', ({ url, token }) => {
      if (url === '/me') return token === 'v.v.v' ? okMe() : LIMIT
      if (url === '/auth/login') return { status: 200, data: { accessToken: 'v.v.v', tokenType: 'Bearer', expiresIn: 3600 } }
      return undefined
    })
    await until(() => q('.retry-notice'))
    q('.account__trigger').click()
    byText('로그아웃', '.account').click()
    await until(() => byText('로그인', '.public__nav'))
    byText('로그인', '.public__nav').click()
    await until(() => q('#login-title'))
    for (const name of ['email', 'password']) {
      const input = q<HTMLInputElement>(`input[name="${name}"]`)
      input.value = 'x@example.test'
      input.dispatchEvent(new Event('input', { bubbles: true }))
    }
    q('form').dispatchEvent(new Event('submit', { cancelable: true, bubbles: true }))
    await until(() => q('#home-recent'))
    expect(meCount(calls)).toBe(2)
  }, TIMEOUT)
})

describe('늦은 응답·이동', () => {
  it('확인이 끝나기 전에는 금융 화면을 만들지 않는다(느린 내 정보)', async () => {
    let release: ((r: Reply) => void) | undefined
    const { calls } = await bootApp('/transactions', meServer(() => new Promise<Reply>((r) => (release = r))))
    await until(() => expect(release).toBeTypeOf('function'))
    await settle()
    expect(protectedCalls(calls)).toEqual([])
    release!(okMe())
    await until(() => expect(protectedCalls(calls).length).toBeGreaterThan(0))
  }, TIMEOUT)

  it('다시 시도 중 로그아웃하면 늦은 성공 응답으로 금융 조회를 시작하지 않는다', async () => {
    let release: ((r: Reply) => void) | undefined
    let hold = false
    const { calls } = await bootApp('/finance', meServer(() => (hold ? new Promise<Reply>((r) => (release = r)) : ERROR)))
    await until(failed)
    hold = true
    byText('다시 시도', '#main').click()
    await until(() => expect(release).toBeTypeOf('function'))
    q('.account__trigger').click()
    byText('로그아웃', '.account').click()
    await until(() => byText('로그인', '.public__nav'))
    release!(okMe())
    await settle()
    expect(protectedCalls(calls)).toEqual([])
    expect(session()).toBeNull()
    expect(path()).toBe('/')
  }, TIMEOUT)

  it('확인하지 못한 화면에서 만료(401)를 받으면 로그인으로 가고 그 화면을 기억한다', async () => {
    let reply = ERROR
    await bootApp('/spending?period=LAST_MONTH', meServer(() => reply))
    await until(failed)
    reply = { status: 401, data: { code: 'UNAUTHORIZED', message: 'x' } }
    byText('다시 시도', '#main').click()
    await until(() => q('#login-title'))
    expect(new URLSearchParams(window.location.search).get('redirect')).toBe('/spending?period=LAST_MONTH')
    expect(session()).toBeNull()
  }, TIMEOUT)
})
