// 권한 회수: 확인 뒤 한 번만 보내고, 본인·마지막 관리자·결과 불명·먼저 바뀐 경우를 구분한다. 권한 부여는 grant.spec.ts.
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { fetchAdmins, revokeAdmin } from '@/api/endpoints/admin'
import { ApiError } from '@/api/errors'
import { deferred, httpError } from '@/features/auth/__tests__/support'
import { button, dialog, press, text } from '@/features/mypage/__tests__/harness'
import MembersView from '../MembersView.vue'
import { mountAdmin } from './support'

vi.mock('@/api/endpoints/admin')
vi.mock('@/api/endpoints/serviceStatus', () => ({ fetchServiceStatus: vi.fn<() => Promise<never>>(() => Promise.reject(new Error('test'))) }))
const list = vi.mocked(fetchAdmins)
const revoke = vi.mocked(revokeAdmin)
const ME = { userId: 9003, email: 'admin@example.test', nickname: '관리자', grantedAt: null }
const OTHER = { userId: 9021, email: 'other@example.test', nickname: null, grantedAt: '2026-12-02T10:00:00+09:00' }
const open = () => mountAdmin('/admin/members', { members: MembersView })
const inDialog = () => dialog()!

beforeEach(() => {
  vi.resetAllMocks()
  list.mockResolvedValue([ME, OTHER])
  revoke.mockResolvedValue(true)
})

describe('관리자 권한 회수', () => {
  it('회원을 확인하기 전에는 권한 부여 버튼이 없다', async () => {
    await open()
    expect(document.querySelectorAll('#main input')).toHaveLength(1)
    expect([...document.querySelectorAll('#main button')].map((b) => b.textContent?.trim())).toEqual(['권한 회수', '권한 회수', '회원 확인'])
  })

  it('대상 이메일과 회원 번호를 보여 주고, 취소하면 보내지 않는다', async () => {
    await open()
    await press('other@example.test 권한 회수')
    expect(inDialog().textContent).toContain('other@example.test')
    expect(inDialog().textContent).toContain('9021')
    expect(inDialog().textContent).toContain('이 회원은 모든 기기에서 로그아웃되며 관리자 화면을 이용할 수 없습니다.')
    await press('취소', inDialog())
    expect(dialog()).toBeNull()
    expect(revoke).not.toHaveBeenCalled()
  })

  it('연달아 눌러도 한 번만 보내고 목록을 다시 읽는다', async () => {
    const wait = deferred<boolean>()
    revoke.mockReturnValue(wait.promise)
    await open()
    await press('other@example.test 권한 회수')
    const confirm = button('권한 회수', inDialog())
    confirm.click()
    confirm.click()
    await flushPromises()
    expect(revoke).toHaveBeenCalledTimes(1)
    expect(revoke).toHaveBeenCalledWith(9021)
    list.mockResolvedValue([ME])
    wait.resolve(true)
    await flushPromises()
    expect(dialog()).toBeNull()
    expect(text()).toContain('관리자 권한을 회수했습니다.')
    expect(list).toHaveBeenCalledTimes(2)
  })

  it('내 권한을 회수하면 영향을 따로 알리고, 성공하면 세션을 끝내고 로그인 화면으로 간다', async () => {
    const { auth, router } = await open()
    await press('admin@example.test 권한 회수')
    expect(inDialog().textContent).toContain('내 관리자 권한을 회수하면 즉시 로그아웃되며 관리자 화면을 이용할 수 없습니다.')
    await press('권한 회수', inDialog())
    expect(auth.isAuthenticated).toBe(false)
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('관리자가 한 명이면 회수할 수 없다', async () => {
    list.mockResolvedValue([ME])
    await open()
    expect(button('admin@example.test 권한 회수').disabled).toBe(true)
    expect(text()).toContain('마지막 관리자의 권한은 회수할 수 없습니다.')
  })

  it('서버가 마지막 관리자라고 거부하면 서버 문구를 보이고 권한은 그대로다', async () => {
    revoke.mockRejectedValue(httpError(409, 'LAST_ADMIN_REQUIRED', '서버 문구: 마지막 관리자'))
    const { auth } = await open()
    await press('admin@example.test 권한 회수')
    await press('권한 회수', inDialog())
    expect(inDialog().textContent).toContain('서버 문구: 마지막 관리자')
    expect(auth.isAuthenticated).toBe(true)
  })

  it('이미 관리자가 아니면 회수했다고 하지 않는다', async () => {
    revoke.mockResolvedValue(false)
    await open()
    await press('other@example.test 권한 회수')
    await press('권한 회수', inDialog())
    expect(text()).toContain('이미 관리자가 아닌 회원입니다.')
    expect(text()).not.toContain('관리자 권한을 회수했습니다.')
  })

  it.each([
    ['결과를 알 수 없음', new ApiError({ kind: 'timeout' }), '처리 결과를 확인할 수 없습니다.'],
    ['없는 회원', httpError(404, 'RESOURCE_NOT_FOUND', '서버 문구: 없음'), '서버 문구: 없음'],
    ['권한 없음', httpError(403, 'FORBIDDEN', '서버 문구: 권한'), '서버 문구: 권한'],
  ])('%s이면 다시 보낼 수 없고, 닫으면 목록을 다시 읽는다', async (_name, error, message) => {
    revoke.mockRejectedValue(error)
    await open()
    await press('other@example.test 권한 회수')
    await press('권한 회수', inDialog())
    expect(inDialog().textContent).toContain(message)
    expect(() => button('권한 회수', inDialog())).toThrow('없는 버튼')
    await press('닫기', inDialog().querySelector('footer') ?? inDialog())
    expect(revoke).toHaveBeenCalledTimes(1)
    expect(list).toHaveBeenCalledTimes(2)
  })
})
