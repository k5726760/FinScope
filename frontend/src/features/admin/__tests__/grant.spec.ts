// 권한 부여: 확인한 회원에게만 보낸다. 번호를 바꾸면 확인 결과가 사라지고, 늦은 응답은 쓰지 않으며, 결과가 불명확하면 다시 보내지 않는다.
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { fetchAdmins, fetchAdminUser, grantAdmin } from '@/api/endpoints/admin'
import { ApiError } from '@/api/errors'
import type { AdminUser } from '@/api/types'
import { deferred, httpError } from '@/features/auth/__tests__/support'
import { button, dialog, press, text } from '@/features/mypage/__tests__/harness'
import MembersView from '../MembersView.vue'
import { field, mountAdmin, tick, type } from './support'

vi.mock('@/api/endpoints/admin')
vi.mock('@/api/endpoints/serviceStatus', () => ({ fetchServiceStatus: vi.fn<() => Promise<never>>(() => Promise.reject(new Error('test'))) }))
const list = vi.mocked(fetchAdmins)
const lookup = vi.mocked(fetchAdminUser)
const grant = vi.mocked(grantAdmin)
const ME = { userId: 9003, email: 'admin@example.test', nickname: '관리자', grantedAt: null }
const user = (over: Partial<AdminUser> = {}): AdminUser => ({ userId: 42, email: 'target@example.test', role: 'ROLE_USER', emailVerified: true, ...over })
const open = () => mountAdmin('/admin/members', { members: MembersView })
const found = () => document.querySelector('.found')

async function check(id = '42'): Promise<void> {
  await type('회원 번호', id)
  await press('회원 확인')
}

async function openConfirm(): Promise<HTMLElement> {
  await check()
  await press('권한 부여')
  return dialog()!
}

beforeEach(() => {
  vi.resetAllMocks()
  list.mockResolvedValue([ME])
  lookup.mockResolvedValue(user())
  grant.mockResolvedValue(true)
})

describe('회원 확인', () => {
  it.each([
    ['', '회원 번호를 입력해 주세요.'],
    ['abc', '회원 번호는 숫자로 입력해 주세요.'],
    ['0', '회원 번호는 숫자로 입력해 주세요.'],
    ['1.5', '회원 번호는 숫자로 입력해 주세요.'],
    ['99999999999999999999', '회원 번호는 숫자로 입력해 주세요.'],
  ])('"%s"는 조회하지 않는다', async (value, message) => {
    await open()
    await check(value)
    expect(lookup).not.toHaveBeenCalled()
    expect(text()).toContain(message)
    expect(document.activeElement).toBe(field('회원 번호'))
  })

  it('네 값을 보여 준다', async () => {
    await open()
    await check(' 42 ')
    expect(lookup).toHaveBeenCalledTimes(1)
    expect(lookup.mock.calls[0]![0]).toBe(42)
    for (const part of ['42', 'target@example.test', '일반 회원', '인증 완료']) expect(found()?.textContent).toContain(part)
    expect(button('권한 부여')).toBeTruthy()
  })

  it.each([
    ['미인증 회원', user({ emailVerified: false }), '이메일 인증을 완료한 회원에게만 관리자 권한을 부여할 수 있습니다.'],
    ['이미 관리자', user({ role: 'ROLE_ADMIN' }), '이미 관리자인 회원입니다.'],
  ])('%s에게는 부여할 수 없다', async (_n, target, message) => {
    lookup.mockResolvedValue(target)
    await open()
    await check()
    expect(found()?.textContent).toContain(message)
    expect(() => button('권한 부여')).toThrow('없는 버튼')
  })

  it('번호를 고치면 확인 결과를 바로 지운다', async () => {
    await open()
    await check()
    expect(found()).not.toBeNull()
    await type('회원 번호', '43')
    expect(found()).toBeNull()
    expect(() => button('권한 부여')).toThrow('없는 버튼')
  })

  it('번호를 고친 뒤 늦게 온 이전 응답과 이전 오류는 쓰지 않는다', async () => {
    const late = deferred<AdminUser>()
    lookup.mockReturnValueOnce(late.promise)
    await open()
    await check()
    const signal = lookup.mock.calls[0]![1]!
    await type('회원 번호', '43')
    expect(signal.aborted).toBe(true)
    late.resolve(user())
    await flushPromises()
    expect(found()).toBeNull()

    const failed = deferred<AdminUser>()
    lookup.mockReturnValueOnce(failed.promise)
    await press('회원 확인')
    await type('회원 번호', '44')
    failed.reject(httpError(404, 'RESOURCE_NOT_FOUND', '서버 문구: 이전 번호'))
    await flushPromises()
    expect(text()).not.toContain('서버 문구: 이전 번호')

    lookup.mockResolvedValue(user({ userId: 44, email: 'new@example.test' }))
    await press('회원 확인')
    expect(found()?.textContent).toContain('new@example.test')
  })

  it('없는 회원은 서버 문구를 보이고, 한도를 넘으면 기다리게 한다', async () => {
    lookup.mockRejectedValueOnce(httpError(404, 'RESOURCE_NOT_FOUND', '서버 문구: 없는 회원'))
    await open()
    await check()
    expect(text()).toContain('서버 문구: 없는 회원')
    expect(found()).toBeNull()
    lookup.mockRejectedValueOnce(httpError(429, 'TOO_MANY_REQUESTS', '서버 문구: 한도', { retryAfterSeconds: 60 }))
    await press('회원 확인')
    expect(text()).toContain('서버 문구: 한도')
    expect(button('회원 확인').disabled).toBe(true)
    await type('회원 번호', '43')
    expect(button('회원 확인').disabled).toBe(true)
  })
})

