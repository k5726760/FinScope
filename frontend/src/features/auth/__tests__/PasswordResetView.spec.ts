import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@/api/errors'
import { useAuthStore } from '@/stores/auth'
import PasswordResetView from '../PasswordResetView.vue'
import { deferred, httpError, me, mountAt } from './support'

vi.mock('@/api/endpoints/auth', () => ({
  requestPasswordReset: vi.fn<() => Promise<string | null>>(),
  confirmPasswordReset: vi.fn<() => Promise<void>>(),
  verifyPasswordResetToken: vi.fn<() => Promise<void>>(),
}))
vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => Promise<unknown>>() }))
import { confirmPasswordReset, requestPasswordReset, verifyPasswordResetToken } from '@/api/endpoints/auth'
import { fetchMe } from '@/api/endpoints/account'

const SENT = '입력한 이메일로 안내를 보냈습니다. 메일이 오지 않으면 잠시 후 다시 요청해 주세요.'

beforeEach(() => {
  window.sessionStorage.clear()
  vi.mocked(requestPasswordReset).mockReset()
  vi.mocked(confirmPasswordReset).mockReset()
  vi.mocked(verifyPasswordResetToken).mockReset().mockResolvedValue()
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

/** 쓸 수 없는 링크 화면: 입력란 없음, 실패 아이콘, 다시 요청하기 버튼과 로그인 링크만 있다. */
function expectInvalidScreen(wrapper: Awaited<ReturnType<typeof open>>['wrapper']) {
  expect(wrapper.find('h1').text()).toBe('비밀번호 재설정')
  expect(wrapper.findAll('input')).toHaveLength(0)
  expect(wrapper.find('form').exists()).toBe(false)
  expect(wrapper.find('.auth__mail--fail').attributes('aria-hidden')).toBe('true')
  expect(wrapper.findAll('button').map((b) => b.text())).toEqual(['재설정 링크 다시 요청하기'])
  expect(wrapper.findAll('a').map((a) => [a.text(), a.attributes('href')])).toEqual([['로그인으로 돌아가기', '/login']])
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

  it('쓸 수 없는 토큰(400 INVALID_TOKEN)은 확인 뒤 제출할 때 만료돼도 만료 화면', async () => {
    vi.mocked(confirmPasswordReset).mockRejectedValue(httpError(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.'))
    const { wrapper } = await open('#token=expired')
    await wrapper.find('input[name="new-password"]').setValue('NewPassw0rd')
    await wrapper.find('input[name="new-password-confirm"]').setValue('NewPassw0rd')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    const alert = wrapper.find('[role="alert"]')
    expect(alert.find('.status-message__title').text()).toBe('유효하지 않거나 만료된 링크입니다.')
    expect(alert.find('.status-message__detail').text()).toBe('비밀번호를 재설정하려면 새로운 링크를 요청해 주세요.')
    expectInvalidScreen(wrapper)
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

  it('빈 토큰 링크는 요청 없이 만료 화면', async () => {
    const { wrapper } = await open('#token=')
    expect(confirmPasswordReset).not.toHaveBeenCalled()
    expect(verifyPasswordResetToken).not.toHaveBeenCalled()
    expect(wrapper.find('.status-message__title').text()).toBe('유효하지 않거나 만료된 링크입니다.')
    expect(wrapper.find('.status-message__detail').text()).toBe('비밀번호를 재설정하려면 새로운 링크를 요청해 주세요.')
    expectInvalidScreen(wrapper)
  })
})

describe('비밀번호 재설정 링크 확인(P7-11B)', () => {
  const invalidToken = () => httpError(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.')
  const tooMany = () => httpError(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 60 })

  it('서버가 답하기 전에는 확인 중만 보이고, 204 뒤에만 비밀번호 입력란이 나온다', async () => {
    const p = deferred<void>()
    vi.mocked(verifyPasswordResetToken).mockReturnValue(p.promise)
    const { wrapper } = await open('#token=chk-1')
    expect(verifyPasswordResetToken).toHaveBeenCalledExactlyOnceWith('chk-1')
    expect(wrapper.find('[role="status"]').text()).toBe('링크를 확인하고 있습니다.')
    expect(wrapper.find('.auth__state').attributes('aria-busy')).toBe('true')
    expect(wrapper.findAll('input, button')).toHaveLength(0)
    p.resolve(undefined)
    await flushPromises()
    expect(wrapper.findAll('input')).toHaveLength(2)
    expect(confirmPasswordReset).not.toHaveBeenCalled()
  })

  it('쓸 수 없는 링크면 입력란 없이 만료 화면, 최종 재설정은 요청하지 않는다', async () => {
    vi.mocked(verifyPasswordResetToken).mockRejectedValue(invalidToken())
    const { wrapper } = await open('#token=chk-2')
    expect(wrapper.find('[role="alert"] .status-message__title').text()).toBe('유효하지 않거나 만료된 링크입니다.')
    expect(wrapper.find('[role="alert"] .status-message__detail').text()).toBe('비밀번호를 재설정하려면 새로운 링크를 요청해 주세요.')
    expectInvalidScreen(wrapper)
    expect(confirmPasswordReset).not.toHaveBeenCalled()
  })

  it('다시 요청하기는 비밀번호 찾기 화면으로 이동만 하고, 메일을 보내거나 이메일을 채우지 않는다', async () => {
    vi.mocked(verifyPasswordResetToken).mockRejectedValue(invalidToken())
    const { wrapper } = await open('#token=chk-3')
    await wrapper.find('button').trigger('click')
    await flushPromises()
    const input = wrapper.find<HTMLInputElement>('input[name="email"]')
    expect(input.element.value).toBe('')
    expect(document.activeElement).toBe(input.element)
    expect(wrapper.find('.auth__lead').text()).toBe('가입한 이메일로 비밀번호 재설정 링크를 보내 드립니다.')
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    expect(requestPasswordReset).not.toHaveBeenCalled()
  })

  it.each([
    ['네트워크 오류', () => new ApiError({ kind: 'network' }), '네트워크 연결을 확인한 뒤 다시 시도해 주세요.'],
    ['서버 오류', () => httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'), '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'],
  ])('%s는 만료로 보여 주지 않고, 다시 시도하면 같은 링크를 확인한다', async (_, error, message) => {
    vi.mocked(verifyPasswordResetToken).mockRejectedValueOnce(error())
    const { wrapper } = await open('#token=chk-4')
    expect(wrapper.find('.auth__headline').text()).toBe('링크를 확인하지 못했습니다.')
    expect(wrapper.find('[role="alert"]').text()).toBe(message)
    expect(wrapper.text()).not.toContain('만료')
    expect(wrapper.find('.auth__mail--fail').exists()).toBe(false)
    expect(wrapper.findAll('input')).toHaveLength(0)
    const retry = wrapper.find('button')
    expect(retry.text()).toBe('다시 시도')
    await retry.trigger('click')
    await flushPromises()
    expect(vi.mocked(verifyPasswordResetToken).mock.calls).toEqual([['chk-4'], ['chk-4']])
    expect(document.activeElement).toBe(wrapper.find('input[name="new-password"]').element)
  })

  it('429는 만료가 아니라 대기 안내이고, 대기 중에는 다시 확인할 수 없다', async () => {
    vi.mocked(verifyPasswordResetToken).mockRejectedValueOnce(tooMany())
    const { wrapper } = await open('#token=chk-5')
    expect(wrapper.text()).toContain('시도 횟수가 너무 많습니다.')
    expect(wrapper.text()).not.toContain('만료')
    expect(wrapper.find('button').attributes('disabled')).toBeDefined()
    await wrapper.find('button').trigger('click')
    expect(verifyPasswordResetToken).toHaveBeenCalledOnce()
    expect(wrapper.findAll('input')).toHaveLength(0)
  })

  it('확인 중 다른 링크를 열면 이전 결과를 버리고 새 링크를 확인한다', async () => {
    const first = deferred<void>()
    vi.mocked(verifyPasswordResetToken).mockReturnValueOnce(first.promise).mockRejectedValueOnce(invalidToken())
    const { wrapper, router } = await open('#token=chk-old')
    window.history.replaceState(null, '', '/password-reset#token=chk-new')
    await router.push('/password-reset#token=chk-new')
    await flushPromises()
    expect(verifyPasswordResetToken).toHaveBeenCalledOnce()
    first.resolve(undefined)
    await flushPromises()
    expect(verifyPasswordResetToken).toHaveBeenLastCalledWith('chk-new')
    expectInvalidScreen(wrapper)
  })

  it('제출 중 다른 링크를 열면 이전 링크의 실패로 새 링크를 버리지 않는다', async () => {
    const submit = deferred<void>()
    vi.mocked(confirmPasswordReset).mockReturnValueOnce(submit.promise).mockResolvedValueOnce()
    const { wrapper, router } = await open('#token=sub-old')
    const fill = async () => {
      await wrapper.find('input[name="new-password"]').setValue('NewPassw0rd')
      await wrapper.find('input[name="new-password-confirm"]').setValue('NewPassw0rd')
      await wrapper.find('form').trigger('submit')
      await flushPromises()
    }
    await fill()
    window.history.replaceState(null, '', '/password-reset#token=sub-new')
    await router.push('/password-reset#token=sub-new')
    await flushPromises()
    submit.reject(invalidToken())
    await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    await fill()
    expect(confirmPasswordReset).toHaveBeenLastCalledWith('sub-new', 'NewPassw0rd')
    expect(wrapper.text()).toContain('비밀번호가 재설정되었습니다.')
  })

  it('토큰을 화면·저장소·주소·콘솔에 남기지 않는다', async () => {
    const logs = (['log', 'info', 'warn', 'error', 'debug'] as const).map((k) => vi.spyOn(console, k).mockImplementation(() => {}))
    for (const error of [invalidToken(), new ApiError({ kind: 'network' }), tooMany()]) {
      vi.mocked(verifyPasswordResetToken).mockRejectedValueOnce(error)
      const { wrapper, router } = await open('#token=secret-canary')
      expect(document.documentElement.outerHTML + window.location.href + router.currentRoute.value.fullPath).not.toContain('secret-canary')
      expect(JSON.stringify([{ ...window.sessionStorage }, { ...window.localStorage }, window.history.state])).not.toContain('secret-canary')
      wrapper.unmount()
    }
    expect(JSON.stringify(logs.map((l) => l.mock.calls))).not.toContain('secret-canary')
    logs.forEach((l) => l.mockRestore())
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
