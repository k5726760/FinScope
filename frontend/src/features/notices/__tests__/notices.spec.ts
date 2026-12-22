import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { MaintenanceView, NoticePage, NoticeView } from '@/api/types'
import { fetchMaintenance, fetchNotice, fetchNoticePage } from '@/api/endpoints/notices'
import NoticeListView from '../NoticeListView.vue'
import NoticeDetailView from '../NoticeDetailView.vue'
import MaintenanceNoticeDetailView from '../MaintenanceNoticeDetailView.vue'
import { classifyPublicError } from '../publicErrors'

vi.mock('@/api/endpoints/notices', () => ({
  NOTICE_PAGE_SIZE: 20,
  fetchNoticePage: vi.fn<(cursor: string | null) => Promise<NoticePage>>(),
  fetchNotice: vi.fn<(id: number) => Promise<NoticeView>>(),
  fetchMaintenance: vi.fn<() => Promise<MaintenanceView>>(),
}))

const pageMock = vi.mocked(fetchNoticePage)
const noticeMock = vi.mocked(fetchNotice)
const maintMock = vi.mocked(fetchMaintenance)

function n(id: number, title: string, pinned = false): NoticeView {
  const at = '2026-12-15T10:00:00+09:00'
  return { id, title, body: `본문 ${id}`, pinned, publishedAt: at, publishStartsAt: null, publishEndsAt: null, updatedAt: at }
}

const maint: MaintenanceView = {
  current: [{ id: 7, title: '진행 중 점검', body: '진행', scheduledStartAt: '2026-12-18T02:00:00+09:00', scheduledEndAt: '2026-12-18T04:00:00+09:00' }],
  upcoming: [{ id: 8, title: '예정 점검', body: '예정', scheduledStartAt: '2026-12-24T01:00:00+09:00', scheduledEndAt: '2026-12-24T03:00:00+09:00' }],
}

async function mountAt(path: string) {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/notices', component: NoticeListView },
      { path: '/notices/maintenance/:id', component: MaintenanceNoticeDetailView },
      { path: '/notices/:id', component: NoticeDetailView },
      { path: '/maintenance', component: { template: '<div />' } },
    ],
  })
  await router.push(path)
  await router.isReady()
  const w = mount({ template: '<RouterView />' }, { global: { plugins: [router] } })
  await flushPromises()
  return { w, router }
}

beforeEach(() => {
  window.sessionStorage.clear()
  setActivePinia(createPinia())
  pageMock.mockReset()
  noticeMock.mockReset()
  maintMock.mockReset()
})

