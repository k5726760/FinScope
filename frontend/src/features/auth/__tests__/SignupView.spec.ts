import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { LoginResponse, SignupResponse } from '@/api/types'
import { SESSION_STORAGE_KEY, useAuthStore } from '@/stores/auth'
import { takeFlowNotice } from '../flowNotice'
import SignupView from '../SignupView.vue'
import { deferred, httpError, me, mountAt } from './support'

vi.mock('@/api/endpoints/auth', () => ({
  login: vi.fn<() => Promise<LoginResponse>>(),
  signup: vi.fn<() => Promise<SignupResponse>>(),
}))
vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => Promise<unknown>>() }))
import { login, signup } from '@/api/endpoints/auth'
import { fetchMe } from '@/api/endpoints/account'

// 테스트 전용 가짜 값(실제 비밀번호 아님)
const SECRET = 'Passw0rd!'
const OTHER_SECRET = 'Passw0rd?'

const created: SignupResponse = { userId: 7, email: 'new@example.test', createdAt: '2026-12-22T10:00:00+09:00' }

beforeEach(() => {
  window.sessionStorage.clear()
  takeFlowNotice()
  vi.mocked(login).mockReset()
  vi.mocked(signup).mockReset()
  vi.mocked(fetchMe).mockReset().mockResolvedValue({ me: me({ email: 'new@example.test', emailVerified: false }), etag: '"0"' })
})
afterEach(() => {
  document.body.innerHTML = ''
})

type W = Awaited<ReturnType<typeof mountAt>>['wrapper']
async function fill(w: W, v: { email?: string; password?: string; confirm?: string; nickname?: string }) {
  await w.find('input[name="email"]').setValue(v.email ?? 'new@example.test')
  await w.find('input[name="new-password"]').setValue(v.password ?? SECRET)
  await w.find('input[name="new-password-confirm"]').setValue(v.confirm ?? v.password ?? SECRET)
  await w.find('input[name="nickname"]').setValue(v.nickname ?? '')
}
function fieldError(w: W, name: string): string | null {
  const id = (w.find(`input[name="${name}"]`).attributes('aria-describedby') ?? '').split(' ').find((x) => x.endsWith('-error'))
  return id ? (document.getElementById(id)?.textContent ?? null) : null
}

