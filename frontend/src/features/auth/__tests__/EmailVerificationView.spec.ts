import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useAuthStore } from '@/stores/auth'
import EmailVerificationView from '../EmailVerificationView.vue'
import { deferred, httpError, me, mountAt } from './support'

vi.mock('@/api/endpoints/auth', () => ({ confirmEmailVerification: vi.fn<() => Promise<void>>() }))
vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => Promise<unknown>>() }))
import { confirmEmailVerification } from '@/api/endpoints/auth'
import { fetchMe } from '@/api/endpoints/account'

beforeEach(() => {
  window.sessionStorage.clear()
  vi.mocked(confirmEmailVerification).mockReset()
  vi.mocked(fetchMe).mockReset().mockResolvedValue({ me: me(), etag: '"1"' })
})
afterEach(() => {
  document.body.innerHTML = ''
  window.history.replaceState(null, '', '/')
})

async function open(hash: string) {
  window.history.replaceState(null, '', `/email-verification${hash}`)
  return mountAt(EmailVerificationView, `/email-verification${hash}`)
}

describe('이메일 인증 링크 화면', () => {
  it('토큰을 읽은 즉시 주소창과 라우터 위치에서 지우고, 204면 완료', async () => {
    vi.mocked(confirmEmailVerification).mockResolvedValue()
    const { wrapper, router } = await open('#token=abc123')
    expect(confirmEmailVerification).toHaveBeenCalledWith('abc123')
    expect(window.location.hash).toBe('')
    expect(window.location.href).not.toContain('abc123')
    expect(router.currentRoute.value.fullPath).not.toContain('abc123')
    expect(wrapper.text()).toContain('이메일 인증이 완료되었습니다.')
    expect(wrapper.find('.auth__primary-link').attributes('href')).toBe('/login')
  })

  it('링크에 토큰이 없으면 요청하지 않고 링크 오류 문구와 보조 문구로 안내', async () => {
    const { wrapper } = await open('')
    expect(confirmEmailVerification).not.toHaveBeenCalled()
    expect(wrapper.find('.status-message__title').text()).toBe('유효하지 않거나 만료된 링크입니다.')
    expect(wrapper.find('.status-message__detail').text()).toBe('새로운 인증 메일을 요청해 주세요.')
    expect(wrapper.find('.auth__mail').classes()).toContain('auth__mail--fail')
  })

  it('쓸 수 없는 토큰(400 INVALID_TOKEN)은 링크 오류 문구(서버 code로 판정), 다시 시도 버튼 없음, 실패 아이콘', async () => {
    vi.mocked(confirmEmailVerification).mockRejectedValue(httpError(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.'))
    const { wrapper } = await open('#token=used')
    const alert = wrapper.find('[role="alert"]')
    expect(alert.find('.status-message__title').text()).toBe('유효하지 않거나 만료된 링크입니다.')
    expect(alert.find('.status-message__detail').text()).toBe('새로운 인증 메일을 요청해 주세요.')
    expect(wrapper.text()).not.toContain('인증 토큰')
    expect(wrapper.find('button').exists()).toBe(false)
    expect(wrapper.find('.auth__mail').classes()).toContain('auth__mail--fail')
    expect(wrapper.find('.auth__mail').attributes('aria-hidden')).toBe('true')
    // 비로그인: 재요청에 인증이 필요하므로 로그인으로 안내한다.
    expect(wrapper.find('.auth__primary-link').attributes('href')).toBe('/login')
  })

  it('INVALID_TOKEN이 아닌 400(토큰 형식 오류)은 서버 문구를 그대로 보여 준다', async () => {
    vi.mocked(confirmEmailVerification).mockRejectedValue(
      httpError(400, 'INVALID_REQUEST', '입력값이 허용 범위를 벗어났습니다.', {
        fieldErrors: [{ field: 'token', reason: 'r', message: '인증 토큰은 256자 이하로 입력해 주세요.' }],
      }),
    )
    const { wrapper } = await open('#token=too-long')
    expect(wrapper.find('.status-message__title').text()).toBe('인증 토큰은 256자 이하로 입력해 주세요.')
  })

  it('서버 204 전에는 완료 아이콘을 보여 주지 않는다', async () => {
    const d = deferred<void>()
    vi.mocked(confirmEmailVerification).mockReturnValue(d.promise)
    const { wrapper } = await open('#token=wait')
    expect(wrapper.text()).toContain('이메일 인증을 확인하고 있습니다.')
    expect(wrapper.find('.auth__mail').classes()).not.toContain('auth__mail--done')
    d.resolve()
    await flushPromises()
    expect(wrapper.find('.auth__mail').classes()).toContain('auth__mail--done')
  })

  it('429는 대기 안내 뒤 같은 토큰으로 다시 시도할 수 있다', async () => {
    vi.useFakeTimers()
    vi.mocked(confirmEmailVerification).mockRejectedValueOnce(httpError(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 3 }))
    const { wrapper } = await open('#token=keep')
    const btn = wrapper.find('button')
    expect(btn.attributes('disabled')).toBeDefined()
    vi.advanceTimersByTime(3500)
    await flushPromises()
    vi.mocked(confirmEmailVerification).mockResolvedValue()
    await wrapper.find('button').trigger('click')
    await flushPromises()
    expect(confirmEmailVerification).toHaveBeenLastCalledWith('keep')
    expect(wrapper.text()).toContain('이메일 인증이 완료되었습니다.')
    vi.useRealTimers()
  })
})

describe('이메일 인증 링크 화면(로그인 상태)', () => {
  it('완료 뒤 내 정보를 다시 읽고 홈으로 이동 버튼', async () => {
    vi.mocked(confirmEmailVerification).mockResolvedValue()
    window.sessionStorage.setItem('finscope.session.v1', 'h.p.s')
    const { wrapper } = await open('#token=t2')
    expect(useAuthStore().isAuthenticated).toBe(true)
    expect(fetchMe).toHaveBeenCalled()
    expect(wrapper.find('.auth__primary-link').attributes('href')).toBe('/home')
    expect(wrapper.find('.auth__primary-link').text()).toBe('홈으로 이동')
  })
})

describe('이메일 인증 링크 화면(같은 탭에서 다른 링크)', () => {
  it('주소의 #만 바뀌어도 새 토큰을 읽고 지운 뒤 다시 확인한다', async () => {
    vi.mocked(confirmEmailVerification).mockResolvedValue()
    const { wrapper, router } = await open('#token=first')
    window.history.replaceState(null, '', '/email-verification#token=second')
    await router.push('/email-verification#token=second')
    await flushPromises()
    expect(confirmEmailVerification).toHaveBeenLastCalledWith('second')
    expect(window.location.href).not.toContain('second')
    expect(router.currentRoute.value.fullPath).not.toContain('second')
    expect(wrapper.text()).toContain('이메일 인증이 완료되었습니다.')
  })
})

describe('이메일 인증 링크 실패(로그인 상태)', () => {
  it('다음 행동은 인증 안내 화면 이동이며 메일을 보낸 것처럼 표현하지 않는다', async () => {
    vi.mocked(confirmEmailVerification).mockRejectedValue(httpError(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.'))
    window.sessionStorage.setItem('finscope.session.v1', 'h.p.s')
    const { wrapper } = await open('#token=old')
    const link = wrapper.find('.auth__primary-link')
    expect(link.attributes('href')).toBe('/verify-required')
    expect(link.text()).toBe('이메일 인증 안내로 이동')
    expect(wrapper.text()).not.toContain('인증 메일 다시 보내기')
  })

  it('이미 인증된 회원이면 다시 요청하라고 하지 않고 본인 이메일과 함께 알린다', async () => {
    vi.mocked(confirmEmailVerification).mockRejectedValue(httpError(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.'))
    window.sessionStorage.setItem('finscope.session.v1', 'h.p.s')
    const { wrapper } = await open('#token=old')
    await useAuthStore().loadMe() // 실제 앱에서는 화면을 열기 전에 라우터가 읽는다.
    await flushPromises()
    expect(wrapper.find('[role="status"]').text()).toBe('이미 인증된 이메일입니다.')
    expect(wrapper.find('.auth__email').text()).toBe('a@example.test')
    expect(wrapper.find('.auth__mail--done').exists()).toBe(true)
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    expect(wrapper.find('.auth__primary-link').attributes('href')).toBe('/home')
  })

  it.each([
    ['로그인하지 않았으면', false],
    ['로그인한 회원이 미인증이면', true],
  ])('%s 인증 여부를 알리지 않고 기존 만료 안내를 보여 준다', async (_, signedIn) => {
    vi.mocked(confirmEmailVerification).mockRejectedValue(httpError(400, 'INVALID_TOKEN', '링크가 만료되었거나 사용할 수 없습니다.'))
    vi.mocked(fetchMe).mockResolvedValue({ me: me({ emailVerified: false }), etag: '"1"' })
    if (signedIn) window.sessionStorage.setItem('finscope.session.v1', 'h.p.s')
    const { wrapper } = await open('#token=old')
    await useAuthStore().loadMe()
    await flushPromises()
    expect(wrapper.find('[role="alert"] .status-message__title').text()).toBe('유효하지 않거나 만료된 링크입니다.')
    expect(wrapper.text()).not.toContain('이미 인증된')
    expect(wrapper.text()).not.toContain('a@example.test')
  })
})
