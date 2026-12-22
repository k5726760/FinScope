// 공개 공지·점검 안내 통합 목록(P7_FINAL_UI_SPEC §8.4, P7_UI_DESIGN §8.6).
// - 탭: 전체 / 공지사항 / 시스템 점검. 분류는 출처 API로 정한다(/notices = 공지사항, /maintenance = 시스템 점검).
// - "전체" 순서: 고정 공지 → 진행 중 점검 → 예정 점검 → 일반 공지(더 보기). 출처를 섞어 시간순으로 다시 정렬하지 않는다.
// - 점검 상태 표시는 API 묶음(current/upcoming)으로만 정한다(브라우저 시계로 판정하지 않음).
// - 공지 커서는 스냅샷 일관성이 없으므로 id로 중복을 지운다(API §9.4).
import { computed, ref } from 'vue'
import { fetchMaintenance, fetchNoticePage } from '@/api/endpoints/notices'
import { isApiError } from '@/api/errors'
import type { MaintenanceWindowView, NoticeView } from '@/api/types'
import { formatKstDate, formatKstDateTime } from '@/utils/format'
import type { NoticeStatus } from './NoticeStatusMark.vue'

export type NoticeTab = 'all' | 'notice' | 'maintenance'

export const NOTICE_TABS: readonly { key: NoticeTab; label: string }[] = [
  { key: 'all', label: '전체' },
  { key: 'notice', label: '공지사항' },
  { key: 'maintenance', label: '시스템 점검' },
]

export function parseNoticeTab(value: unknown): NoticeTab {
  return value === 'notice' || value === 'maintenance' ? value : 'all'
}

export interface FeedRow {
  key: string
  title: string
  to: string
  date: string
  /** API 값으로만 정한다(pinned 필드, /maintenance의 current·upcoming). 일반 공지는 null */
  status: NoticeStatus | null
}

type Status = 'idle' | 'loading' | 'ready' | 'error'

function noticeRow(n: NoticeView): FeedRow {
  return { key: `notice:${n.id}`, title: n.title, to: `/notices/${n.id}`, date: formatKstDate(n.publishedAt) ?? '', status: n.pinned ? 'pinned' : null }
}

function maintenanceRow(m: MaintenanceWindowView, status: 'ongoing' | 'upcoming'): FeedRow {
  const start = formatKstDateTime(m.scheduledStartAt) ?? ''
  const end = formatKstDateTime(m.scheduledEndAt) ?? ''
  return { key: `maintenance:${m.id}`, title: m.title, to: `/notices/maintenance/${m.id}`, date: `${start} ~ ${end}`, status }
}

export function useNoticeFeed() {
  const tab = ref<NoticeTab>('all')
  const status = ref<Status>('idle')
  const moreStatus = ref<'idle' | 'loading' | 'error'>('idle')
  const pinned = ref<NoticeView[]>([])
  const items = ref<NoticeView[]>([])
  const current = ref<MaintenanceWindowView[]>([])
  const upcoming = ref<MaintenanceWindowView[]>([])
  const cursor = ref<string | null>(null)
  const hasNext = ref(false)
  let seen = new Set<string>()
  let token = 0
  let controller: AbortController | null = null

  const includesNotices = computed(() => tab.value !== 'maintenance')
  const includesMaintenance = computed(() => tab.value !== 'notice')

  function keep(list: NoticeView[]): NoticeView[] {
    return list.filter((n) => {
      const k = `notice:${n.id}`
      if (seen.has(k)) return false
      seen.add(k)
      return true
    })
  }

  async function load(next: NoticeTab): Promise<void> {
    const mine = ++token
    controller?.abort()
    controller = new AbortController()
    tab.value = next
    status.value = 'loading'
    moreStatus.value = 'idle'
    seen = new Set()
    pinned.value = []
    items.value = []
    current.value = []
    upcoming.value = []
    cursor.value = null
    hasNext.value = false
    try {
      const [page, maintenance] = await Promise.all([
        includesNotices.value ? fetchNoticePage(null, undefined, controller.signal) : Promise.resolve(null),
        includesMaintenance.value ? fetchMaintenance() : Promise.resolve(null),
      ])
      if (mine !== token) return
      if (page) {
        pinned.value = keep(page.pinned)
        items.value = keep(page.items)
        cursor.value = page.nextCursor
        hasNext.value = page.hasNext && page.nextCursor !== null
      }
      if (maintenance) {
        current.value = maintenance.current
        upcoming.value = maintenance.upcoming
      }
      status.value = 'ready'
    } catch (e) {
      if (mine !== token || (isApiError(e) && e.isIgnorable)) return
      status.value = 'error'
    }
  }

  async function loadMore(): Promise<void> {
    if (!hasNext.value || !cursor.value || moreStatus.value === 'loading') return
    const mine = token
    moreStatus.value = 'loading'
    try {
      const page = await fetchNoticePage(cursor.value, undefined, controller?.signal)
      if (mine !== token) return
      items.value = [...items.value, ...keep(page.items)]
      cursor.value = page.nextCursor
      hasNext.value = page.hasNext && page.nextCursor !== null
      moreStatus.value = 'idle'
    } catch (e) {
      if (mine !== token || (isApiError(e) && e.isIgnorable)) return
      // 커서를 그대로 두어 다시 시도할 수 있게 한다.
      moreStatus.value = 'error'
    }
  }

  function dispose(): void {
    token++
    controller?.abort()
  }

  const rows = computed<FeedRow[]>(() => {
    const out: FeedRow[] = []
    if (includesNotices.value) out.push(...pinned.value.map(noticeRow))
    if (includesMaintenance.value) {
      out.push(...current.value.map((m) => maintenanceRow(m, 'ongoing')))
      out.push(...upcoming.value.map((m) => maintenanceRow(m, 'upcoming')))
    }
    if (includesNotices.value) out.push(...items.value.map(noticeRow))
    return out
  })

  return { tab, status, moreStatus, rows, hasNext, load, loadMore, dispose }
}
