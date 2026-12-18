import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { currentEpoch, onSessionEnd } from '@/app/session'
import { ApiError } from '@/api/errors'

vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => Promise<unknown>>() }))
import { fetchMe } from '@/api/endpoints/account'
import { SESSION_STORAGE_KEY, useAuthStore } from '../auth'

const meA = {
  userId: 1,
  email: 'a@example.test',
  createdAt: '2026-12-01T10:00:00+09:00',
  role: 'ROLE_USER' as const,
  emailVerified: true,
  nickname: 'A',
  hasProfileImage: false,
  profileImageUpdatedAt: null,
}

beforeEach(() => {
  window.sessionStorage.clear()
  setActivePinia(createPinia())
  vi.mocked(fetchMe).mockReset()
})

describe('인증 스토어', () => {
  it('세션 시작: 토큰을 메모리와 sessionStorage에 두고 세대를 올린다', () => {
    const auth = useAuthStore()
    const before = currentEpoch()
    auth.startSession('h.p.s')
    expect(auth.token).toBe('h.p.s')
    expect(window.sessionStorage.getItem(SESSION_STORAGE_KEY)).toBe('h.p.s')
    expect(currentEpoch()).toBe(before + 1)
  })

  it('새로고침: sessionStorage의 토큰을 읽고, JWT 모양이 아니면 버린다', () => {
    window.sessionStorage.setItem(SESSION_STORAGE_KEY, 'h.p.s')
    expect(useAuthStore().token).toBe('h.p.s')
    setActivePinia(createPinia())
    window.sessionStorage.setItem(SESSION_STORAGE_KEY, '<script>')
    expect(useAuthStore().token).toBeNull()
  })

  it('계정 전환: 이전 사용자 정보·ETag를 비우고 정리 함수를 실행한다', async () => {
    vi.mocked(fetchMe).mockResolvedValue({ me: meA, etag: '"2"' })
    const auth = useAuthStore()
    auth.startSession('a.a.a')
    await auth.loadMe()
    expect(auth.me?.nickname).toBe('A')
    const cleanup = vi.fn<() => void>()
    const off = onSessionEnd(cleanup)
    auth.startSession('b.b.b')
    expect(auth.me).toBeNull()
    expect(auth.meEtag).toBeNull()
    expect(cleanup).toHaveBeenCalledTimes(1)
    off()
  })

  it('로그아웃: 토큰·저장소·사용자 정보를 모두 지운다', () => {
    const auth = useAuthStore()
    auth.startSession('a.a.a')
    auth.endSession()
    expect(auth.token).toBeNull()
    expect(auth.isAuthenticated).toBe(false)
    expect(window.sessionStorage.getItem(SESSION_STORAGE_KEY)).toBeNull()
  })

  it('이전 세대 응답(stale)·401은 반영하지 않고 null', async () => {
    const auth = useAuthStore()
    auth.startSession('a.a.a')
    vi.mocked(fetchMe).mockRejectedValueOnce(new ApiError({ kind: 'stale' }))
    expect(await auth.loadMe()).toBeNull()
    vi.mocked(fetchMe).mockRejectedValueOnce(new ApiError({ kind: 'http', status: 401 }))
    expect(await auth.loadMe()).toBeNull()
    expect(auth.me).toBeNull()
  })

  it('5xx는 토큰을 지우지 않고 오류를 올린다', async () => {
    const auth = useAuthStore()
    auth.startSession('a.a.a')
    vi.mocked(fetchMe).mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500 }))
    await expect(auth.loadMe()).rejects.toMatchObject({ status: 500 })
    expect(auth.token).toBe('a.a.a')
  })

  it('역할·인증 상태 계산(모르면 null)', async () => {
    const auth = useAuthStore()
    auth.startSession('a.a.a')
    expect(auth.emailVerified).toBeNull()
    vi.mocked(fetchMe).mockResolvedValue({ me: { ...meA, role: 'ROLE_ADMIN', emailVerified: false }, etag: null })
    await auth.loadMe()
    expect(auth.isAdmin).toBe(true)
    expect(auth.emailVerified).toBe(false)
  })
})