describe('공지 목록', () => {
  it('전체 탭: 고정 → 진행 중 점검 → 예정 점검 → 일반 공지 순서, 표시는 API 묶음 기준', async () => {
    pageMock.mockResolvedValue({ pinned: [n(1, '고정 공지', true)], items: [n(2, '일반 A'), n(3, '일반 B')], nextCursor: null, hasNext: false })
    maintMock.mockResolvedValue(maint)
    const { w } = await mountAt('/notices')
    expect(w.findAll('.notices__text').map((x) => x.text())).toEqual(['고정 공지', '진행 중 점검', '예정 점검', '일반 A', '일반 B'])
    const rows = w.findAll('.notices__row')
    // 상태: 고정(압정, 화면 글자 없음·숨김 글자 "고정 공지"), 진행 중·예정(아이콘 + 문구), 일반 공지는 표시 없음
    expect(rows.map((r) => r.find('.mark').exists())).toEqual([true, true, true, false, false])
    expect(rows[0]?.find('.mark--pinned .visually-hidden').text()).toBe('고정 공지')
    expect(rows[0]?.find('.mark__text').exists()).toBe(false)
    expect(rows[1]?.find('.mark--ongoing .mark__text').text()).toBe('점검 진행 중')
    expect(rows[2]?.find('.mark--upcoming .mark__text').text()).toBe('점검 예정')
    expect(w.findAll('.notices__link').map((a) => a.attributes('href'))).toEqual(['/notices/1', '/notices/maintenance/7', '/notices/maintenance/8', '/notices/2', '/notices/3'])
    expect(w.findAll('.notices__date')[0]?.text()).toBe('2026.12.15')
    expect(w.findAll('.notices__date')[1]?.text()).toBe('2026.12.18 02:00 ~ 2026.12.18 04:00')
    expect(w.find('[aria-current="page"]').text()).toBe('전체')
  })

  it('공지사항 탭은 점검 API를 부르지 않고, 시스템 점검 탭은 공지 API를 부르지 않는다', async () => {
    pageMock.mockResolvedValue({ pinned: [], items: [n(2, '일반 A')], nextCursor: null, hasNext: false })
    maintMock.mockResolvedValue(maint)
    const { w, router } = await mountAt('/notices?tab=notice')
    expect(maintMock).not.toHaveBeenCalled()
    expect(w.findAll('.notices__text').map((x) => x.text())).toEqual(['일반 A'])
    expect(w.find('.mark').exists()).toBe(false)
    pageMock.mockClear()
    await router.push('/notices?tab=maintenance')
    await flushPromises()
    expect(pageMock).not.toHaveBeenCalled()
    expect(w.findAll('.notices__name')).toHaveLength(2)
    expect(w.find('[aria-current="page"]').text()).toBe('시스템 점검')
  })

  it('더 보기: 커서로 이어 받고 id 중복을 지운다, 실패해도 커서를 지켜 다시 시도한다', async () => {
    pageMock.mockResolvedValueOnce({ pinned: [n(1, '고정', true)], items: [n(5, '다섯'), n(4, '넷')], nextCursor: 'c1', hasNext: true })
    maintMock.mockResolvedValue({ current: [], upcoming: [] })
    const { w } = await mountAt('/notices?tab=notice')
    pageMock.mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    await w.find('.notices__more button').trigger('click')
    await flushPromises()
    expect(w.find('.notices__more-error').text()).toBe('공지사항을 더 불러오지 못했습니다.')
    expect(pageMock).toHaveBeenLastCalledWith('c1', undefined, expect.anything())
    pageMock.mockResolvedValueOnce({ pinned: [], items: [n(4, '넷'), n(3, '셋')], nextCursor: null, hasNext: false })
    await w.find('.notices__more button').trigger('click')
    await flushPromises()
    expect(pageMock).toHaveBeenLastCalledWith('c1', undefined, expect.anything())
    expect(w.findAll('.notices__text').map((x) => x.text())).toEqual(['고정', '다섯', '넷', '셋'])
    expect(w.findAll('.mark--pinned')).toHaveLength(1)
    expect(w.find('.notices__more').exists()).toBe(false)
  })

  it('빈 목록과 불러오기 실패를 구분하고, 실패하면 다시 시도할 수 있다', async () => {
    pageMock.mockResolvedValue({ pinned: [], items: [], nextCursor: null, hasNext: false })
    maintMock.mockResolvedValue({ current: [], upcoming: [] })
    const { w, router } = await mountAt('/notices')
    expect(w.text()).toContain('등록된 공지사항이 없습니다.')
    await router.push('/notices?tab=maintenance')
    await flushPromises()
    expect(w.text()).toContain('예정된 시스템 점검이 없습니다.')

    maintMock.mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    await router.push('/notices')
    await flushPromises()
    expect(w.text()).toContain('공지사항을 불러오지 못했습니다.')
    await w.find('button').trigger('click')
    await flushPromises()
    expect(w.text()).toContain('등록된 공지사항이 없습니다.')
  })

  it('제목·본문은 글자 그대로(HTML로 해석하지 않음)', async () => {
    pageMock.mockResolvedValue({ pinned: [], items: [n(2, '<img src=x onerror=alert(1)>')], nextCursor: null, hasNext: false })
    maintMock.mockResolvedValue({ current: [], upcoming: [] })
    const { w } = await mountAt('/notices?tab=notice')
    expect(w.find('.notices__list img').exists()).toBe(false)
    expect(w.find('.notices__text').text()).toBe('<img src=x onerror=alert(1)>')
  })
})

