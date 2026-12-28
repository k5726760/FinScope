import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { LoginResponse } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { setFlowNotice } from '../flowNotice'
import LoginView from '../LoginView.vue'
import { deferred, httpError, me, mountAt } from './support'

vi.mock('@/api/endpoints/auth', () => ({ login: vi.fn<() => Promise<LoginResponse>>() }))
vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => Promise<unknown>>() }))
import { login } from '@/api/endpoints/auth'
import { fetchMe } from '@/api/endpoints/account'

// 테스트 전용 가짜 값(실제 비밀번호 아님)
const SECRET = 'Passw0rd!'

const ok: LoginResponse = { accessToken: 'h.p.s', tokenType: 'Bearer', expiresIn: 3600 }

beforeEach(() => {
  window.sessionStorage.clear()
  vi.mocked(login).mockReset()
  vi.mocked(fetchMe).mockReset().mockResolvedValue({ me: me(), etag: '"0"' })
})
afterEach(() => {
  document.body.innerHTML = ''
  vi.useRealTimers()
})

async function fill(w: Awaited<ReturnType<typeof mountAt>>['wrapper'], email: string, password: string) {
  await w.find('input[type="email"]').setValue(email)
  await w.find('input[name="password"]').setValue(password)
}

describe('로그인 화면', () => {
  it('성공(200 + 토큰)일 때만 세션을 시작하고 허용된 내부 경로로 이동한다', async () => {
    vi.mocked(login).mockResolvedValue(ok)
    const { wrapper, router } = await mountAt(LoginView, '/login?redirect=/spending%3Fperiod%3DTHIS_MONTH')
    await fill(wrapper, ' a@example.test ', SECRET)
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(login).toHaveBeenCalledWith({ email: 'a@example.test', password: SECRET })
    expect(useAuthStore().token).toBe('h.p.s')
    expect(useAuthStore().me?.email).toBe('a@example.test')
    expect(router.currentRoute.value.fullPath).toBe('/spending?period=THIS_MONTH')
  })

  it('외부 주소 redirect는 무시하고 홈으로 간다', async () => {
    vi.mocked(login).mockResolvedValue(ok)
    const { wrapper, router } = await mountAt(LoginView, '/login?redirect=https://evil.test')
    await fill(wrapper, 'a@example.test', SECRET)
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/home')
  })

  it('성공 응답이라도 토큰 모양이 아니면 로그인으로 처리하지 않는다', async () => {
    vi.mocked(login).mockResolvedValue({ accessToken: 'not-a-token', tokenType: 'Bearer', expiresIn: 3600 })
    const { wrapper, router } = await mountAt(LoginView, '/login')
    await fill(wrapper, 'a@example.test', SECRET)
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(useAuthStore().token).toBeNull()
    expect(router.currentRoute.value.path).toBe('/login')
    expect(wrapper.find('.auth__form-error').text()).toBe('서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
  })

  it('401은 서버 문구를 폼 오류(role=alert)로 보여 주고 세션을 만들지 않는다', async () => {
    vi.mocked(login).mockRejectedValue(httpError(401, 'INVALID_CREDENTIALS', '이메일 또는 비밀번호가 올바르지 않습니다.'))
    const { wrapper } = await mountAt(LoginView, '/login')
    await fill(wrapper, 'a@example.test', 'wrong')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    const err = wrapper.find('.auth__form-error')
    expect(err.attributes('role')).toBe('alert')
    expect(err.text()).toBe('이메일 또는 비밀번호가 올바르지 않습니다.')
    expect(useAuthStore().token).toBeNull()
  })

  it('빈 입력은 요청하지 않고 입력란 오류로 연결한다(aria-invalid·aria-describedby)', async () => {
    const { wrapper } = await mountAt(LoginView, '/login')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(login).not.toHaveBeenCalled()
    const input = wrapper.find('input[type="email"]')
    expect(input.attributes('aria-invalid')).toBe('true')
    const describedBy = input.attributes('aria-describedby') ?? ''
    const ids = describedBy.split(' ')
    expect(document.getElementById(ids[ids.length - 1]!)?.textContent).toBe('이메일을 입력해 주세요.')
    expect(document.activeElement).toBe(input.element)
  })

  it('진행 중에는 다시 제출해도 요청이 한 번만 간다', async () => {
    const d = deferred<LoginResponse>()
    vi.mocked(login).mockReturnValue(d.promise)
    const { wrapper } = await mountAt(LoginView, '/login')
    await fill(wrapper, 'a@example.test', SECRET)
    await wrapper.find('form').trigger('submit')
    await wrapper.find('form').trigger('submit')
    await wrapper.find('form').trigger('submit')
    expect(login).toHaveBeenCalledTimes(1)
    expect(wrapper.find('button[type="submit"]').attributes('aria-busy')).toBe('true')
    d.resolve(ok)
    await flushPromises()
  })

  it('429: 서버 문구와 Retry-After 남은 시간, 제한이 끝날 때까지 제출 불가', async () => {
    vi.useFakeTimers()
    vi.mocked(login).mockRejectedValue(httpError(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 185 }))
    const { wrapper } = await mountAt(LoginView, '/login')
    await fill(wrapper, 'a@example.test', SECRET)
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.retry-notice__title').text()).toBe('시도 횟수가 너무 많습니다.')
    expect(wrapper.find('.retry-notice__detail').text()).toBe('잠시 후 다시 시도해 주세요.')
    expect(wrapper.find('.retry-notice__value').text()).toBe('약 4분 후')
    // 매초 바뀌는 표시는 화면 읽기 프로그램에 숨기고, 알림 영역 안의 시간은 시작 값으로 고정
    expect(wrapper.find('.retry-notice__time').attributes('aria-hidden')).toBe('true')
    expect(wrapper.find('[role="alert"] .visually-hidden').text()).toBe('다시 시도 가능: 약 4분 후')
    const btn = wrapper.find('button[type="submit"]')
    expect(btn.attributes('disabled')).toBeDefined()
    await wrapper.find('form').trigger('submit')
    expect(login).toHaveBeenCalledTimes(1)
    vi.advanceTimersByTime(186_000)
    await flushPromises()
    expect(wrapper.find('.retry-notice').exists()).toBe(false)
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeUndefined()
  })

  it('429에 Retry-After가 없으면 시간 표시·제출 제한을 만들지 않는다', async () => {
    vi.mocked(login).mockRejectedValue(httpError(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: null }))
    const { wrapper } = await mountAt(LoginView, '/login')
    await fill(wrapper, 'a@example.test', SECRET)
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.retry-notice').exists()).toBe(true)
    expect(wrapper.find('.retry-notice__time').exists()).toBe(false)
    expect(wrapper.find('[role="alert"] .visually-hidden').exists()).toBe(false)
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeUndefined()
  })

  it('503 점검은 서버 문구와 점검 안내 링크', async () => {
    vi.mocked(login).mockRejectedValue(httpError(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.'))
    const { wrapper } = await mountAt(LoginView, '/login')
    await fill(wrapper, 'a@example.test', SECRET)
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.auth__form-error').text()).toContain('서비스 점검 중입니다.')
    expect(wrapper.find('.auth__form-error a').attributes('href')).toBe('/maintenance')
  })

  it('세션 만료로 온 경우 한 번만 "로그인이 필요합니다." 안내', async () => {
    setFlowNotice({ kind: 'session-expired' })
    const first = await mountAt(LoginView, '/login')
    expect(first.wrapper.text()).toContain('로그인이 필요합니다.')
    first.wrapper.unmount()
    const second = await mountAt(LoginView, '/login')
    expect(second.wrapper.text()).not.toContain('로그인이 필요합니다.')
  })

  it('비밀번호 보기 버튼: 접근 가능한 이름과 입력 유형 전환', async () => {
    const { wrapper } = await mountAt(LoginView, '/login')
    const toggle = wrapper.find('.text-field__reveal')
    const input = wrapper.find('input[name="password"]')
    expect(toggle.attributes('aria-label')).toBe('비밀번호 보기')
    expect(toggle.attributes('aria-controls')).toBe(input.attributes('id'))
    await toggle.trigger('click')
    expect(wrapper.find('input[name="password"]').attributes('type')).toBe('text')
    expect(toggle.attributes('aria-label')).toBe('비밀번호 숨기기')
    expect(toggle.text()).toBe('숨기기')
  })
})
