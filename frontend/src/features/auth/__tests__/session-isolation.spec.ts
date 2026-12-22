import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useAuthStore } from '@/stores/auth'
import { deferred, me } from './support'

vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => Promise<unknown>>() }))
import { fetchMe } from '@/api/endpoints/account'
import { ApiError } from '@/api/errors'

beforeEach(() => {
  window.sessionStorage.clear()
  setActivePinia(createPinia())
  vi.mocked(fetchMe).mockReset()
})

describe('계정 전환 격리 (P7-3)', () => {
  it('다른 계정으로 로그인하면 이전 계정의 늦은 내 정보 응답을 버린다', async () => {
    const auth = useAuthStore()
    const late = deferred<{ me: ReturnType<typeof me>; etag: string }>()
    vi.mocked(fetchMe).mockReturnValueOnce(late.promise)
    auth.startSession('a.a.a')
    const pendingA = auth.loadMe()
    vi.mocked(fetchMe).mockResolvedValueOnce({ me: me({ userId: 2, email: 'b@example.test' }), etag: '"9"' })
    await auth.signIn('b.b.b')
    // 이전 세대 응답은 http 계층에서 stale로 거부된다(여기서는 그 결과를 흉내 낸다)
    late.reject(new ApiError({ kind: 'stale' }))
    await pendingA
    expect(auth.token).toBe('b.b.b')
    expect(auth.me?.email).toBe('b@example.test')
  })

  it('토큰 모양이 아닌 로그인 응답으로는 세션을 바꾸지 않는다', async () => {
    const auth = useAuthStore()
    auth.startSession('a.a.a')
    expect(await auth.signIn('<script>')).toBe(false)
    expect(auth.token).toBe('a.a.a')
  })

  it('403 EMAIL_NOT_VERIFIED를 받으면 화면 판단도 미인증으로 맞춘다', async () => {
    const auth = useAuthStore()
    vi.mocked(fetchMe).mockResolvedValue({ me: me({ emailVerified: true }), etag: '"1"' })
    await auth.signIn('a.a.a')
    auth.markEmailUnverified()
    expect(auth.emailVerified).toBe(false)
  })
})
