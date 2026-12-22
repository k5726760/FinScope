import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { NoticePage, NoticeView } from '@/api/types'
import { fetchNoticePage } from '@/api/endpoints/notices'
import LatestNotice from '../LatestNotice.vue'

vi.mock('@/api/endpoints/notices', () => ({ fetchNoticePage: vi.fn<() => Promise<NoticePage>>() }))
const pageMock = vi.mocked(fetchNoticePage)

function n(id: number, title: string, pinned = false): NoticeView {
  const at = '2026-12-15T10:00:00+09:00'
  return { id, title, body: '', pinned, publishedAt: at, publishStartsAt: null, publishEndsAt: null, updatedAt: at }
}

async function mountIt() {
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }] })
  await router.push('/')
  const w = mount(LatestNotice, { global: { plugins: [router] } })
  await flushPromises()
  return w
}

beforeEach(() => pageMock.mockReset())

describe('메인 홈페이지 공지 한 줄', () => {
  it('고정 공지가 있으면 그것, 없으면 최신 공지(limit 1로 조회)', async () => {
    pageMock.mockResolvedValue({ pinned: [n(1, '고정 안내', true)], items: [n(2, '최신')], nextCursor: null, hasNext: false })
    const a = await mountIt()
    expect(pageMock).toHaveBeenCalledWith(null, 1)
    expect(a.find('.latest__title').text()).toBe('고정 안내')
    expect(a.find('.latest__title').attributes('href')).toBe('/notices/1')
    pageMock.mockResolvedValue({ pinned: [], items: [n(2, '최신')], nextCursor: null, hasNext: false })
    const b = await mountIt()
    expect(b.find('.latest__title').text()).toBe('최신')
    expect(b.find('.latest__more').attributes('href')).toBe('/notices')
  })

  it('없음과 실패를 구분한다', async () => {
    pageMock.mockResolvedValue({ pinned: [], items: [], nextCursor: null, hasNext: false })
    expect((await mountIt()).text()).toContain('등록된 공지사항이 없습니다.')
    pageMock.mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    expect((await mountIt()).text()).toContain('공지사항을 불러오지 못했습니다.')
  })
})