describe('공지 상세', () => {
  it('제목·날짜·본문(줄바꿈 유지, HTML 해석 없음)과 목록으로', async () => {
    noticeMock.mockResolvedValue({ ...n(3, '안내'), body: '첫 줄\n<b>둘째 줄</b>' })
    const { w, router } = await mountAt('/notices/3')
    expect(noticeMock).toHaveBeenCalledWith(3, expect.anything())
    expect(w.find('h1').text()).toBe('안내')
    expect(w.find('time').text()).toBe('2026.12.15')
    expect(w.find('.detail__body').text()).toBe('첫 줄\n<b>둘째 줄</b>')
    expect(w.find('.detail__body b').exists()).toBe(false)
    await w.find('.detail__foot button').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/notices')
  })

  it('없는 공지(404)·숫자가 아닌 주소는 "찾을 수 없음", 통신 실패는 다시 시도, 점검 503은 점검 안내로', async () => {
    noticeMock.mockRejectedValueOnce(new ApiError({ kind: 'http', status: 404, code: 'RESOURCE_NOT_FOUND' }))
    const a = await mountAt('/notices/99')
    expect(a.w.text()).toContain('공지사항을 찾을 수 없습니다.')

    noticeMock.mockClear()
    const b = await mountAt('/notices/abc')
    expect(noticeMock).not.toHaveBeenCalled()
    expect(b.w.text()).toContain('공지사항을 찾을 수 없습니다.')

    noticeMock.mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    const c = await mountAt('/notices/5')
    expect(c.w.text()).toContain('공지사항을 불러오지 못했습니다.')
    noticeMock.mockResolvedValueOnce(n(5, '다시 받은 공지'))
    await c.w.find('.detail__state button').trigger('click')
    await flushPromises()
    expect(c.w.find('h1').text()).toBe('다시 받은 공지')

    noticeMock.mockRejectedValueOnce(new ApiError({ kind: 'http', status: 503, code: 'SERVICE_MAINTENANCE' }))
    const d = await mountAt('/notices/6')
    expect(d.w.text()).toContain('서비스 점검 중입니다.')
    expect(d.w.find('a[href="/maintenance"]').exists()).toBe(true)
  })

  it('점검 안내 상세는 GET /maintenance에서 찾고, 목록에 없으면 찾을 수 없음', async () => {
    maintMock.mockResolvedValue(maint)
    const a = await mountAt('/notices/maintenance/8')
    expect(a.w.find('.detail__tag').text()).toBe('점검 예정')
    expect(a.w.find('.detail__tag .mark--upcoming').exists()).toBe(true)
    expect(a.w.find('h1').text()).toBe('예정 점검')
    expect(a.w.find('.detail__date').text()).toContain('2026.12.24 01:00')
    const b = await mountAt('/notices/maintenance/123')
    expect(b.w.text()).toContain('점검 안내를 찾을 수 없습니다.')
  })

  it('공개 오류 구분', () => {
    expect(classifyPublicError(new ApiError({ kind: 'http', status: 404 }))).toBe('not-found')
    expect(classifyPublicError(new ApiError({ kind: 'http', status: 503, code: 'SERVICE_STATUS_UNAVAILABLE' }))).toBe('maintenance')
    expect(classifyPublicError(new ApiError({ kind: 'http', status: 503, code: 'ANALYSIS_IN_PROGRESS' }))).toBe('failed')
    expect(classifyPublicError(new ApiError({ kind: 'http', status: 500 }))).toBe('failed')
    expect(classifyPublicError(new ApiError({ kind: 'timeout' }))).toBe('failed')
    expect(classifyPublicError(new Error('x'))).toBe('failed')
  })
})
