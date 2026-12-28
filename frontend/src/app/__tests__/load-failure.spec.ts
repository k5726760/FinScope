// 화면 파일을 불러오지 못했을 때: 안내와 [다시 시도], 지금 화면과 입력 유지, 자동 재시도 없음, 접근 판단 유지.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { bootApp, byText, cleanUp, go, okMe, q, type, until } from './bootApp'

const TIMEOUT = 20_000
const NOTICES = '@/features/notices/NoticeListView.vue'
const FAILED = '화면을 불러오지 못했습니다.'
const shown = () => document.body.textContent?.includes(FAILED)

let broken = true
let loads = 0
beforeEach(() => {
  broken = true
  loads = 0
  vi.spyOn(console, 'error').mockImplementation(() => {})
  vi.spyOn(console, 'warn').mockImplementation(() => {})
})
afterEach(() => {
  vi.doUnmock('../routes')
  cleanUp()
})

/** 공지 목록 화면 파일만 실패하게 한다(broken을 끄면 불러온다). */
function breakNotices(): void {
  vi.doMock('../routes', async (original) => {
    const mod = await original<typeof import('../routes')>()
    const routes = mod.routes.map((r) =>
      r.path !== '/notices'
        ? r
        : { ...r, component: () => ((loads += 1), broken ? Promise.reject(new TypeError('Failed to fetch dynamically imported module')) : import(/* @vite-ignore */ NOTICES)) },
    )
    return { ...mod, routes }
  })
}

describe('화면 파일 로드 실패', () => {
  it('지금 화면과 입력을 그대로 두고 안내한다. 자동으로 다시 불러오지 않고, 누르면 한 번씩만 다시 시도한다', async () => {
    breakNotices()
    await bootApp('/login', () => undefined, null)
    await until(() => q('input[name="email"]'))
    type('input[name="email"]', 'a@example.test')
    byText('공지사항').click()
    await until(() => expect(shown()).toBe(true))
    expect(q('.load-failed [role="alert"]').textContent).toContain('잠시 후 다시 시도해 주세요.')
    expect(q('.load-failed').textContent).not.toContain('네트워크')
    expect(q<HTMLInputElement>('input[name="email"]').value).toBe('a@example.test')
    expect(window.location.pathname).toBe('/login')
    await new Promise((r) => setTimeout(r, 300))
    expect(loads).toBe(1)

    byText('다시 시도').focus()
    byText('다시 시도').click()
    byText('다시 시도').click() // 불러오는 동안 연달아 눌러도 한 번만 시도한다
    await until(() => expect(q('.load-failed').textContent).toContain('문제가 계속되면 페이지를 새로고침해 주세요.'))
    expect(loads).toBe(2)
    await until(() => expect(document.activeElement).toBe(byText('다시 시도')))

    broken = false
    byText('다시 시도').click()
    await until(() => q('.notices'))
    expect(window.location.pathname).toBe('/notices')
    expect(shown()).toBe(false)
    await until(() => expect(document.activeElement).toBe(q('#main')))
  }, TIMEOUT)

  it('다른 화면으로 이동하면 안내가 사라진다', async () => {
    breakNotices()
    await bootApp('/login', () => undefined, null)
    await until(() => q('input[name="email"]'))
    byText('공지사항').click()
    await until(() => expect(shown()).toBe(true))
    byText('회원가입').click()
    await until(() => expect(window.location.pathname).toBe('/signup'))
    expect(shown()).toBe(false)
  }, TIMEOUT)

  it('첫 화면부터 실패해도 안내와 다시 시도가 있다', async () => {
    breakNotices()
    await bootApp('/notices', ({ url }) => (url === '/me' ? okMe() : undefined))
    await until(() => expect(shown()).toBe(true))
    broken = false
    byText('다시 시도').click()
    await until(() => q('.notices'))
    expect(shown()).toBe(false)
  }, TIMEOUT)

  it('먼저 누른 화면이 늦게 실패해도 이미 옮겨 간 화면에는 알리지 않는다', async () => {
    let fail: (e: Error) => void = () => {}
    vi.doMock('../routes', async (original) => {
      const mod = await original<typeof import('../routes')>()
      return { ...mod, routes: mod.routes.map((r) => (r.path !== '/notices' ? r : { ...r, component: () => ((loads += 1), new Promise<never>((_, reject) => (fail = reject))) })) }
    })
    await bootApp('/login', () => undefined, null)
    await until(() => q('input[name="email"]'))
    byText('공지사항').click()
    await until(() => expect(loads).toBe(1))
    await go('/signup')
    fail(new TypeError('Failed to fetch dynamically imported module'))
    await new Promise((r) => setTimeout(r, 100))
    expect(window.location.pathname).toBe('/signup')
    expect(shown()).toBe(false)
  }, TIMEOUT)
})
