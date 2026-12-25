// 프로필 사진 저장소: 요청 1회, 임시 주소 해제, 계정 격리.
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { fetchMe, fetchProfileImage } from '@/api/endpoints/account'
import { deferred, httpError, me } from '@/features/auth/__tests__/support'
import { useAuthStore } from '../auth'
import { useProfileImageStore } from '../profileImage'

vi.mock('@/api/endpoints/account', () => ({ fetchMe: vi.fn<() => void>(), fetchProfileImage: vi.fn<() => void>() }))
const get = vi.mocked(fetchProfileImage)
const withPhoto = (over = {}) => me({ hasProfileImage: true, profileImageUpdatedAt: '2026-12-24T10:00:00Z', ...over })
let n = 0
const live = new Set<string>()

beforeEach(() => {
  vi.resetAllMocks()
  window.sessionStorage.clear()
  live.clear()
  setActivePinia(createPinia())
  URL.createObjectURL = vi.fn<() => string>(() => {
    const u = `blob:test/${++n}`
    live.add(u)
    return u
  })
  URL.revokeObjectURL = vi.fn<(u: string) => void>((u: string) => void live.delete(u))
})
afterEach(() => useAuthStore().endSession())

async function signedIn(profile = withPhoto()) {
  const auth = useAuthStore()
  const image = useProfileImageStore()
  auth.startSession('a.b.c')
  auth.applyMe(profile, '"1"')
  await flushPromises()
  return { auth, image }
}

it('사진이 없는 계정은 요청하지 않는다', async () => {
  const { image } = await signedIn(me())
  expect(get).not.toHaveBeenCalled()
  expect(image.url).toBeNull()
})

it('여러 곳에서 써도, 닉네임만 바뀌어도 한 번만 받는다', async () => {
  get.mockResolvedValue(new Blob(['a']))
  const { auth, image } = await signedIn()
  useProfileImageStore()
  auth.applyMe(withPhoto({ nickname: '이름' }), '"2"')
  await flushPromises()
  expect(get).toHaveBeenCalledTimes(1)
  expect(live.has(image.url!)).toBe(true)
})

it('바꾸면(시각이 같아도) 새로 받고 이전 주소를 해제한다', async () => {
  get.mockImplementation(async () => new Blob(['a']))
  const { auth, image } = await signedIn()
  const before = image.url
  image.markChanged()
  auth.applyMe(withPhoto(), '"2"')
  await flushPromises()
  expect(get).toHaveBeenCalledTimes(2)
  expect(image.url).not.toBe(before)
  expect([...live]).toEqual([image.url])
})

it('삭제·로그아웃하면 주소를 해제하고 기본 이미지로 돌아간다', async () => {
  get.mockImplementation(async () => new Blob(['a']))
  const { auth, image } = await signedIn()
  auth.applyMe(me(), '"2"')
  await flushPromises()
  expect([image.url, live.size]).toEqual([null, 0])
  auth.applyMe(withPhoto(), '"3"')
  await flushPromises()
  expect(live.size).toBe(1)
  auth.endSession()
  expect([image.url, live.size]).toEqual([null, 0])
})

it('이전 계정의 늦은 사진은 새 계정에 보이지 않는다', async () => {
  const slow = deferred<Blob | null>()
  get.mockReturnValueOnce(slow.promise)
  const { auth, image } = await signedIn()
  auth.startSession('d.e.f')
  auth.applyMe(me({ userId: 2 }), '"1"')
  slow.resolve(new Blob(['old']))
  await flushPromises()
  expect([image.url, live.size, image.status]).toEqual([null, 0, 'none'])
})

it('실패하면 기본 이미지로 두고, 다시 시도할 때만 다시 받는다', async () => {
  get.mockRejectedValueOnce(httpError(500, null, null)).mockResolvedValueOnce(new Blob(['a']))
  const { image } = await signedIn()
  expect([image.status, image.url]).toEqual(['failed', null])
  expect(get).toHaveBeenCalledTimes(1)
  await image.retry()
  expect(image.status).toBe('ready')
})

it('서버에 사진이 없으면(204) 내 정보를 다시 읽는다', async () => {
  get.mockResolvedValue(null)
  vi.mocked(fetchMe).mockResolvedValue({ me: me(), etag: '"9"' })
  const { auth, image } = await signedIn()
  await flushPromises()
  expect([image.url, auth.me?.hasProfileImage]).toEqual([null, false])
})

it('멈추면 진행 중 요청을 취소하고, 다시 시작하면 받는다', async () => {
  let signal: AbortSignal | undefined
  get.mockImplementationOnce((s) => {
    signal = s
    return new Promise(() => {})
  })
  const { image } = await signedIn()
  image.pause()
  expect(signal?.aborted).toBe(true)
  get.mockResolvedValueOnce(new Blob(['a']))
  image.resume()
  await flushPromises()
  expect(image.status).toBe('ready')
})
