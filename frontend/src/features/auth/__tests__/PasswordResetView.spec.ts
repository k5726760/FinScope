import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useAuthStore } from '@/stores/auth'
import PasswordResetView from '../PasswordResetView.vue'
import { httpError, me, mountAt } from './support'

vi.mock('@/api/endpoints/auth', () => ({
  requestPasswordReset: vi.fn<() => Promise<string | null>>(),
  confirmPasswordReset: vi.fn<() => Promise<void>>(),
}))
vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => Promise<unknown>>() }))
import { confirmPasswordReset, requestPasswordReset } from '@/api/endpoints/auth'
import { fetchMe } from '@/api/endpoints/account'

const SENT = '입력한 이메일로 안내를 보냈습니다. 메일이 오지 않으면 잠시 후 다시 요청해 주세요.'

beforeEach(() => {
  window.sessionStorage.clear()
  vi.mocked(requestPasswordReset).mockReset()
  vi.mocked(confirmPasswordReset).mockReset()
  vi.mocked(fetchMe).mockReset().mockResolvedValue({ me: me(), etag: '"1"' })
})
afterEach(() => {
  document.body.innerHTML = ''
  window.history.replaceState(null, '', '/')
})

async function open(hash = '') {
  window.history.replaceState(null, '', `/password-reset${hash}`)
  return mountAt(PasswordResetView, `/password-reset${hash}`)
}

describe('비밀번호 재설정 요청', () => {
  it('서버의 202 문구를 그대로 보여 준다(계정 존재 여부를 화면에서 구분하지 않음)', async () => {
    vi.mocked(requestPasswordReset).mockResolvedValue(SENT)
    const { wrapper } = await open()
    await wrapper.find('input[name="email"]').setValue('nobody@example.test')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(requestPasswordReset).toHaveBeenCalledWith('nobody@example.test')
    expect(wrapper.find('[role="status"]').text()).toBe(SENT)
  })

  it('이메일 형식 400은 이메일 입력란 오류', async () => {
    vi.mocked(requestPasswordReset).mockRejectedValue(
      httpError(400, 'INVALID_REQUEST', '입력 형식이 올바르지 않습니다.', { fieldErrors: [{ field: 'email', reason: 'r', message: '이메일을 name@example.com 같은 형식으로 입력해 주세요.' }] }),
    )
    const { wrapper } = await open()
    await wrapper.find('input[name="email"]').setValue('bad')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.text-field__error').text()).toBe('이메일을 name@example.com 같은 형식으로 입력해 주세요.')
  })
})

