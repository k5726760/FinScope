// 회원가입 → 메인 홈페이지 → 직접 로그인(P7-9 보완 1). 실제 라우터·가드·화면을 함께 실행한다.
import { afterEach, describe, expect, it } from 'vitest'
import { TOKEN_KEY, bootApp, byText, cleanUp, go, okMe, protectedCalls, q, type, until, type Server } from './bootApp'

const TIMEOUT = 20000
const DONE = '회원가입이 완료되었습니다.'
const dialog = () => document.querySelector<HTMLElement>('[role="dialog"]')
const FAKE = 'any-value1!' // 테스트 전용 가짜 값

function server(emailVerified: boolean): Server {
  return ({ url }) => {
    if (url === '/auth/signup') return { status: 201, data: { userId: 7, email: 'n@example.test', createdAt: '2026-12-24T10:00:00+09:00' } }
    if (url === '/auth/login') return { status: 200, data: { accessToken: 'n.n.n', tokenType: 'Bearer', expiresIn: 3600 } }
    if (url === '/me') return okMe({ userId: 7, email: 'n@example.test', emailVerified })
    return undefined
  }
}
const submit = () => q('form').dispatchEvent(new Event('submit', { cancelable: true, bubbles: true }))

async function signUp(emailVerified: boolean) {
  const app = await bootApp('/signup', server(emailVerified), null)
  await until(() => q('#signup-title'))
  type('input[name="email"]', 'n@example.test')
  type('input[name="new-password"]', FAKE)
  type('input[name="new-password-confirm"]', FAKE)
  submit()
  await until(() => q('#hero-title'))
  return app
}

afterEach(cleanUp)

describe('회원가입 뒤 이동', () => {
  it('로그인 없이 메인 홈페이지로 가고 안내는 한 번만 보인다', async () => {
    const { calls } = await signUp(false)
    expect(window.location.pathname + window.location.search).toBe('/')
    await until(() => q('[role="dialog"]'))
    const box = dialog()!
    expect(document.getElementById(box.getAttribute('aria-labelledby')!)?.textContent).toBe(DONE)
    expect(document.getElementById(box.getAttribute('aria-describedby')!)?.textContent).toBe('이메일 인증 메일을 확인해 주세요.')
    expect(document.querySelector('.landing__done')).toBeNull()
    expect(q('.public__nav').textContent).toContain('로그인')
    expect(document.querySelector('.account__trigger')).toBeNull()
    expect(window.sessionStorage.getItem(TOKEN_KEY)).toBeNull()
    expect(calls.filter((c) => /login|\/me|email-verification/.test(c))).toEqual([])
    byText('확인', '[role="dialog"]').click()
    await until(() => expect(dialog()).toBeNull())
    expect(document.activeElement?.id).toBe('main')
    await go('/notices')
    await go('/')
    await until(() => q('#hero-title'))
    expect(document.body.textContent).not.toContain(DONE)
    await go('/login')
    await until(() => q('#login-title'))
    expect(document.body.textContent).not.toContain(DONE)
    expect(dialog()).toBeNull()
  }, TIMEOUT)

  it('새로고침하면 안내가 다시 나오지 않는다', async () => {
    await signUp(false)
    cleanUp()
    await bootApp('/', server(false), null)
    await until(() => q('#hero-title'))
    expect(document.body.textContent).not.toContain(DONE)
    expect(dialog()).toBeNull()
  }, TIMEOUT)

  it('대화상자를 닫지 않고 뒤로 가거나 다른 화면에 다녀와도 다시 나오지 않는다', async () => {
    await signUp(false)
    await until(() => q('[role="dialog"]'))
    await go('/notices')
    await until(() => expect(dialog()).toBeNull())
    window.history.back()
    await until(() => q('#hero-title'))
    expect(dialog()).toBeNull()
  }, TIMEOUT)

  it.each([
    ['이메일 미인증', false, '#home-unverified', false],
    ['이메일 인증 완료', true, '#home-recent', true],
  ])('이어서 직접 로그인하면 /home에서 인증 상태에 맞는 화면을 보고, 미인증이면 금융 요청이 없다: %s', async (_n, verified, ready, asksFinance) => {
    const { calls } = await signUp(verified)
    await go('/login')
    await until(() => q('#login-title'))
    type('input[name="email"]', 'n@example.test')
    type('input[name="password"]', FAKE)
    submit()
    await until(() => expect(window.location.pathname).toBe('/home'))
    await until(() => q(ready))
    expect(calls.filter((c) => c === 'POST /auth/login')).toHaveLength(1)
    expect(protectedCalls(calls).length > 0).toBe(asksFinance)
  }, TIMEOUT)
})
