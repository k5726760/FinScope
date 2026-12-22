import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { VerificationRequestResult } from '@/api/endpoints/auth'
import VerifyRequiredView from '../VerifyRequiredView.vue'
import { deferred, httpError, me, mountAt } from './support'

vi.mock('@/api/endpoints/auth', () => ({ requestEmailVerification: vi.fn<() => Promise<VerificationRequestResult>>() }))
vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => Promise<unknown>>() }))
import { requestEmailVerification } from '@/api/endpoints/auth'
import { fetchMe } from '@/api/endpoints/account'

const ACCEPTED = '인증 메일 발송을 요청했습니다. 메일이 오지 않으면 스팸 메일함을 확인하거나 1분 후 다시 요청해 주세요. 인증 메일은 1시간 이내 최대 3회 발급할 수 있습니다.'

async function open() {
  window.sessionStorage.setItem('finscope.session.v1', 'h.p.s')
  const r = await mountAt(VerifyRequiredView, '/verify-required')
  const { useAuthStore } = await import('@/stores/auth')
  await useAuthStore().loadMe()
  await flushPromises()
  return r
}

beforeEach(() => {
  window.sessionStorage.clear()
  vi.mocked(requestEmailVerification).mockReset()
  vi.mocked(fetchMe).mockReset().mockResolvedValue({ me: me({ email: 'new@example.test', emailVerified: false }), etag: '"0"' })
})
afterEach(() => {
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('이메일 미인증 안내', () => {
  it('시안 문구와 내 이메일을 보여 준다', async () => {
    const { wrapper } = await open()
    expect(wrapper.find('.auth__headline').text()).toBe('인증 메일을 확인해 주세요.')
    expect(wrapper.find('.auth__email').text()).toBe('new@example.test')
    expect(wrapper.find('button').text()).toBe('인증 메일 다시 보내기')
  })

  it('202: 확정 서버 문구는 주요 안내·일반 설명·부가 정보로 나눠 한 번에 알린다(role=status)', async () => {
    vi.mocked(requestEmailVerification).mockResolvedValue({ kind: 'accepted', message: ACCEPTED })
    const { wrapper } = await open()
    await wrapper.find('button').trigger('click')
    await flushPromises()
    const status = wrapper.find('[role="status"]')
    expect(status.find('.auth__sent-title').text()).toBe('인증 메일 발송을 요청했습니다.')
    expect(status.find('.auth__sent-body').text()).toBe('메일이 오지 않으면 스팸 메일함을 확인해 주세요.')
    expect(status.findAll('.auth__sent-extra p').map((p) => p.text())).toEqual([
      '1분 후 다시 요청할 수 있습니다.',
      '인증 메일은 1시간 이내 최대 3회 발급할 수 있습니다.',
    ])
    expect(wrapper.findAll('[role="status"]')).toHaveLength(1)
  })

  it('202 문구가 확정 원문과 다르면 서버 문구를 그대로 보여 준다(화면이 시간·횟수를 만들지 않음)', async () => {
    vi.mocked(requestEmailVerification).mockResolvedValue({ kind: 'accepted', message: '인증 메일 발송을 요청했습니다.' })
    const { wrapper } = await open()
    await wrapper.find('button').trigger('click')
    await flushPromises()
    expect(wrapper.find('[role="status"]').text()).toBe('인증 메일 발송을 요청했습니다.')
    expect(wrapper.find('.auth__sent').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('1분 후')
  })

  it('204: "이미 인증된 이메일입니다."와 홈으로 이동', async () => {
    vi.mocked(requestEmailVerification).mockResolvedValue({ kind: 'alreadyVerified' })
    const { wrapper } = await open()
    expect(wrapper.find('.auth__mail').classes()).not.toContain('auth__mail--done')
    vi.mocked(fetchMe).mockResolvedValue({ me: me({ emailVerified: true }), etag: '"1"' })
    await wrapper.find('button').trigger('click')
    await flushPromises()
    expect(wrapper.find('.auth__headline').text()).toBe('이미 인증된 이메일입니다.')
    expect(wrapper.find('.auth__mail').classes()).toContain('auth__mail--done')
    expect(wrapper.find('.auth__primary-link').attributes('href')).toBe('/home')
  })

  it('429 1분 제한: 서버 문구와 실제 남은 시간, 끝날 때까지 다시 보내기 불가', async () => {
    vi.useFakeTimers()
    vi.mocked(requestEmailVerification).mockRejectedValue(httpError(429, 'TOO_MANY_REQUESTS', '1분 후 다시 요청해 주세요.', { retryAfterSeconds: 42 }))
    const { wrapper } = await open()
    await wrapper.find('button').trigger('click')
    await flushPromises()
    expect(wrapper.find('.retry-notice__title').text()).toBe('1분 후 다시 요청해 주세요.')
    expect(wrapper.find('.retry-notice__value').text()).toBe('42초 후')
    expect(wrapper.find('button').attributes('disabled')).toBeDefined()
    await wrapper.find('button').trigger('click')
    expect(requestEmailVerification).toHaveBeenCalledTimes(1)
  })

  it('429 1시간 제한 문구도 그대로', async () => {
    vi.mocked(requestEmailVerification).mockRejectedValue(httpError(429, 'TOO_MANY_REQUESTS', '1시간 이후 다시 요청해 주세요.', { retryAfterSeconds: 3000 }))
    const { wrapper } = await open()
    await wrapper.find('button').trigger('click')
    await flushPromises()
    expect(wrapper.find('.retry-notice__title').text()).toBe('1시간 이후 다시 요청해 주세요.')
    expect(wrapper.find('.retry-notice__value').text()).toBe('약 50분 후')
  })

  it('요청 중 중복 클릭 방지', async () => {
    const d = deferred<VerificationRequestResult>()
    vi.mocked(requestEmailVerification).mockReturnValue(d.promise)
    const { wrapper } = await open()
    await wrapper.find('button').trigger('click')
    await wrapper.find('button').trigger('click')
    expect(requestEmailVerification).toHaveBeenCalledTimes(1)
    d.resolve({ kind: 'accepted', message: ACCEPTED })
    await flushPromises()
  })

  it('다른 탭에서 인증을 마치고 돌아오면 내 정보를 다시 읽고 홈으로', async () => {
    const { router } = await open()
    vi.mocked(fetchMe).mockResolvedValue({ me: me({ emailVerified: true }), etag: '"2"' })
    document.dispatchEvent(new Event('visibilitychange'))
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/home')
  })
})
