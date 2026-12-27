// 상단 알림의 점: 인증된 회원만, 점검이 아닐 때만 조회한다.
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { hasUnreadAlert } from '@/api/endpoints/alerts'
import { deferred, httpError, me } from '@/features/auth/__tests__/support'
import { useAuthStore } from '../auth'
import { useServiceStatusStore } from '../serviceStatus'
import { useUnreadAlertsStore } from '../unreadAlerts'

vi.mock('@/api/endpoints/alerts')
const has = vi.mocked(hasUnreadAlert)

function login(emailVerified = true) {
  const auth = useAuthStore()
  auth.startSession('a.b.c')
  auth.applyMe(me({ emailVerified }), '"1"')
  return auth
}

beforeEach(() => {
  setActivePinia(createPinia())
  has.mockReset().mockResolvedValue(true)
})

describe('unreadAlerts', () => {
  it('인증된 회원은 한 번만 조회한다', async () => {
    login()
    const s = useUnreadAlertsStore()
    await s.ensure()
    await s.ensure()
    expect(s.unread).toBe(true)
    expect(has).toHaveBeenCalledTimes(1)
  })

  it('미인증·내 정보 확인 전·점검 중·상태 불명이면 요청하지 않는다', async () => {
    const s = useUnreadAlertsStore()
    await s.ensure()
    login(false)
    await s.ensure()
    login()
    for (const mode of ['ON', 'UNKNOWN'] as const) {
      useServiceStatusStore().status = { mode, message: null, expectedEndAt: null, checkedAt: '2026-12-26T10:00:00+09:00' }
      await s.check()
    }
    expect(has).not.toHaveBeenCalled()
  })

  it('실패하면 숨기고, 로그아웃 뒤에 온 응답은 다음 회원에게 보이지 않는다', async () => {
    const auth = login()
    const s = useUnreadAlertsStore()
    has.mockRejectedValueOnce(httpError(500, null, null))
    await s.check()
    expect(s.unread).toBe(false)
    const late = deferred<boolean>()
    has.mockReturnValueOnce(late.promise)
    const pending = s.check()
    auth.endSession()
    late.resolve(true)
    await pending
    expect(s.unread).toBe(false)
  })
})
