// 작성·수정 화면 버튼: 넓은 화면과 모바일의 순서(문서 순서 = Tab 순서), 쓸 수 있는 버튼만, 목록의 고정 표시, 결과 불명 안내.
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { cancelMaintenanceWindow, deleteNotice, fetchAdminNotice, fetchAdminNotices, fetchMaintenanceWindow, setNoticePublished } from '@/api/endpoints/admin'
import { httpError } from '@/features/auth/__tests__/support'
import { dialog, press } from '@/features/mypage/__tests__/harness'
import EditActions from '../EditActions.vue'
import MaintenanceEditView from '../MaintenanceEditView.vue'
import NoticeAdminListView from '../NoticeAdminListView.vue'
import NoticeEditView from '../NoticeEditView.vue'
import { maintenanceWindow, mountAdmin, notice } from './support'

vi.mock('@/api/endpoints/admin')
vi.mock('@/api/endpoints/serviceStatus', () => ({ fetchServiceStatus: vi.fn<() => Promise<never>>(() => Promise.reject(new Error('test'))) }))

let listeners: (() => void)[] = []
let matches = false
/** 화면 너비가 760px 기준을 넘나든 상황을 만든다. */
function setNarrow(value: boolean): void {
  matches = value
  listeners.forEach((f) => f())
}

beforeEach(() => {
  vi.resetAllMocks()
  listeners = []
  matches = false
  vi.stubGlobal('matchMedia', () => ({
    get matches() {
      return matches
    },
    addEventListener: (_: string, f: () => void) => listeners.push(f),
    removeEventListener: (_: string, f: () => void) => (listeners = listeners.filter((x) => x !== f)),
  }))
})
afterEach(() => vi.unstubAllGlobals())

const order = () => [...document.querySelectorAll('.edit-actions a, .edit-actions button')].map((e) => e.textContent?.trim())
const openNotice = (path: string) => mountAdmin(path, { 'notices/new': NoticeEditView, 'notices/:id': NoticeEditView })
const openWindow = (path: string) => mountAdmin(path, { 'maintenance/new': MaintenanceEditView, 'maintenance/:id': MaintenanceEditView })

describe('버튼 순서', () => {
  it.each([
    ['초안', 'DRAFT', '게시'],
    ['게시 중', 'PUBLISHED', '게시 취소'],
  ] as const)('공지 수정(%s): 넓은 화면은 상태 버튼이 먼저, 모바일은 [목록으로]·[저장]이 먼저', async (_n, status, label) => {
    vi.mocked(fetchAdminNotice).mockResolvedValue({ item: notice({ status }), etag: '"1"' })
    await openNotice('/admin/notices/5')
    expect(order()).toEqual([label, '삭제', '목록으로', '저장'])
    setNarrow(true)
    await nextTick()
    expect(order()).toEqual(['목록으로', '저장', label, '삭제'])
  })

  it('공지 작성과 점검 일정 등록에는 쓸 수 있는 버튼만 있다', async () => {
    await openNotice('/admin/notices/new')
    expect(order()).toEqual(['목록으로', '초안으로 저장'])
    await openWindow('/admin/maintenance/new')
    expect(order()).toEqual(['목록으로', '등록'])
  })

  it('점검 일정 수정은 같은 원칙을 따르고, 취소된 일정에는 [목록으로]만 있다', async () => {
    vi.mocked(fetchMaintenanceWindow).mockResolvedValue({ item: maintenanceWindow(), etag: '"1"' })
    await openWindow('/admin/maintenance/7')
    expect(order()).toEqual(['일정 취소', '목록으로', '저장'])
    setNarrow(true)
    await nextTick()
    expect(order()).toEqual(['목록으로', '저장', '일정 취소'])
    vi.mocked(fetchMaintenanceWindow).mockResolvedValue({ item: maintenanceWindow({ status: 'CANCELLED' }), etag: '"2"' })
    await openWindow('/admin/maintenance/7')
    expect(order()).toEqual(['목록으로'])
  })

  it('너비가 바뀌어 순서가 달라져도 버튼의 초점을 잃지 않고, 화면을 떠나면 듣지 않는다', async () => {
    const w = mount(EditActions, { attachTo: document.body, slots: { default: '<button id="save">저장</button>', status: '<button id="remove">삭제</button>' } })
    for (const [id, narrow] of [['save', true], ['remove', false], ['remove', true], ['save', false]] as const) {
      document.getElementById(id)!.focus()
      setNarrow(narrow)
      await nextTick()
      await nextTick()
      expect(document.activeElement?.id).toBe(id)
    }
    w.unmount()
    expect(listeners).toHaveLength(0)
  })
})

describe('공지 관리 목록의 고정 표시', () => {
  it('고정 공지에만 제목 왼쪽에 아이콘을 두고, 낭독기에는 상태 열의 글자로만 알린다', async () => {
    vi.mocked(fetchAdminNotices).mockResolvedValue({
      items: [notice({ id: 1, title: '고정 글', status: 'PUBLISHED', pinned: true }), notice({ id: 2, title: '일반 글', status: 'PUBLISHED' })],
      nextCursor: null,
      hasNext: false,
    })
    await mountAdmin('/admin/notices', { notices: NoticeAdminListView })
    const [pinned, plain] = ['고정 글', '일반 글'].map((t) => [...document.querySelectorAll('a')].find((a) => a.textContent === t)!)
    const mark = pinned!.previousElementSibling!
    expect(mark.getAttribute('aria-hidden')).toBe('true')
    expect(mark.querySelectorAll('svg')).toHaveLength(1)
    expect(mark.querySelectorAll('a, button, [tabindex]')).toHaveLength(0)
    expect(plain!.previousElementSibling).toBeNull()
    expect(document.querySelectorAll('.mark--pinned')).toHaveLength(1)
    expect(document.body.textContent).toContain('게시 · 고정')
  })
})

describe('결과를 알 수 없는 관리 작업(500)', () => {
  const failed = () => httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
  it.each([
    ['공지 게시', '게시', '게시', () => vi.mocked(setNoticePublished)],
    ['공지 삭제', '삭제', '삭제', () => vi.mocked(deleteNotice)],
  ] as const)('%s: 서버 문구의 재시도 안내를 보여 주지 않고 다시 보낼 버튼도 없다', async (_n, open, go, api) => {
    vi.mocked(fetchAdminNotice).mockResolvedValue({ item: notice(), etag: '"1"' })
    api().mockRejectedValue(failed())
    await openNotice('/admin/notices/5')
    await press(open)
    await press(go, dialog()!)
    expect(dialog()!.textContent).not.toContain('다시 시도')
    expect([...dialog()!.querySelectorAll('footer button')].map((b) => b.textContent?.trim())).toEqual(['닫기'])
    expect(api()).toHaveBeenCalledTimes(1)
  })

  it('점검 일정 취소도 같다', async () => {
    vi.mocked(fetchMaintenanceWindow).mockResolvedValue({ item: maintenanceWindow(), etag: '"1"' })
    vi.mocked(cancelMaintenanceWindow).mockRejectedValue(failed())
    await openWindow('/admin/maintenance/7')
    await press('일정 취소')
    await press('일정 취소', dialog()!)
    expect(dialog()!.textContent).not.toContain('다시 시도')
    expect(cancelMaintenanceWindow).toHaveBeenCalledTimes(1)
  })
})