describe('비밀번호 재설정 링크', () => {
  it('토큰을 주소에서 지우고 새 비밀번호 양식을 보여 준다. 204면 완료와 로그인 버튼', async () => {
    vi.mocked(confirmPasswordReset).mockResolvedValue()
    const { wrapper, router } = await open('#token=rst-1')
    expect(window.location.href).not.toContain('rst-1')
    expect(router.currentRoute.value.fullPath).not.toContain('rst-1')
    expect(confirmPasswordReset).not.toHaveBeenCalled()
    await wrapper.find('input[name="new-password"]').setValue('NewPassw0rd')
    await wrapper.find('input[name="new-password-confirm"]').setValue('NewPassw0rd')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(confirmPasswordReset).toHaveBeenCalledWith('rst-1', 'NewPassw0rd')
    expect(wrapper.text()).toContain('비밀번호가 재설정되었습니다.')
    expect(wrapper.find('.auth__primary-link').attributes('href')).toBe('/login')
    expect(wrapper.find('input').exists()).toBe(false)
  })

  it('이 탭이 로그인 상태였으면 재설정 성공 뒤 세션을 끝낸다(서버가 기존 토큰을 모두 무효화)', async () => {
    window.sessionStorage.setItem('finscope.session.v1', 'h.p.s')
    vi.mocked(confirmPasswordReset).mockResolvedValue()
    const { wrapper } = await open('#token=rst-2')
    expect(useAuthStore().isAuthenticated).toBe(true)
    await wrapper.find('input[name="new-password"]').setValue('NewPassw0rd')
    await wrapper.find('input[name="new-password-confirm"]').setValue('NewPassw0rd')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(useAuthStore().isAuthenticated).toBe(false)
    expect(window.sessionStorage.getItem('finscope.session.v1')).toBeNull()
  })

  it('새 비밀번호 확인 불일치는 요청하지 않는다', async () => {
    const { wrapper } = await open('#token=rst-3')
    await wrapper.find('input[name="new-password"]').setValue('NewPassw0rd')
    await wrapper.find('input[name="new-password-confirm"]').setValue('Different1')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(confirmPasswordReset).not.toHaveBeenCalled()
    expect(wrapper.find('.text-field__error').text()).toBe('비밀번호가 일치하지 않습니다.')
  })

  it('새 비밀번호 규칙 위반(400 newPassword)은 입력란 오류이고 토큰은 유지', async () => {
    vi.mocked(confirmPasswordReset).mockRejectedValueOnce(
      httpError(400, 'INVALID_REQUEST', '입력값이 허용 범위를 벗어났습니다.', { fieldErrors: [{ field: 'newPassword', reason: 'r', message: '새 비밀번호는 8자 이상으로 입력해 주세요.' }] }),
    )
    const { wrapper } = await open('#token=rst-4')
    await wrapper.find('input[name="new-password"]').setValue('short')
    await wrapper.find('input[name="new-password-confirm"]').setValue('short')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.text-field__error').text()).toBe('새 비밀번호는 8자 이상으로 입력해 주세요.')
    vi.mocked(confirmPasswordReset).mockResolvedValue()
    await wrapper.find('input[name="new-password"]').setValue('LongEnough1')
    await wrapper.find('input[name="new-password-confirm"]').setValue('LongEnough1')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(confirmPasswordReset).toHaveBeenLastCalledWith('rst-4', 'LongEnough1')
  })

  it('쓸 수 없는 토큰(400 INVALID_TOKEN)은 링크 오류 문구와 재설정 메일 요청 양식', async () => {
    vi.mocked(confirmPasswordReset).mockRejectedValue(httpError(400, 'INVALID_TOKEN', '유효하지 않거나 만료된 인증 토큰입니다.'))
    const { wrapper } = await open('#token=expired')
    await wrapper.find('input[name="new-password"]').setValue('NewPassw0rd')
    await wrapper.find('input[name="new-password-confirm"]').setValue('NewPassw0rd')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    const alert = wrapper.find('[role="alert"]')
    expect(alert.find('.status-message__title').text()).toBe('유효하지 않거나 만료된 링크입니다.')
    expect(alert.find('.status-message__detail').text()).toBe('비밀번호 재설정 메일을 다시 요청해 주세요.')
    expect(wrapper.find('input[name="email"]').exists()).toBe(true)
    expect(wrapper.find('input[name="new-password"]').exists()).toBe(false)
    // 보조 문구가 같은 내용을 안내하므로 요청 화면 소개 문구는 함께 두지 않는다. 아이콘은 추가하지 않는다.
    expect(wrapper.find('.auth__lead').exists()).toBe(false)
    expect(wrapper.find('.auth__mail').exists()).toBe(false)
  })

  it('INVALID_TOKEN이 아닌 400(토큰 형식 오류)은 서버 문구를 그대로 보여 준다', async () => {
    vi.mocked(confirmPasswordReset).mockRejectedValue(
      httpError(400, 'INVALID_REQUEST', '입력값이 허용 범위를 벗어났습니다.', {
        fieldErrors: [{ field: 'token', reason: 'r', message: '재설정 토큰은 256자 이하로 입력해 주세요.' }],
      }),
    )
    const { wrapper } = await open('#token=too-long')
    await wrapper.find('input[name="new-password"]').setValue('NewPassw0rd')
    await wrapper.find('input[name="new-password-confirm"]').setValue('NewPassw0rd')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.status-message__title').text()).toBe('재설정 토큰은 256자 이하로 입력해 주세요.')
  })

  it('빈 토큰 링크는 요청 없이 안내와 요청 양식', async () => {
    const { wrapper } = await open('#token=')
    expect(confirmPasswordReset).not.toHaveBeenCalled()
    expect(wrapper.find('.status-message__title').text()).toBe('유효하지 않거나 만료된 링크입니다.')
    expect(wrapper.find('.status-message__detail').text()).toBe('비밀번호 재설정 메일을 다시 요청해 주세요.')
    expect(wrapper.find('input[name="email"]').exists()).toBe(true)
  })
})

describe('비밀번호 재설정 링크(같은 탭에서 다른 링크)', () => {
  it('주소의 #만 바뀌어도 새 토큰을 읽고 지운다', async () => {
    vi.mocked(confirmPasswordReset).mockResolvedValue()
    const { wrapper, router } = await open()
    window.history.replaceState(null, '', '/password-reset#token=later')
    await router.push('/password-reset#token=later')
    await flushPromises()
    expect(window.location.href).not.toContain('later')
    expect(router.currentRoute.value.fullPath).not.toContain('later')
    await wrapper.find('input[name="new-password"]').setValue('NewPassw0rd')
    await wrapper.find('input[name="new-password-confirm"]').setValue('NewPassw0rd')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(confirmPasswordReset).toHaveBeenCalledWith('later', 'NewPassw0rd')
  })
})

describe('새 비밀번호 입력 조건 안내', () => {
  const RULE = '8~20자의 영문, 숫자, 특수문자만 사용할 수 있습니다.'
  it('새 비밀번호 입력란에만 안내하고 입력란에 연결, 오류가 나면 안내 대신 오류만', async () => {
    vi.mocked(confirmPasswordReset).mockRejectedValue(
      httpError(400, 'INVALID_REQUEST', '입력값이 허용 범위를 벗어났습니다.', {
        fieldErrors: [{ field: 'newPassword', reason: 'r', message: '새 비밀번호는 8자 이상으로 입력해 주세요.' }],
      }),
    )
    const { wrapper } = await open('#token=rule')
    const input = wrapper.find('input[name="new-password"]')
    const helpId = (input.attributes('aria-describedby') ?? '').split(' ').find((x) => x.endsWith('-help'))
    expect(helpId && document.getElementById(helpId)?.textContent).toBe(RULE)
    expect(wrapper.find('input[name="new-password-confirm"]').attributes('aria-describedby')).toBeUndefined()
    await input.setValue('short')
    await wrapper.find('input[name="new-password-confirm"]').setValue('short')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).not.toContain(RULE)
    const ids = (wrapper.find('input[name="new-password"]').attributes('aria-describedby') ?? '').split(' ')
    expect(ids).toHaveLength(1)
    expect(ids[0]!.endsWith('-error')).toBe(true)
    expect(wrapper.find('input[name="new-password"]').attributes('aria-invalid')).toBe('true')
  })
})
