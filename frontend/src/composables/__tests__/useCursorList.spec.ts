// 커서 목록: 더 보기 이어 붙이기·중복 제거·실패 보존, 늦은 응답과 로그아웃 뒤 응답 무시.
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope } from 'vue'
import type { CursorPage } from '@/api/types'
import { deferred, httpError } from '@/features/auth/__tests__/support'
import { useAuthStore } from '@/stores/auth'
import { useCursorList } from '../useCursorList'

type Page = CursorPage<{ id: number }>
const page = (ids: number[], nextCursor: string | null = null): Page => ({ items: ids.map((id) => ({ id })), nextCursor, hasNext: nextCursor !== null })
const fetchPage = vi.fn<(cursor: string | null, signal: AbortSignal) => Promise<Page>>()
const make = () => effectScope().run(() => useCursorList(fetchPage))!
const ids = (l: ReturnType<typeof make>) => l.items.value.map((i) => i.id)

beforeEach(() => {
  setActivePinia(createPinia())
  fetchPage.mockReset()
})

describe('useCursorList', () => {
  it('다음 쪽을 이어 붙이고 겹친 항목은 한 번만 둔다', async () => {
    fetchPage.mockResolvedValueOnce(page([3, 2], 'c1')).mockResolvedValueOnce(page([2, 1]))
    const l = make()
    await l.load()
    await l.loadMore()
    expect(fetchPage.mock.calls.map((c) => c[0])).toEqual([null, 'c1'])
    expect(ids(l)).toEqual([3, 2, 1])
    expect(l.hasNext.value).toBe(false)
  })

  it('더 보기와 새로 읽기가 실패해도 받은 목록은 둔다', async () => {
    fetchPage.mockResolvedValueOnce(page([3], 'c1')).mockRejectedValue(httpError(500, null, null))
    const l = make()
    await l.load()
    await l.loadMore()
    expect([l.more.value, ids(l)]).toEqual(['error', [3]])
    await l.load(true)
    expect([l.staleList.value, l.status.value, ids(l)]).toEqual([true, 'ready', [3]])
  })

  it('먼저 보낸 요청의 늦은 응답은 버린다', async () => {
    const slow = deferred<Page>()
    fetchPage.mockReturnValueOnce(slow.promise).mockResolvedValueOnce(page([9]))
    const l = make()
    void l.load()
    await l.load()
    slow.resolve(page([1]))
    await flushPromises()
    expect(ids(l)).toEqual([9])
  })

  it('로그아웃하면 비우고, 그 뒤에 온 응답도 넣지 않는다', async () => {
    const auth = useAuthStore()
    auth.startSession('a.b.c')
    fetchPage.mockResolvedValueOnce(page([3], 'c1'))
    const l = make()
    await l.load()
    const slow = deferred<Page>()
    fetchPage.mockReturnValueOnce(slow.promise)
    void l.loadMore()
    auth.endSession()
    slow.resolve(page([2]))
    await flushPromises()
    expect(ids(l)).toEqual([])
  })
})