describe('회원가입 화면', () => {
  it('비밀번호 확인 불일치는 요청하지 않고 확인란에 오류', async () => {
    const { wrapper } = await mountAt(SignupView, '/signup')
    await fill(wrapper, { password: SECRET, confirm: OTHER_SECRET })
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(signup).not.toHaveBeenCalled()
    expect(fieldError(wrapper, 'new-password-confirm')).toBe('비밀번호가 일치하지 않습니다.')
    expect(document.activeElement).toBe(wrapper.find('input[name="new-password-confirm"]').element)
  })

  it('형식·길이 검사는 서버 판정을 따르고 errors[]를 해당 입력란에 붙인다', async () => {
    vi.mocked(signup).mockRejectedValue(
      httpError(400, 'INVALID_REQUEST', '입력값이 허용 범위를 벗어났습니다.', {
        fieldErrors: [{ field: 'nickname', reason: 'r', message: '닉네임은 2~12자로 입력해 주세요.' }],
      }),
    )
    const { wrapper } = await mountAt(SignupView, '/signup')
    await fill(wrapper, { nickname: 'a' })
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(signup).toHaveBeenCalledWith({ email: 'new@example.test', password: SECRET, nickname: 'a' })
    expect(fieldError(wrapper, 'nickname')).toBe('닉네임은 2~12자로 입력해 주세요.')
    expect(document.activeElement).toBe(wrapper.find('input[name="nickname"]').element)
  })

  it('409 이미 가입된 이메일은 이메일 입력란 오류', async () => {
    vi.mocked(signup).mockRejectedValue(httpError(409, 'EMAIL_ALREADY_EXISTS', '이미 등록된 이메일입니다. 다른 이메일을 입력해 주세요.'))
    const { wrapper } = await mountAt(SignupView, '/signup')
    await fill(wrapper, {})
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(fieldError(wrapper, 'email')).toBe('이미 등록된 이메일입니다. 다른 이메일을 입력해 주세요.')
    expect(login).not.toHaveBeenCalled()
  })

  it('가입 성공 → 로그인하지 않고 메인 홈페이지로 가며 완료 안내만 넘긴다', async () => {
    vi.mocked(signup).mockResolvedValue(created)
    const { wrapper, router } = await mountAt(SignupView, '/signup')
    await fill(wrapper, {})
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(signup).toHaveBeenCalledTimes(1)
    expect(login).not.toHaveBeenCalled()
    expect(fetchMe).not.toHaveBeenCalled()
    expect(useAuthStore().token).toBeNull()
    expect(window.sessionStorage.getItem(SESSION_STORAGE_KEY)).toBeNull()
    expect(JSON.stringify([{ ...window.sessionStorage }, { ...window.localStorage }]).includes(SECRET)).toBe(false)
    expect(router.currentRoute.value.fullPath).toBe('/')
    expect(takeFlowNotice()).toEqual({ kind: 'signed-up' })
  })

  it('가입에 성공하면 이동이 끝나기 전에 비밀번호 입력을 비우고 다시 제출되지 않는다', async () => {
    vi.mocked(signup).mockResolvedValue(created)
    const { wrapper, router } = await mountAt(SignupView, '/signup')
    const gate = deferred<void>()
    router.beforeEach(() => gate.promise)
    await fill(wrapper, {})
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    for (const name of ['new-password', 'new-password-confirm']) expect((wrapper.find(`input[name="${name}"]`).element as HTMLInputElement).value).toBe('')
    await wrapper.find('form').trigger('submit')
    expect(signup).toHaveBeenCalledTimes(1)
    gate.resolve()
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/')
  })

  it('가입 요청 중 중복 제출 방지', async () => {
    const d = deferred<SignupResponse>()
    vi.mocked(signup).mockReturnValue(d.promise)
    const { wrapper } = await mountAt(SignupView, '/signup')
    await fill(wrapper, {})
    await wrapper.find('form').trigger('submit')
    await wrapper.find('form').trigger('submit')
    expect(signup).toHaveBeenCalledTimes(1)
    d.reject(httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'))
    await flushPromises()
    expect(wrapper.find('.auth__form-error').text()).toBe('서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
  })
})

describe('회원가입 비밀번호 입력 조건 안내', () => {
  const RULE = '8~20자의 영문, 숫자, 특수문자만 사용할 수 있습니다.'
  const SHORT_SECRET = 'short' // 테스트 전용 가짜 값
  it('비밀번호 입력란에만 안내를 연결하고, 서버 오류가 나면 안내 대신 오류만 보여 준다', async () => {
    const { wrapper } = await mountAt(SignupView, '/signup')
    const helpId = (wrapper.find('input[name="new-password"]').attributes('aria-describedby') ?? '').split(' ').find((x) => x.endsWith('-help'))
    expect(helpId && document.getElementById(helpId)?.textContent).toBe(RULE)
    expect(wrapper.find('input[name="new-password-confirm"]').attributes('aria-describedby')).toBeUndefined()
    vi.mocked(signup).mockRejectedValue(
      httpError(400, 'INVALID_REQUEST', '입력값이 허용 범위를 벗어났습니다.', {
        fieldErrors: [{ field: 'password', reason: 'r', message: '비밀번호는 8자 이상으로 입력해 주세요.' }],
      }),
    )
    await fill(wrapper, { password: SHORT_SECRET })
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(fieldError(wrapper, 'new-password')).toBe('비밀번호는 8자 이상으로 입력해 주세요.')
    expect(wrapper.text()).not.toContain(RULE)
  })

  it('로그인 화면에는 새 비밀번호 조건을 보여 주지 않는다', async () => {
    const { default: LoginView } = await import('../LoginView.vue')
    const { wrapper } = await mountAt(LoginView, '/login')
    expect(wrapper.text()).not.toContain(RULE)
    expect(wrapper.find('input[name="password"]').attributes('autocomplete')).toBe('current-password')
    expect(wrapper.find('input[name="email"]').attributes('type')).toBe('email')
  })
})