describe('권한 부여', () => {
  it('대상과 영향을 확인하고 체크해야 하며, 확인한 회원에게 한 번만 보낸다', async () => {
    const wait = deferred<boolean>()
    grant.mockReturnValue(wait.promise)
    await open()
    const d = await openConfirm()
    for (const part of ['target@example.test', '42', '관리자 권한을 관리할 수 있습니다.', '모든 기기에서 로그아웃되며']) expect(d.textContent).toContain(part)
    const confirm = button('권한 부여', d)
    expect(confirm.disabled).toBe(true)
    await tick(d)
    confirm.click()
    confirm.click()
    await flushPromises()
    expect(grant.mock.calls).toEqual([[42]])
    list.mockResolvedValue([ME, { userId: 42, email: 'target@example.test', nickname: null, grantedAt: '2026-12-26T10:00:00+09:00' }])
    wait.resolve(true)
    await flushPromises()
    expect(dialog()).toBeNull()
    expect(text()).toContain('관리자 권한을 부여했습니다.')
    expect(text()).toContain('관리자 2명')
    expect(field('회원 번호').value).toBe('')
    expect(found()).toBeNull()
  })

  it('취소하면 보내지 않고 확인 결과를 유지한다', async () => {
    await open()
    await press('취소', await openConfirm())
    expect(dialog()).toBeNull()
    expect(grant).not.toHaveBeenCalled()
    expect(found()).not.toBeNull()
  })

  it('그 사이 관리자가 됐으면 부여했다고 하지 않는다', async () => {
    grant.mockResolvedValue(false)
    await open()
    const d = await openConfirm()
    await tick(d)
    await press('권한 부여', d)
    expect(text()).toContain('이미 관리자인 회원입니다.')
    expect(text()).not.toContain('관리자 권한을 부여했습니다.')
  })

  it.each([
    ['탈퇴한 회원', httpError(404, 'RESOURCE_NOT_FOUND', '서버 문구: 없음'), '서버 문구: 없음'],
    ['미인증', httpError(400, 'TARGET_EMAIL_NOT_VERIFIED', '서버 문구: 미인증'), '서버 문구: 미인증'],
    ['내 권한이 회수됨', httpError(403, 'FORBIDDEN', '서버 문구: 권한'), '서버 문구: 권한'],
    ['결과를 알 수 없음', new ApiError({ kind: 'timeout' }), '처리 결과를 확인할 수 없습니다.'],
  ])('%s이면 다시 보낼 수 없고, 닫으면 목록을 읽고 다시 확인하게 한다', async (_n, error, message) => {
    grant.mockRejectedValue(error)
    await open()
    const d = await openConfirm()
    await tick(d)
    await press('권한 부여', d)
    expect(dialog()!.textContent).toContain(message)
    expect(() => button('권한 부여', dialog()!)).toThrow('없는 버튼')
    await press('닫기', dialog()!.querySelector('footer') ?? dialog()!)
    expect(grant).toHaveBeenCalledTimes(1)
    expect(list).toHaveBeenCalledTimes(2)
    expect(found()).toBeNull()
  })

  it('로그아웃하면 확인한 회원 정보를 지운다', async () => {
    const { auth } = await open()
    await openConfirm()
    auth.endSession()
    await flushPromises()
    expect(text()).not.toContain('target@example.test')
  })
})
