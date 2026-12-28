// 홈의 인증 상태 분기. 실제 라우터·HTTP 계층으로 실행하고 보낸 요청을 센다.
import { afterEach, describe, expect, it } from 'vitest'
import { bootApp, byText, cleanUp, okMe, protectedCalls, q, until, type Reply } from '@/app/__tests__/bootApp'

const TIMEOUT = 20000
const fail: Reply = { status: 500, data: { code: 'INTERNAL_ERROR', message: '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.' } }
const meCalls = (calls: string[]) => calls.filter((c) => c === 'GET /me').length

afterEach(cleanUp)

describe('미인증 홈', () => {
  it('인증 안내, 가입한 이메일, 이동 버튼 두 개만 순서대로 보여 주고 금융·알림 요청을 보내지 않는다', async () => {
    const { calls } = await bootApp('/home', ({ url }) => (url === '/me' ? okMe({ emailVerified: false }) : undefined))
    await until(() => q('#home-unverified'))
    expect(q('#home-unverified').textContent).toBe('이메일 인증이 필요합니다.')
    expect(q('.home-notice').textContent).toBe('인증을 완료하면 거래 내역과 분석 결과를 이용할 수 있습니다.')
    const actions = Array.from(q('#main').querySelectorAll('a, button')).map((e) => [e.textContent, e.getAttribute('href')])
    expect(actions).toEqual([
      ['이메일 인증하기', '/verify-required'],
      ['마이페이지로 이동', '/mypage'],
    ])
    expect(Array.from(q('.auth__state').children).map((e) => e.textContent)).toEqual([
      '',
      '이메일 인증이 필요합니다.',
      '인증을 완료하면 거래 내역과 분석 결과를 이용할 수 있습니다.',
      'a@example.test',
      '이메일 인증하기마이페이지로 이동',
    ])
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)

  it('다른 탭에서 인증을 마치고 돌아오면 서버에서 다시 확인한 뒤에만 홈 내용으로 바뀐다', async () => {
    let verified = false
    const { calls } = await bootApp('/home', ({ url }) => (url === '/me' ? okMe({ emailVerified: verified }) : undefined))
    await until(() => q('#home-unverified'))
    document.dispatchEvent(new Event('visibilitychange'))
    await until(() => expect(meCalls(calls)).toBe(2))
    await new Promise((r) => setTimeout(r)) // 앞선 확인이 끝난 뒤 다음 확인을 시작한다(진행 중인 같은 GET은 공유됨)
    q('#home-unverified')
    verified = true
    document.dispatchEvent(new Event('visibilitychange'))
    await until(() => q('#home-recent'))
  }, TIMEOUT)
})

describe('인증 여부를 확인하지 못한 홈', () => {
  it('금융 요청 없이 안내하고, 다시 시도가 성공하면 홈 내용을 보여 준다', async () => {
    let ok = false
    const { calls } = await bootApp('/home', ({ url }) => (url === '/me' ? (ok ? okMe() : fail) : undefined))
    await until(() => byText('다시 시도'))
    expect(document.body.textContent).toContain('내 정보를 불러오지 못했습니다.')
    expect(document.querySelector('#home-recent')).toBeNull()
    byText('다시 시도').focus()
    byText('다시 시도').click()
    await until(() => expect(q('.status-message__detail').textContent).toBe('서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'))
    await until(() => expect(document.activeElement).toBe(byText('다시 시도')))
    expect(protectedCalls(calls)).toEqual([])
    ok = true
    byText('다시 시도').click()
    await until(() => q('#home-recent'))
    // 확인이 끝난 뒤에만 홈 조회가 나간다(그 전까지 0건은 위에서 확인). 미등록 응답이라 런웨이·예산은 요청하지 않는다.
    await until(() =>
      expect(protectedCalls(calls).sort()).toEqual(['GET /categories', 'GET /me/alerts', 'GET /me/financial-profile', 'GET /me/spending/summary', 'GET /me/transactions']),
    )
    expect(calls.indexOf('GET /me/financial-profile')).toBeGreaterThan(calls.lastIndexOf('GET /me'))
  }, TIMEOUT)

  it('429면 서버의 대기 시간 동안 다시 시도를 막는다', async () => {
    let limited = false
    const limit: Reply = { status: 429, data: { code: 'TOO_MANY_REQUESTS', message: '잠시 기다려 주세요.' }, headers: { 'retry-after': '30' } }
    const { calls } = await bootApp('/home', ({ url }) => (url === '/me' ? (limited ? limit : fail) : undefined))
    await until(() => byText('다시 시도'))
    limited = true
    const before = meCalls(calls)
    byText('다시 시도').click()
    await until(() => q('.retry-notice'))
    expect((byText('다시 시도') as HTMLButtonElement).disabled).toBe(true)
    byText('다시 시도').click()
    expect(meCalls(calls)).toBe(before + 1)
  }, TIMEOUT)
})
