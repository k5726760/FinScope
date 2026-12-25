// 늦은 조회 응답이 최신 회원정보·ETag를 덮지 않는지.
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, expect, it, vi } from 'vitest'
import { fetchMe, type MeResult } from '@/api/endpoints/account'
import { deferred, me } from '@/features/auth/__tests__/support'
import { useAuthStore } from '../auth'

vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => void>(), fetchProfileImage: vi.fn<() => void>() }))
const get = vi.mocked(fetchMe)

beforeEach(() => {
  vi.resetAllMocks()
  window.sessionStorage.clear()
  setActivePinia(createPinia())
})

it('수정 응답을 반영한 뒤 도착한 이전 조회는 버린다', async () => {
  const auth = useAuthStore()
  auth.startSession('a.b.c')
  const old = deferred<MeResult>()
  get.mockReturnValueOnce(old.promise)
  const loading = auth.loadMe()
  auth.applyMe(me({ nickname: '새이름' }), '"2"')
  old.resolve({ me: me({ nickname: '옛이름' }), etag: '"1"' })
  expect((await loading)?.nickname).toBe('새이름')
  expect([auth.me?.nickname, auth.meEtag]).toEqual(['새이름', '"2"'])
})

it('먼저 시작한 조회가 나중 조회보다 늦게 끝나면 버린다', async () => {
  const auth = useAuthStore()
  auth.startSession('a.b.c')
  const first = deferred<MeResult>()
  get.mockReturnValueOnce(first.promise).mockResolvedValueOnce({ me: me({ nickname: '최신' }), etag: '"5"' })
  const a = auth.loadMe()
  await auth.loadMe(true)
  first.resolve({ me: me({ nickname: '이전' }), etag: '"4"' })
  await a
  expect([auth.me?.nickname, auth.meEtag]).toEqual(['최신', '"5"'])
})

it('수정한 뒤의 조회는 진행 중인 조회를 나눠 쓰지 않고, 새 세션에서는 다시 나눠 쓴다', async () => {
  const auth = useAuthStore()
  get.mockResolvedValue({ me: me(), etag: '"1"' })
  auth.startSession('a.b.c')
  await auth.loadMe()
  auth.applyMe(me(), '"2"')
  await auth.loadMe()
  auth.startSession('d.e.f')
  await auth.loadMe()
  expect(get.mock.calls.map((c) => c[0])).toEqual([false, true, false])
})

it('로그아웃한 뒤에는 수정 응답을 반영하지 않는다', () => {
  const auth = useAuthStore()
  auth.startSession('a.b.c')
  auth.endSession()
  auth.applyMe(me(), '"2"')
  expect(auth.me).toBeNull()
})
