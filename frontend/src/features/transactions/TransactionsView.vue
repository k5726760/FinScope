<script setup lang="ts">
// T01 거래 내역 조회(확정 시안 transactions, P7_FINAL_UI_SPEC D8·§6.6·§15 P7-5A). 조회만 한다(등록·수정·삭제·업로드는 P7-5B~D).
// - 기본 기간: S1(GET /me/spending/summary)을 먼저 받고, 그 응답의 from·to로 목록(GET /me/transactions)을 조회한다.
// - 직접 선택: 목록만 조회한다. KPI는 이 세션에서 이미 받은 S1 가운데 기간이 정확히 같은 것만 쓰고, 없으면 §11 #8 안내.
// - 유형 탭·필터는 목록에만 적용한다. KPI는 기간 전체 합계이며 필터가 있으면 §11 #9 안내를 붙인다.
// - 기간·유형·필터가 바뀌면 커서를 처음부터 다시 받고, 늦게 온 응답은 버린다. 세션이 바뀌면 상태와 S1 기록을 비운다.
// - 합계·금액을 계산하지 않는다. 값을 콘솔에 남기지 않는다.
// 2026-12-22 P7-5A 보완(사용자 승인 A1~A5·B1~B7·D1·D5):
// - A2: Retry-After 대기 중에는 요청을 만드는 조작만 막는다(필터 초안 입력·다른 화면 이동은 그대로). 대기가 끝나도 자동 요청하지 않는다.
// - A3: 현재 요청의 대기 아닌 응답(성공·실패)을 받으면 대기 상태를 푼다. 늦은 응답은 순번 확인에서 먼저 버려 상태를 바꾸지 못한다.
// 2026-12-23 P7-5E 보완(사용자 별도 승인 A1): 누른 버튼이 요청 때문에 사라지거나 비활성이 되어도 키보드 위치를 잃지 않게 한다(holdFocus·focusFailure).
// 2026-12-24 P7-7 D6: 소비 분석에서 넘긴 주소의 기간·유형·카테고리로 시작한다. 화면에서 조건을 바꾸면 주소의 조건을 지운다(값이 어긋나지 않게).
// - A4·A5: 실패를 단계(합계 S1·목록·다음 페이지)로 나눈다. 받은 합계는 목록이 실패해도 보이고, 합계 실패는 KPI 자리에서 안내한다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import MoneyText from '@/components/base/MoneyText.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { fetchCategories } from '@/api/endpoints/categories'
import { fetchSpendingSummary } from '@/api/endpoints/spending'
import { fetchTransactionPage, type CreatedTransaction } from '@/api/endpoints/transactions'
import type { CategoryItem, SpendingPeriod, SpendingSummary, TransactionItem } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { useRetryAfter } from '@/composables/useRetryAfter'
import { kstToday } from '@/features/finance/kstDate'
import KpiAmount from './KpiAmount.vue'
import TransactionCreateDialog from './TransactionCreateDialog.vue'
import TransactionDetailDialog from './TransactionDetailDialog.vue'
import { amountTone, categoryLabel, KPI_FIT_BASE, kpiFitRatio, rowDate, rowTags, signedAmount, typeLabel } from './display'
import { formatWon } from '@/utils/format'
import {
  TYPE_TABS,
  advancedCount,
  emptyAdvanced,
  entryFromQuery,
  expenseTypeUsable,
  hasActiveFilter,
  normalizeAdvanced,
  toQuery,
  type AdvancedFilters,
  type TypeTab,
} from './filters'
import { toTxFeedback } from './feedback'
import type { DetailChange } from './transactionForm'
import { PERIOD_OPTIONS, matchSummary, monthRange, rangeLabel, validateRange, type DateRange, type PeriodChoice, type RangeError } from './period'
import { TX_EDIT_TEXT as E, TX_TEXT as T } from './texts'

type Phase = 'loading' | 'error' | 'ready'
/** 실패한 요청 단계. summary = 기본 기간의 S1, list = 첫 페이지, more = 다음 페이지. */
type Stage = 'summary' | 'list' | 'more'

interface Failure {
  stage: Stage
  maintenance: boolean
  message: string
  traceId: string | null
}

interface Wait {
  stage: Stage
  title: string
  initialSeconds: number | null
}

const uid = useId()
const filterPanelId = `tx-filter-${uid}`
const customErrorId = `tx-custom-error-${uid}`
const expenseHelpId = `${uid}-etype-help`

/** 모바일 배치 경계(AppShell과 같은 760px). 필터 적용 뒤 패널 접기(B7)에만 쓴다. */
const NARROW_QUERY = '(max-width: 760px)'

// ── 주소의 조건(D6) ──
const route = useRoute()
const router = useRouter()
const ownPath = route.path
/** 화면에 반영한 주소. 이 화면이 스스로 지운 것과 뒤로 가기 등으로 바뀐 것을 구분한다. */
let seenQuery = queryKey()
const entry = entryFromQuery(route.query)

const period = ref<PeriodChoice>(entry.period)
const typeTab = ref<TypeTab>(entry.type)
const applied = ref<AdvancedFilters>({ ...emptyAdvanced(), category: entry.category })
const draft = ref<AdvancedFilters>({ ...applied.value })
const filtersOpen = ref(false)
const root = ref<HTMLElement | null>(null)
const filterToggle = ref<HTMLButtonElement | null>(null)
const filterPanel = ref<HTMLFormElement | null>(null)
const listState = ref<HTMLElement | null>(null)
const kpiState = ref<HTMLElement | null>(null)
const moreBox = ref<HTMLElement | null>(null)
const categorySelect = ref<HTMLSelectElement | null>(null)
const categoryHelp = ref<HTMLElement | null>(null)

const customFrom = ref('')
const customTo = ref('')
const customMonth = ref('')
const customError = ref<RangeError | null>(null)

/** 이번 세션에서 받은 S1 응답(기간별 마지막 값). 세션이 바뀌면 비운다. */
const summaries = ref(new Map<SpendingPeriod, SpendingSummary>())
const summary = ref<SpendingSummary | null>(null)
const range = ref<DateRange | null>(null)

const phase = ref<Phase>('loading')
const showLoading = ref(false)
const items = ref<TransactionItem[]>([])
const nextCursor = ref<string | null>(null)
const hasNext = ref(false)
/** 다음 페이지에서 이미 받은 id가 다시 왔는지. 그랬다면 마지막 페이지라도 전체 건수로 단정하지 않는다(B2). */
const dedupedAny = ref(false)
const moreLoading = ref(false)
const failure = ref<Failure | null>(null)
const wait = ref<Wait | null>(null)
/**
 * 화면 낭독기용 목록 상태(role=status, 화면에는 숨김). N1(2026-12-22 승인):
 * 새 조회를 시작하면 비우고, 성공하면 최신 결과의 건수만 넣는다. 첫 페이지 실패는 오류 안내(role=alert)가 따로 읽히므로 비워 둔다.
 * 다음 페이지 실패 때는 이미 불러온 목록이 그대로이므로 그 건수를 유지한다(같은 글자는 다시 읽히지 않는다).
 */
const announce = ref('')

/**
 * P7-5B 등록·상세 대화상자. 목록 위 안내(pageNotice, role=status)는 등록·삭제 결과를 알리고, 조회 조건을 바꾸면 비운다.
 * 대화상자가 닫히면 포커스를 [거래 등록] 또는 연 거래 행으로 돌려주고, 행이 없어졌으면(삭제 등) 목록 제목으로 보낸다.
 */
const createOpen = ref(false)
const detailId = ref<number | null>(null)
const registerButton = ref<InstanceType<typeof BaseButton> | null>(null)
const listTitle = ref<HTMLElement | null>(null)
const pageNotice = ref<{ title: string; detail: string | null; warning: string | null } | null>(null)
let detailRemoved = false
/** 상세를 연 행 id(닫힌 뒤 포커스를 돌려줄 때 쓴다. detailId는 닫으면서 먼저 비워진다). */
let detailOpenedId: number | null = null
/** 대화상자를 연 날(KST). 입력 기본값과 미래 날짜 검사에 쓴다. */
const dialogToday = ref(kstToday())

const categories = ref<CategoryItem[]>([])
const categoriesFailed = ref(false)
const categoriesLoading = ref(false)
const limit = useRetryAfter()

let seq = 0
let controller: AbortController | null = null
let loadingTimer: ReturnType<typeof setTimeout> | undefined
let disposed = false

const isCustom = computed(() => period.value === 'CUSTOM')
const filtered = computed(() => hasActiveFilter(typeTab.value, applied.value))
const advancedApplied = computed(() => advancedCount(applied.value))
const draftDirty = computed(() => JSON.stringify(normalizeAdvanced(draft.value)) !== JSON.stringify(normalizeAdvanced(applied.value)))
/** A2: 서버가 준 Retry-After 동안은 요청을 만드는 조작을 막는다. */
const waiting = computed(() => limit.active.value)
/** 카테고리 목록에 없는 값으로 걸러 볼 때도 고른 값이 선택 상자에 보이게 한다. */
const unlistedCategory = computed(() => (draft.value.category !== '' && !categories.value.some((c) => c.code === draft.value.category) ? draft.value.category : null))
const expenseTypeEnabled = computed(() => expenseTypeUsable(typeTab.value))

/** KPI에 쓸 S1: 기본 기간은 이번 요청에서 받은 응답, 직접 선택은 기간이 정확히 같은 기존 응답만. */
const kpi = computed<SpendingSummary | null>(() => {
  if (!range.value) return null
  if (!isCustom.value) return summary.value
  return matchSummary(summaries.value.values(), range.value)
})

const summaryFailure = computed(() => (failure.value?.stage === 'summary' ? failure.value : null))
const summaryWait = computed(() => (wait.value?.stage === 'summary' ? wait.value : null))
const listFailure = computed(() => (failure.value?.stage === 'list' ? failure.value : null))
const listWait = computed(() => (wait.value?.stage === 'list' ? wait.value : null))
const moreFailure = computed(() => (failure.value?.stage === 'more' ? failure.value : null))
const moreWait = computed(() => (wait.value?.stage === 'more' ? wait.value : null))

/** A4: 받은 합계는 목록 상태와 관계없이 보인다. 합계 실패·대기는 KPI 자리에서 안내한다(A5). */
const showKpiArea = computed(() => summaryFailure.value !== null || summaryWait.value !== null || (range.value !== null && (kpi.value !== null || isCustom.value)))

const countState = computed<'more' | 'complete' | 'uncertain'>(() => (hasNext.value ? 'more' : dedupedAny.value ? 'uncertain' : 'complete'))

/**
 * D1: S1 analysisPending = true(분류·이상 판정 진행 중)이고, 지금 목록에 분석으로 바뀔 수 있는 표시(지출 거래의 이상 지출 표시)나
 * 결과(지출 유형·이상 지출 필터)가 있을 때만. 수입·지출·차이 KPI는 분석과 무관하므로 KPI 자리에는 두지 않는다.
 * 이 안내를 위해 추가 요청·폴링을 하지 않는다(직접 선택에서 같은 기간 S1이 없으면 알 수 없으므로 표시하지 않음).
 */
const showAnalysisNote = computed(() => {
  if (phase.value !== 'ready' || !range.value || kpi.value?.analysisPending !== true) return false
  const analysisFilter = (applied.value.expenseType !== '' && expenseTypeEnabled.value) || applied.value.isAnomaly !== ''
  return analysisFilter || items.value.some((t) => t.txType === 'EXPENSE')
})

// (B13) 세 KPI 값 중 가장 긴 문자열로 글자 크기 비율을 정한다(세 값은 같은 크기).
const kpiFit = computed(() => {
  const k = kpi.value
  if (!k) return KPI_FIT_BASE
  return kpiFitRatio([formatWon(k.incomeTotal), formatWon(k.totalSpent), formatWon(k.netAmount, true)])
})

function netTone(v: number): 'income' | 'expense' | 'plain' {
  return v > 0 ? 'income' : v < 0 ? 'expense' : 'plain'
}

function isNarrow(): boolean {
  return typeof window !== 'undefined' && typeof window.matchMedia === 'function' && window.matchMedia(NARROW_QUERY).matches
}

function abortCurrent(): void {
  controller?.abort()
  controller = null
}

function beginLoading(my: number): void {
  phase.value = 'loading'
  showLoading.value = false
  clearTimeout(loadingTimer)
  loadingTimer = setTimeout(() => {
    if (my === seq && phase.value === 'loading') showLoading.value = true
  }, 300)
}

function endLoading(my: number): void {
  if (my !== seq) return
  clearTimeout(loadingTimer)
  showLoading.value = false
}

/** 현재 요청의 실패만 반영한다(호출 전에 순번을 확인한다). 대기 응답이 아니면 대기 상태를 푼다(A3). */
function applyFailure(e: unknown, stage: Stage): boolean {
  const fb = toTxFeedback(e)
  if (fb.kind === 'ignore') return false
  if (fb.kind === 'wait') {
    limit.start(fb.seconds)
    failure.value = null
    wait.value = { stage, title: fb.message, initialSeconds: fb.seconds }
    return true
  }
  limit.clear()
  wait.value = null
  failure.value =
    fb.kind === 'maintenance'
      ? { stage, maintenance: true, message: fb.message, traceId: null }
      : { stage, maintenance: false, message: fb.message, traceId: fb.traceId }
  return true
}

/** 첫 페이지부터 다시 조회한다. withSummary면 기본 기간의 S1을 먼저 받아 목록 기간으로 쓴다. */
async function reload(withSummary: boolean, opts: { collapseFilters?: boolean; refocusToggle?: boolean; keepNotice?: boolean; hold?: FocusHold | null } = {}): Promise<void> {
  const my = ++seq
  if (!opts.keepNotice) pageNotice.value = null
  abortCurrent()
  const ctl = new AbortController()
  controller = ctl
  items.value = []
  nextCursor.value = null
  hasNext.value = false
  dedupedAny.value = false
  moreLoading.value = false
  failure.value = null
  wait.value = null
  announce.value = ''
  beginLoading(my)
  let stage: Stage = 'list'
  try {
    if (withSummary && period.value !== 'CUSTOM') {
      stage = 'summary'
      const asked = period.value
      summary.value = null
      range.value = null
      const s = await fetchSpendingSummary(asked, ctl.signal)
      if (disposed || my !== seq) return
      const next = new Map(summaries.value)
      next.set(asked, s)
      summaries.value = next
      summary.value = s
      range.value = { from: s.from, to: s.to }
      stage = 'list'
    }
    if (!range.value) return
    const page = await fetchTransactionPage(toQuery(range.value, typeTab.value, applied.value), null, ctl.signal)
    if (disposed || my !== seq) return
    limit.clear()
    items.value = page.items
    nextCursor.value = page.nextCursor
    hasNext.value = page.hasNext
    phase.value = 'ready'
    announce.value = page.items.length === 0 ? (filtered.value ? T.emptyFilteredTitle : T.emptyTitle) : T.listCount(page.items.length, countState.value)
    if (opts.collapseFilters) void collapseFiltersAfterApply(opts.refocusToggle === true)
  } catch (e) {
    if (disposed || my !== seq) return
    if (applyFailure(e, stage)) {
      phase.value = 'error'
      void focusFailure(my, opts.hold ?? null, () => (stage === 'summary' ? kpiState.value : listState.value))
      if (opts.collapseFilters) void focusAfterApplyFailure(my, opts.refocusToggle === true)
    }
  } finally {
    endLoading(my)
  }
}

/** 안내·버튼이 모바일 상단 고정 헤더·하단 메뉴(scroll-margin으로 지정)에 가려졌을 때만 최소한으로 스크롤한다. */
function ensureVisible(el: HTMLElement): void {
  if (typeof el.scrollIntoView !== 'function') return
  const r = el.getBoundingClientRect()
  const s = getComputedStyle(el)
  const top = parseFloat(s.scrollMarginTop) || 0
  const bottom = parseFloat(s.scrollMarginBottom) || 0
  if (r.top >= top && r.bottom <= window.innerHeight - bottom) return
  el.scrollIntoView({ block: 'nearest' })
}

/**
 * A1(2026-12-23 승인): 조회를 시작할 때 포커스를 둔 자리. moved는 누른 버튼이 곧 사라지거나 비활성이 되어 이 자리로 옮겼다는 뜻이다.
 * 응답이 왔을 때도 포커스가 여기 있을 때만 옮기므로, 기다리는 사이 사용자가 옮긴 포커스는 가져오지 않는다.
 */
interface FocusHold {
  el: HTMLElement
  moved: boolean
}

/** 이 화면 안에서 조작했을 때만 자리를 기록한다. anchor를 주면 누른 버튼이 없어지기 전에 그 자리로 먼저 옮긴다. */
function holdFocus(anchor?: HTMLElement | null): FocusHold | null {
  const active = document.activeElement
  if (!(active instanceof HTMLElement) || !root.value?.contains(active)) return null
  if (!anchor) return { el: active, moved: false }
  anchor.focus({ preventScroll: true })
  void nextTick(() => {
    if (!disposed && document.activeElement === anchor) ensureVisible(anchor)
  })
  return { el: anchor, moved: true }
}

/** 누른 버튼이 사라졌거나 비활성이 되어 포커스를 잃었는지. */
function focusLost(): boolean {
  const active = document.activeElement
  return !active || active === document.body || active.matches(':disabled')
}

/** 실패 안내의 사용할 수 있는 버튼, 없으면(대기 중) 안내 영역으로 옮긴다. */
function focusNotice(box: HTMLElement | null): void {
  const target = box?.querySelector<HTMLButtonElement>('button:not(:disabled)') ?? box
  if (!target) return
  target.focus({ preventScroll: true })
  ensureVisible(target)
}

/** 실패를 그린 뒤 이어서 조작할 자리로 옮긴다. 그대로 쓸 수 있는 버튼(기간·유형 등)에 있으면 옮기지 않는다. */
async function focusFailure(my: number, hold: FocusHold | null, box: () => HTMLElement | null): Promise<void> {
  if (!hold || document.activeElement !== hold.el) return
  const seen = onScreen(hold.el)
  await nextTick()
  if (disposed || my !== seq) return
  const target = box()
  if (hold.moved || focusLost()) focusNotice(target)
  // 누른 버튼이 실패 안내 안에 그대로 남아 있으면([더 보기]) 안내 글이 버튼을 밀어 하단 메뉴에 가리므로, 보고 있던 때만 다시 보이게 한다.
  else if (seen && target && document.activeElement === hold.el && target.contains(hold.el)) ensureVisible(target)
}

/** 화면에 일부라도 보이는지. 기다리는 사이 사용자가 스크롤로 벗어났으면 되돌리지 않기 위해 확인한다. */
function onScreen(el: HTMLElement): boolean {
  const r = el.getBoundingClientRect()
  return r.bottom > 0 && r.top < window.innerHeight
}

/** 지금 선택된 기간 버튼. 합계를 다시 받는 동안과 성공한 뒤에도 그대로 남는다. */
function selectedPeriod(): HTMLElement | null {
  return root.value?.querySelector<HTMLElement>('.tx-bar [aria-pressed="true"]') ?? null
}

/**
 * B7 실패: 모바일에서 필터 적용이 실패하면 패널·입력은 그대로 두고, 적용할 때 포커스가 패널 안에 있었고
 * 실패를 그린 뒤 포커스가 body로 빠져 있을 때만 [다시 시도](사용할 수 있을 때) 또는 실패 안내 영역으로 옮긴다.
 * 비활성된 [필터 적용]으로는 옮기지 않는다. 오래된 응답·계정 전환(순번 변경)·화면 이탈 뒤에는 옮기지 않는다.
 */
async function focusAfterApplyFailure(my: number, hadFocus: boolean): Promise<void> {
  if (!hadFocus || !isNarrow()) return
  await nextTick()
  if (disposed || my !== seq) return
  const active = document.activeElement
  if (active && active !== document.body) return
  focusNotice(listState.value)
}

/** 포커스가 필터 패널 안에 있는지. */
function focusInFilterPanel(): boolean {
  const active = typeof document !== 'undefined' ? document.activeElement : null
  return !!active && !!filterPanel.value?.contains(active)
}

/**
 * B7: 모바일에서 필터 적용이 성공하면 패널을 접고, 적용할 때 포커스가 패널 안에 있었으면 [필터] 버튼으로 돌려준다.
 * 적용 직후 [필터 적용]이 비활성이 되면서 브라우저가 포커스를 body로 보내므로, 포커스 위치는 제출할 때 기록한다.
 * 응답을 기다리는 사이 사용자가 다른 곳으로 포커스를 옮겼으면 가져오지 않는다.
 */
async function collapseFiltersAfterApply(refocus: boolean): Promise<void> {
  if (!isNarrow() || !filtersOpen.value) return
  const active = typeof document !== 'undefined' ? document.activeElement : null
  const focusLost = !active || active === document.body
  const take = refocus && (focusLost || focusInFilterPanel())
  filtersOpen.value = false
  await nextTick()
  if (take) filterToggle.value?.focus()
}

async function loadMore(): Promise<void> {
  if (moreLoading.value || !hasNext.value || !nextCursor.value || !range.value || phase.value !== 'ready' || waiting.value) return
  const my = seq
  const ctl = new AbortController()
  controller = ctl
  // A1: 요청 중에도 버튼을 비활성으로 만들지 않아(aria-disabled) 포커스가 그대로 남는다.
  const hold = moreBox.value?.contains(document.activeElement) ? holdFocus() : null
  const count = items.value.length
  moreLoading.value = true
  failure.value = null
  wait.value = null
  try {
    const page = await fetchTransactionPage(toQuery(range.value, typeTab.value, applied.value), nextCursor.value, ctl.signal)
    if (disposed || my !== seq) return
    limit.clear()
    const seen = new Set(items.value.map((t) => t.id))
    const added = page.items.filter((t) => !seen.has(t.id))
    if (added.length < page.items.length) dedupedAny.value = true
    items.value = [...items.value, ...added]
    nextCursor.value = page.nextCursor
    hasNext.value = page.hasNext
    announce.value = T.listCount(items.value.length, countState.value)
    if (!page.hasNext) void focusAfterLastPage(my, hold, count)
  } catch (e) {
    if (disposed || my !== seq) return
    if (applyFailure(e, 'more')) void focusFailure(my, hold, () => moreBox.value)
  } finally {
    if (my === seq) moreLoading.value = false
  }
}

/** A1: 마지막 쪽을 받으면 [더 보기]가 사라진다. 새로 나온 첫 거래(없으면 마지막 거래)로 이어 간다. */
async function focusAfterLastPage(my: number, hold: FocusHold | null, count: number): Promise<void> {
  if (!hold || document.activeElement !== hold.el) return
  await nextTick()
  if (disposed || my !== seq) return
  const next = items.value[count] ?? items.value[items.value.length - 1]
  const target = (next && document.getElementById(`tx-open-${next.id}`)) ?? listTitle.value
  if (!target) return
  target.focus({ preventScroll: true })
  ensureVisible(target)
}

function retry(): void {
  if (waiting.value) return
  const withSummary = !isCustom.value && summary.value === null
  void reload(withSummary, { hold: holdFocus(withSummary ? selectedPeriod() : listTitle.value) })
}

function queryKey(): string {
  return JSON.stringify([route.query.period, route.query.type, route.query.category])
}

/** 화면에서 조건을 바꾸면 주소에 남은 처음 조건을 지운다. 기록을 새로 쌓지 않는다. */
function clearEntry(): void {
  if (route.path !== ownPath || Object.keys(route.query).length === 0) return
  seenQuery = JSON.stringify([undefined, undefined, undefined])
  void router.replace({ path: ownPath })
}

/** 같은 화면에서 주소만 바뀜(뒤로·앞으로 가기, 메뉴의 거래 내역): 그 주소의 조건으로 처음부터 다시 받는다. */
watch(
  () => route.fullPath,
  () => {
    if (route.path !== ownPath || queryKey() === seenQuery) return
    seenQuery = queryKey()
    const next = entryFromQuery(route.query)
    period.value = next.period
    typeTab.value = next.type
    applied.value = { ...emptyAdvanced(), category: next.category }
    draft.value = { ...applied.value }
    customError.value = null
    if (!waiting.value) return void reload(true)
    // 서버가 정한 재요청 제한 중에는 보내지 않고, 끝난 뒤 [다시 시도]로 새 조건을 받게 한다.
    abortCurrent()
    seq += 1
    endLoading(seq)
    summary.value = null
    range.value = null
    items.value = []
    nextCursor.value = null
    hasNext.value = false
    failure.value = null
    moreLoading.value = false
    announce.value = ''
    if (wait.value) wait.value = { ...wait.value, stage: 'summary' }
    phase.value = 'error'
  },
)

function choosePeriod(next: PeriodChoice): void {
  if (next === period.value || waiting.value) return
  clearEntry()
  period.value = next
  customError.value = null
  if (next === 'CUSTOM') {
    // 직접 선택은 [조회]를 눌러야 요청한다. 직전 기간을 입력란 초기값으로 둔다.
    abortCurrent()
    seq += 1
    endLoading(seq)
    if (range.value) {
      customFrom.value = range.value.from
      customTo.value = range.value.to
    }
    range.value = null
    summary.value = null
    items.value = []
    hasNext.value = false
    nextCursor.value = null
    failure.value = null
    wait.value = null
    announce.value = ''
    pageNotice.value = null
    phase.value = 'ready'
    return
  }
  void reload(true, { hold: holdFocus() })
}

function applyCustom(): void {
  if (waiting.value) return
  const err = validateRange(customFrom.value, customTo.value)
  customError.value = err
  if (err) return
  range.value = { from: customFrom.value, to: customTo.value }
  summary.value = null
  void reload(false, { hold: holdFocus() })
}

function onMonthPick(): void {
  const r = monthRange(customMonth.value)
  if (!r) return
  customFrom.value = r.from
  customTo.value = r.to
  customError.value = null
}

function chooseType(next: TypeTab): void {
  if (next === typeTab.value || waiting.value) return
  clearEntry()
  typeTab.value = next
  // B4: 수입 탭에는 지출 유형이 없다. 남겨 두면 결과가 항상 비므로 적용값과 초안에서 함께 비운다.
  if (!expenseTypeUsable(next)) {
    applied.value = { ...applied.value, expenseType: '' }
    draft.value = { ...draft.value, expenseType: '' }
  }
  if (range.value) void reload(false, { hold: holdFocus() })
}

function applyFilters(): void {
  if (waiting.value) return
  clearEntry()
  applied.value = normalizeAdvanced(draft.value)
  draft.value = { ...applied.value }
  if (!range.value) return
  const refocusToggle = focusInFilterPanel()
  // A1: PC에서는 적용과 함께 비활성이 되는 [필터 적용] 대신 [필터]에 포커스를 둔다. 모바일은 B7 정책(응답 뒤에 옮김)을 그대로 쓴다.
  const onSubmit = document.activeElement?.matches('button[type="submit"]') === true
  const hold = isNarrow() ? null : holdFocus(refocusToggle && onSubmit ? filterToggle.value : null)
  void reload(false, { collapseFilters: true, refocusToggle, hold })
}

function resetFilters(): void {
  const wasApplied = advancedCount(applied.value) > 0
  // 적용된 필터가 있으면 다시 조회해야 하므로 대기 중에는 막는다. 초안만 비우는 것은 요청이 없어 막지 않는다.
  if (wasApplied && waiting.value) return
  if (wasApplied) clearEntry()
  draft.value = emptyAdvanced()
  applied.value = emptyAdvanced()
  if (wasApplied && range.value) void reload(false, { hold: holdFocus() })
}

async function loadCategories(): Promise<void> {
  if (waiting.value || categoriesLoading.value) return
  // A1: 다시 받는 동안 안내와 [다시 시도]를 그대로 두어 포커스를 잃지 않게 한다.
  categoriesLoading.value = true
  try {
    const list = await fetchCategories()
    if (disposed) return
    const held = categoryHelp.value?.contains(document.activeElement) === true
    categories.value = list
    categoriesFailed.value = false
    if (held) {
      await nextTick()
      if (!disposed && focusLost()) categorySelect.value?.focus({ preventScroll: true })
    }
  } catch {
    if (!disposed) categoriesFailed.value = true
  } finally {
    categoriesLoading.value = false
  }
}

// ── P7-5B 등록·상세 ──
function openCreate(): void {
  if (createOpen.value || detailId.value !== null) return
  pageNotice.value = null
  dialogToday.value = kstToday()
  createOpen.value = true
}

function registerElement(): HTMLElement | null {
  return (registerButton.value?.$el as HTMLElement | undefined) ?? null
}

/** 쓰기 뒤: 이전에 받은 기간 합계는 모두 낡았으므로 버리고 1쪽부터 다시 받는다(직접 선택 기간은 조회한 기간만). */
function reloadAfterWrite(): void {
  summaries.value = new Map()
  if (!isCustom.value) void reload(true, { keepNotice: true })
  else if (range.value) void reload(false, { keepNotice: true })
}

function onCreated(result: CreatedTransaction): void {
  createOpen.value = false
  const others = result.possibleDuplicates.filter((id) => id !== result.item.id).length
  pageNotice.value = { title: E.createdTitle, detail: E.createdDetail, warning: others > 0 ? E.createdDuplicate(others) : null }
  reloadAfterWrite()
}

function openDetail(t: TransactionItem): void {
  if (createOpen.value || detailId.value !== null) return
  pageNotice.value = null
  detailRemoved = false
  detailOpenedId = t.id
  dialogToday.value = kstToday()
  detailId.value = t.id
}

function detailReturnTarget(): HTMLElement | null {
  const id = detailOpenedId
  if (!detailRemoved && id !== null) {
    const row = document.getElementById(`tx-open-${id}`)
    if (row) return row
  }
  return listTitle.value
}

function onDetailChanged(kind: DetailChange): void {
  if (kind === 'deleted') {
    detailRemoved = true
    pageNotice.value = { title: E.deletedTitle, detail: E.deletedDetail, warning: null }
    detailId.value = null
  } else if (kind === 'missing') detailRemoved = true
  reloadAfterWrite()
}

function onRowClick(t: TransactionItem, e: MouseEvent): void {
  // 글자를 드래그해 선택한 경우는 열지 않는다(복사 가능하게).
  const sel = window.getSelection?.()
  if (sel && !sel.isCollapsed && e.target instanceof Node && sel.containsNode(e.target, true)) return
  openDetail(t)
}

function resetAll(): void {
  createOpen.value = false
  detailId.value = null
  pageNotice.value = null
  abortCurrent()
  seq += 1
  clearTimeout(loadingTimer)
  summaries.value = new Map()
  summary.value = null
  range.value = null
  items.value = []
  nextCursor.value = null
  hasNext.value = false
  dedupedAny.value = false
  moreLoading.value = false
  failure.value = null
  wait.value = null
  limit.clear()
  period.value = 'THIS_MONTH'
  typeTab.value = 'ALL'
  applied.value = emptyAdvanced()
  draft.value = emptyAdvanced()
  filtersOpen.value = false
  customFrom.value = ''
  customTo.value = ''
  customMonth.value = ''
  customError.value = null
  announce.value = ''
  phase.value = 'loading'
}

const offSession = onSessionEnd(resetAll)

onMounted(() => {
  void loadCategories()
  void reload(true)
})

onBeforeUnmount(() => {
  disposed = true
  offSession()
  abortCurrent()
  clearTimeout(loadingTimer)
})

const today = kstToday()
</script>

<template>
  <div ref="root" class="tx-page">
    <div class="tx-bar">
      <div class="tx-pills" role="group" :aria-label="T.periodGroup">
        <button
          v-for="opt in PERIOD_OPTIONS"
          :key="opt.value"
          type="button"
          class="tx-pill"
          :class="{ 'tx-pill--on': period === opt.value }"
          :aria-pressed="period === opt.value ? 'true' : 'false'"
          :disabled="waiting"
          @click="choosePeriod(opt.value)"
        >
          {{ opt.label }}
        </button>
      </div>
      <p v-if="range && !isCustom" class="tx-range num">
        <span class="visually-hidden">{{ T.periodPrefix }}</span>{{ rangeLabel(range) }}
      </p>
    </div>

    <form v-if="isCustom" class="tx-custom" novalidate :aria-label="T.periodGroup" @submit.prevent="applyCustom">
      <div class="tx-field">
        <label class="tx-field__label" :for="`${uid}-month`">{{ T.customMonth }}</label>
        <input
          :id="`${uid}-month`"
          v-model="customMonth"
          class="tx-field__input num"
          type="month"
          :max="today.slice(0, 7)"
          :aria-describedby="`${uid}-month-help`"
          @change="onMonthPick"
        />
        <p :id="`${uid}-month-help`" class="tx-field__help">{{ T.customMonthHelp }}</p>
      </div>
      <div class="tx-field">
        <label class="tx-field__label" :for="`${uid}-from`">{{ T.customFrom }}</label>
        <input
          :id="`${uid}-from`"
          v-model="customFrom"
          class="tx-field__input num"
          :class="{ 'tx-field__input--error': customError === 'fromRequired' || customError === 'fromInvalid' || customError === 'order' }"
          type="date"
          :aria-invalid="customError && customError !== 'toRequired' && customError !== 'toInvalid' ? 'true' : undefined"
          :aria-describedby="customError ? customErrorId : undefined"
          @input="customError = null"
        />
      </div>
      <div class="tx-field">
        <label class="tx-field__label" :for="`${uid}-to`">{{ T.customTo }}</label>
        <input
          :id="`${uid}-to`"
          v-model="customTo"
          class="tx-field__input num"
          :class="{ 'tx-field__input--error': customError === 'toRequired' || customError === 'toInvalid' || customError === 'order' }"
          type="date"
          :aria-invalid="customError === 'toRequired' || customError === 'toInvalid' || customError === 'order' ? 'true' : undefined"
          :aria-describedby="customError ? customErrorId : undefined"
          @input="customError = null"
        />
      </div>
      <div class="tx-custom__actions">
        <BaseButton type="submit" variant="secondary" :disabled="waiting">{{ T.customApply }}</BaseButton>
      </div>
      <p v-if="customError" :id="customErrorId" class="tx-custom__error" role="alert">{{ T.rangeErrors[customError] }}</p>
    </form>

    <section v-if="showKpiArea" class="tx-kpi" :aria-label="T.kpiRegion">
      <div v-if="summaryWait" ref="kpiState" class="tx-kpi__state" tabindex="-1" role="group" :aria-label="T.kpiRegion">
        <RetryAfterNotice
          :title="summaryWait.title"
          :detail="T.summaryFailedDetail"
          :remaining="limit.remaining.value"
          :initial-seconds="summaryWait.initialSeconds"
        />
        <div><BaseButton variant="secondary" :disabled="waiting" @click="retry">{{ T.retry }}</BaseButton></div>
      </div>
      <div v-else-if="summaryFailure" ref="kpiState" class="tx-kpi__state" tabindex="-1" role="group" :aria-label="T.kpiRegion">
        <StatusMessage
          :title="T.summaryFailed"
          :detail="summaryFailure.maintenance ? summaryFailure.message : T.summaryFailedDetail"
          tone="danger"
          live="assertive"
        />
        <RouterLink v-if="summaryFailure.maintenance" to="/maintenance" class="tx-link">{{ T.maintenanceLink }}</RouterLink>
        <p v-if="summaryFailure.traceId" class="tx-trace num">{{ T.traceId(summaryFailure.traceId) }}</p>
        <div><BaseButton variant="secondary" :disabled="waiting" @click="retry">{{ T.retry }}</BaseButton></div>
      </div>
      <template v-else-if="kpi">
        <dl class="tx-metric" :style="{ '--kpi-fit': String(kpiFit) }">
          <div class="tx-metric__cell">
            <dt class="tx-metric__label">{{ T.kpiIncome }}</dt>
            <dd class="tx-metric__value"><KpiAmount :amount="kpi.incomeTotal" /></dd>
          </div>
          <div class="tx-metric__cell">
            <dt class="tx-metric__label">{{ T.kpiSpent }}</dt>
            <dd class="tx-metric__value"><KpiAmount :amount="kpi.totalSpent" /></dd>
          </div>
          <div class="tx-metric__cell">
            <dt class="tx-metric__label">{{ T.kpiNet }}</dt>
            <dd class="tx-metric__value"><KpiAmount :amount="kpi.netAmount" :tone="netTone(kpi.netAmount)" :show-plus="true" /></dd>
          </div>
        </dl>
        <p v-if="filtered" class="tx-kpi__note">
          <strong class="tx-kpi__tag">{{ T.kpiFilterTag }}</strong> · {{ T.kpiFilterNote }}
        </p>
      </template>
      <p v-else-if="isCustom" class="tx-kpi__custom">{{ T.kpiCustomOnly }}</p>
    </section>

    <div class="tx-tools">
      <div class="tx-pills" role="group" :aria-label="T.typeGroup">
        <button
          v-for="opt in TYPE_TABS"
          :key="opt.value"
          type="button"
          class="tx-pill"
          :class="{ 'tx-pill--on': typeTab === opt.value }"
          :aria-pressed="typeTab === opt.value ? 'true' : 'false'"
          :disabled="waiting"
          @click="chooseType(opt.value)"
        >
          {{ opt.label }}
        </button>
      </div>
      <button
        ref="filterToggle"
        type="button"
        class="tx-filter-toggle"
        :aria-expanded="filtersOpen ? 'true' : 'false'"
        :aria-controls="filterPanelId"
        @click="filtersOpen = !filtersOpen"
      >
        {{ T.filterToggle }}<span v-if="advancedApplied > 0" class="tx-filter-toggle__count num">&nbsp;{{ advancedApplied }}</span>
        <span v-if="advancedApplied > 0" class="visually-hidden">개 적용됨</span>
        <span class="tx-filter-toggle__chev" aria-hidden="true">{{ filtersOpen ? '▴' : '▾' }}</span>
      </button>
      <div class="tx-entry">
        <RouterLink to="/transactions/import" class="tx-import">{{ E.importLink }}</RouterLink>
        <BaseButton ref="registerButton" class="tx-register" @click="openCreate">{{ E.registerButton }}</BaseButton>
      </div>
    </div>

    <form
      v-show="filtersOpen"
      :id="filterPanelId"
      ref="filterPanel"
      class="tx-filters"
      novalidate
      :aria-label="T.filterToggle"
      @submit.prevent="applyFilters"
    >
      <div class="tx-field">
        <label class="tx-field__label" :for="`${uid}-etype`">{{ T.filterExpenseType }}</label>
        <select
          :id="`${uid}-etype`"
          v-model="draft.expenseType"
          class="tx-field__input tx-field__select"
          :disabled="!expenseTypeEnabled"
          :aria-describedby="expenseTypeEnabled ? undefined : expenseHelpId"
        >
          <option value="">{{ T.filterAll }}</option>
          <option value="FIXED">{{ T.expenseTypes.FIXED }}</option>
          <option value="VARIABLE">{{ T.expenseTypes.VARIABLE }}</option>
          <option value="UNCLASSIFIED">{{ T.expenseTypes.UNCLASSIFIED }}</option>
        </select>
        <p v-if="!expenseTypeEnabled" :id="expenseHelpId" class="tx-field__help">{{ T.filterExpenseTypeIncome }}</p>
      </div>
      <div class="tx-field">
        <label class="tx-field__label" :for="`${uid}-cat`">{{ T.filterCategory }}</label>
        <select
          :id="`${uid}-cat`"
          ref="categorySelect"
          v-model="draft.category"
          class="tx-field__input tx-field__select"
          :disabled="categoriesFailed && categories.length === 0"
          :aria-describedby="categoriesFailed ? `${uid}-cat-error` : undefined"
        >
          <option value="">{{ T.filterAll }}</option>
          <option v-if="unlistedCategory" :value="unlistedCategory">{{ unlistedCategory }}</option>
          <option v-for="c in categories" :key="c.code" :value="c.code">{{ c.displayName || c.code }}</option>
        </select>
        <div v-if="categoriesFailed" ref="categoryHelp" class="tx-field__failed">
          <p :id="`${uid}-cat-error`" class="tx-field__help">{{ T.categoriesUnavailable }}</p>
          <BaseButton variant="link" :disabled="waiting" :aria-label="categoriesLoading ? undefined : `${T.retry}, ${T.categoriesUnavailable}`" :aria-disabled="categoriesLoading ? 'true' : undefined" @click="loadCategories">
            {{ categoriesLoading ? T.moreLoading : T.retry }}
          </BaseButton>
        </div>
      </div>
      <div class="tx-field">
        <label class="tx-field__label" :for="`${uid}-anom`">{{ T.filterAnomaly }}</label>
        <select :id="`${uid}-anom`" v-model="draft.isAnomaly" class="tx-field__input tx-field__select">
          <option value="">{{ T.filterAll }}</option>
          <option value="true">{{ T.anomalyOnly }}</option>
          <option value="false">{{ T.anomalyNone }}</option>
        </select>
      </div>
      <div class="tx-field">
        <label class="tx-field__label" :for="`${uid}-q`">{{ T.filterSearch }}</label>
        <input
          :id="`${uid}-q`"
          v-model="draft.q"
          class="tx-field__input"
          type="search"
          maxlength="100"
          autocomplete="off"
          :aria-describedby="`${uid}-q-help`"
        />
        <p :id="`${uid}-q-help`" class="tx-field__help">{{ T.filterSearchHelp }}</p>
      </div>
      <div class="tx-filters__foot">
        <label class="tx-check">
          <input v-model="draft.includeExcluded" type="checkbox" />
          <span>{{ T.filterIncludeExcluded }}</span>
        </label>
        <div class="tx-filters__actions">
          <BaseButton variant="secondary" :disabled="waiting && advancedApplied > 0" @click="resetFilters">{{ T.filterReset }}</BaseButton>
          <BaseButton type="submit" :disabled="!draftDirty || waiting">{{ T.filterApply }}</BaseButton>
        </div>
      </div>
    </form>

    <div class="tx-notice" role="status">
      <div v-if="pageNotice" class="tx-notice__box">
        <p class="tx-notice__title">{{ pageNotice.title }}</p>
        <p v-if="pageNotice.detail" class="tx-notice__detail">{{ pageNotice.detail }}</p>
        <p v-if="pageNotice.warning" class="tx-notice__warning">{{ pageNotice.warning }}</p>
      </div>
    </div>

    <section class="card tx-list" aria-labelledby="tx-list-title" :aria-busy="phase === 'loading' ? 'true' : 'false'">
      <div class="tx-list__head">
        <h2 id="tx-list-title" ref="listTitle" class="tx-list__title" tabindex="-1">{{ T.listTitle }}</h2>
        <p v-if="phase === 'ready' && items.length > 0" class="tx-list__count num">{{ T.listCount(items.length, countState) }}</p>
      </div>
      <p class="visually-hidden" role="status">{{ announce }}</p>
      <p v-if="showAnalysisNote" class="tx-list__note">{{ T.analysisPendingNote }}</p>

      <p v-if="phase === 'loading' && showLoading" class="tx-list__state tx-list__loading">{{ T.loading }}</p>

      <!-- 합계(S1) 실패·대기: 안내와 [다시 시도]는 KPI 자리에 하나만 둔다. 목록은 그 기간을 기다린다(D8). -->
      <p v-else-if="phase === 'error' && (summaryFailure || summaryWait)" class="tx-list__state tx-list__loading">{{ T.listAwaitSummary }}</p>

      <div
        v-else-if="phase === 'error'"
        ref="listState"
        class="tx-list__state tx-list__failure"
        tabindex="-1"
        role="group"
        aria-labelledby="tx-list-title"
      >
        <RetryAfterNotice
          v-if="listWait"
          :title="listWait.title"
          :remaining="limit.remaining.value"
          :initial-seconds="listWait.initialSeconds"
        />
        <template v-else-if="listFailure">
          <StatusMessage :title="T.loadFailed" :detail="listFailure.message" tone="danger" live="assertive" />
          <RouterLink v-if="listFailure.maintenance" to="/maintenance" class="tx-link">{{ T.maintenanceLink }}</RouterLink>
          <p v-if="listFailure.traceId" class="tx-trace num">{{ T.traceId(listFailure.traceId) }}</p>
        </template>
        <div><BaseButton variant="secondary" :disabled="waiting" @click="retry">{{ T.retry }}</BaseButton></div>
      </div>

      <p v-else-if="phase === 'ready' && !range" class="tx-list__state tx-list__loading">{{ T.customPrompt }}</p>

      <template v-else-if="phase === 'ready' && range">
        <StatusMessage
          v-if="items.length === 0"
          class="tx-list__state"
          :title="filtered ? T.emptyFilteredTitle : T.emptyTitle"
          :detail="filtered ? T.emptyFilteredDetail : T.emptyDetail"
        />
        <div v-else class="tx-table" role="table" :aria-label="T.listTitle" :aria-rowcount="items.length + 1">
          <div class="tx-row tx-row--head" role="row">
            <span role="columnheader" class="tx-date">{{ T.colDate }}</span>
            <span role="columnheader" class="tx-cat">{{ T.colCategory }}</span>
            <span role="columnheader" class="tx-name">{{ T.colDescription }}</span>
            <span role="columnheader" class="tx-type">{{ T.colType }}</span>
            <span role="columnheader" class="tx-amount">{{ T.colAmount }}</span>
          </div>
          <div v-for="t in items" :key="t.id" class="tx-row tx-row--open" role="row" @click="onRowClick(t, $event)">
            <span role="cell" class="tx-date num">{{ rowDate(t.transactedOn) }}<span v-if="typeLabel(t)" class="tx-date__type"> · {{ typeLabel(t) }}</span></span>
            <span role="cell" class="tx-cat">{{ categoryLabel(t.category, categories) }}</span>
            <span role="cell" class="tx-name">
              <button :id="`tx-open-${t.id}`" type="button" class="tx-name__open">
                <span class="tx-name__text">{{ t.description }}</span><span class="visually-hidden">&nbsp;{{ E.openDetail }}</span>
              </button>
              <span v-if="rowTags(t).length > 0 || t.isAnomaly" class="tx-name__meta">
                <span v-if="t.isAnomaly" class="tx-name__anomaly">{{ T.anomalyTag }}</span>
                <span v-for="tag in rowTags(t)" :key="tag">{{ tag }}</span>
              </span>
            </span>
            <span role="cell" class="tx-type">{{ typeLabel(t) }}</span>
            <span role="cell" class="tx-amount">
              <MoneyText :amount="signedAmount(t).value" :tone="amountTone(t)" :show-plus="signedAmount(t).showPlus" />
            </span>
          </div>
        </div>

        <div v-if="hasNext || moreFailure || moreWait" ref="moreBox" class="tx-more" tabindex="-1" role="group" aria-labelledby="tx-list-title">
          <RetryAfterNotice
            v-if="moreWait"
            class="tx-more__wait"
            :title="moreWait.title"
            :remaining="limit.remaining.value"
            :initial-seconds="moreWait.initialSeconds"
          />
          <template v-else-if="moreFailure">
            <div class="tx-more__message" role="alert">
              <p class="tx-more__error">{{ T.moreFailed }}</p>
              <p class="tx-more__detail">{{ moreFailure.message }}</p>
            </div>
            <RouterLink v-if="moreFailure.maintenance" to="/maintenance" class="tx-link">{{ T.maintenanceLink }}</RouterLink>
            <p v-if="moreFailure.traceId" class="tx-trace num">{{ T.traceId(moreFailure.traceId) }}</p>
          </template>
          <BaseButton
            v-if="hasNext"
            variant="secondary"
            :disabled="waiting"
            :aria-disabled="moreLoading ? 'true' : undefined"
            :aria-busy="moreLoading ? 'true' : undefined"
            @click="loadMore"
          >
            {{ moreLoading ? T.moreLoading : moreFailure || moreWait ? T.retry : T.more }}
          </BaseButton>
        </div>
      </template>
    </section>

    <TransactionCreateDialog
      v-if="createOpen"
      :categories="categories"
      :categories-failed="categoriesFailed"
      :categories-loading="categoriesLoading"
      :today="dialogToday"
      :return-focus="registerElement"
      @close="createOpen = false"
      @created="onCreated"
      @retry-categories="loadCategories"
    />
    <TransactionDetailDialog
      v-if="detailId !== null"
      :transaction-id="detailId"
      :categories="categories"
      :categories-failed="categoriesFailed"
      :categories-loading="categoriesLoading"
      :today="dialogToday"
      :return-focus="detailReturnTarget"
      @close="detailId = null"
      @changed="onDetailChanged"
      @retry-categories="loadCategories"
    />
  </div>
</template>

<style scoped>
.tx-page {
  display: grid;
  gap: 18px;
  min-width: 0;
  /* B1: 안내 문장은 어절 단위로 줄을 바꾸고, 칸보다 긴 글자만 나눈다. */
  word-break: keep-all;
  overflow-wrap: break-word;
}

.tx-bar,
.tx-tools {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px 12px;
  flex-wrap: wrap;
  min-width: 0;
}

.tx-bar {
  justify-content: flex-start;
}

.tx-pills {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  min-width: 0;
}

.tx-pill {
  min-height: var(--touch-min);
  padding: 7px 15px;
  border: 1px solid var(--c-line);
  border-radius: 7px;
  background: #fff;
  color: var(--c-body);
  white-space: nowrap;
  cursor: pointer;
}

.tx-pill--on {
  border-color: #d5e4f2;
  background: var(--c-select-bg);
  color: var(--c-select);
  font-weight: var(--fw-semibold);
}

/* [CSV 업로드][거래 등록]은 항상 한 묶음으로 움직인다. 좁아져 다음 줄로 가도 오른쪽 끝에 붙는다. */
.tx-entry {
  display: flex;
  gap: 8px;
  margin-left: auto;
}

.tx-import {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: var(--touch-min);
  padding: 10px 19px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-body);
  font-weight: var(--fw-semibold);
  text-decoration: none;
  white-space: nowrap;
}

.tx-range {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.tx-custom,
.tx-filters {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px 18px;
  align-items: start;
  padding: 18px 20px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  background: #fff;
}

.tx-custom__actions,
.tx-filters__actions {
  display: flex;
  gap: 8px;
}

.tx-custom__actions {
  align-self: end;
}

.tx-custom__actions {
  padding-bottom: 26px;
}

.tx-custom__error {
  grid-column: 1 / -1;
  color: var(--c-danger);
  font-size: var(--fs-sm);
}

/* B3: PC·태블릿은 체크박스(왼쪽)와 [필터 초기화]·[필터 적용](오른쪽)을 한 줄에 둔다. */
.tx-filters__foot {
  display: flex;
  grid-column: 1 / -1;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px 18px;
}

.tx-filters__actions {
  margin-left: auto;
}

.tx-field {
  display: grid;
  gap: 6px;
  min-width: 0;
}

.tx-field__label {
  color: var(--c-ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.tx-field__input {
  width: 100%;
  min-width: 0;
  min-height: var(--touch-min);
  padding: 9px 12px;
  border: 1px solid var(--c-field);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-ink);
}

.tx-field__input--error {
  border-color: var(--c-danger);
}

.tx-field__input:disabled {
  background: var(--c-side);
  color: var(--c-muted);
}

.tx-field__select {
  cursor: pointer;
}

.tx-field__help {
  color: var(--c-muted);
  font-size: var(--fs-xs);
  word-break: keep-all;
  overflow-wrap: anywhere;
}

/* B3: 안내문과 [다시 시도]는 다른 줄에 둔다. */
.tx-field__failed {
  display: grid;
  gap: 4px;
  justify-items: start;
}

.tx-check {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  min-height: var(--touch-min);
  color: var(--c-body);
  cursor: pointer;
}

.tx-check input {
  width: 20px;
  height: 20px;
  margin: 0;
  accent-color: var(--c-brand);
}

.tx-kpi {
  display: grid;
  gap: 8px;
  min-width: 0;
  /* A1·B1: KPI 배치와 글자 크기는 화면 폭이 아니라 실제 KPI 영역 폭(사이드바·여백을 뺀 폭)을 기준으로 한다. */
  container: tx-kpi / inline-size;
}

.tx-kpi__state {
  display: grid;
  gap: 12px;
  padding: 18px 20px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  background: #fff;
}

.tx-metric {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  margin: 0;
  padding: 5px 0;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  background: #fff;
}

.tx-metric__cell {
  min-width: 0;
  padding: 19px 24px;
}

.tx-metric__cell + .tx-metric__cell {
  border-left: 1px solid var(--c-line);
}

.tx-metric__label {
  color: var(--c-body);
  font-size: 15px;
}

.tx-metric__value {
  min-width: 0;
  margin: 4px 0 0;
  /*
   * 세 값은 같은 크기·굵기(B1). 크기 = 칸 안쪽 폭 ÷ 10.6.
   * 12자리 음수("−987,654,321,098원", 약 10.2em)가 칸 안에 한 줄로 들어가는 비율이다.
   * 3열 칸 안쪽 폭 = 영역 폭/3 − 좌우 여백.
   * 최소 20px에서도 들어가지 않는 폭이면 아래 컨테이너 질의가 2열·1열로 배치를 바꾼다.
   */
  font-size: clamp(20px, calc((33.333cqi - 50px) / var(--kpi-fit, 10.6)), 30px);
  font-weight: var(--fw-bold);
  line-height: 1.35;
}

.tx-kpi__note {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  word-break: keep-all;
}

.tx-kpi__tag {
  color: var(--c-body);
  font-weight: var(--fw-semibold);
}

.tx-kpi__custom {
  padding: 18px 24px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  color: var(--c-muted);
  word-break: keep-all;
}

.tx-filter-toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: var(--touch-min);
  padding: 7px 14px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-body);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
  cursor: pointer;
}

.tx-filter-toggle__count {
  color: var(--c-select);
}

.tx-filter-toggle__chev {
  color: var(--c-muted);
  font-size: var(--fs-xs);
}

.tx-list {
  padding: 22px;
  /* B6: 표 열이 들어가지 않는 좁은 목록(태블릿 세로 등)은 실제 목록 폭 기준으로 모바일과 같은 카드 배치를 쓴다. */
  container: tx-list / inline-size;
}

.tx-list__note {
  margin: -6px 0 12px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
  word-break: keep-all;
}

/* 점검 안내 링크: 글자 모양은 그대로 두고 누르는 높이만 44px로 넓힌다. */
.tx-link {
  display: flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-block: -4px;
  scroll-margin-block: calc(var(--mobile-topbar-h) + 8px) calc(var(--bottom-nav-h) + 16px + env(safe-area-inset-bottom));
  justify-self: start;
  font-size: var(--fs-sm);
}

.tx-list__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 17px;
}

.tx-list__title {
  font-size: 21px;
  font-weight: var(--fw-bold);
  letter-spacing: -0.4px;
}

.tx-list__count {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  white-space: nowrap;
}

.tx-list__state {
  display: grid;
  gap: 12px;
  min-height: 120px;
  align-content: start;
}

.tx-list__loading {
  color: var(--c-muted);
}

.tx-trace {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

/*
 * 표 배치 5열: 거래일 | 카테고리 | 거래 내용 | 거래 유형 | 금액.
 * 열 너비는 표가 한 번만 정하고 모든 행(머리글 포함)이 subgrid로 물려받는다. 행마다 따로 계산하면 금액 자릿수에 따라 열 시작 위치가 달라진다.
 * 카테고리 최소 122px = 가장 긴 표시명 "전자제품·소프트웨어"(120.5px) 한 줄. 금액 열은 보이는 금액 중 가장 긴 값의 너비다.
 */
.tx-table {
  display: grid;
  grid-template-columns: 92px minmax(122px, 0.75fr) minmax(110px, 1.6fr) 80px max-content;
  column-gap: clamp(16px, 2cqi, 24px);
  min-width: 0;
  overflow-x: auto;
}

.tx-row {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: subgrid;
  align-items: center;
  padding: 13px 10px;
  border-bottom: 1px solid #edf0f4;
}

.tx-row:last-child {
  border-bottom: 0;
}

.tx-row--head {
  padding: 8px 10px;
  border: 0;
  background: var(--c-side);
  color: var(--c-muted);
  font-size: 13px;
}

.tx-row--head .tx-amount {
  font-weight: var(--fw-regular);
}

.tx-date {
  color: var(--c-muted);
}

.tx-cat {
  min-width: 0;
  color: var(--c-body);
  overflow-wrap: anywhere;
}

.tx-name {
  display: grid;
  gap: 2px;
  min-width: 0;
}

/* P7-5B: 거래 내용이 상세 열기 버튼이다(글자 모양 그대로). 행 어디를 눌러도 열리고, 키보드는 이 버튼으로 연다. */
.tx-row--open {
  cursor: pointer;
}

.tx-row--open:hover {
  background: #f7f9fb;
}

.tx-name__open {
  display: block;
  min-width: 0;
  padding: 0;
  border: 0;
  background: none;
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.tx-name__open:hover .tx-name__text {
  text-decoration: underline;
  text-underline-offset: 3px;
}

.tx-notice:empty {
  display: none;
}

.tx-notice__box {
  display: grid;
  gap: 4px;
  padding: 14px 18px;
  border-radius: var(--radius-card);
  background: var(--c-warn-bg);
}

.tx-notice__title {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.tx-notice__detail {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.tx-notice__warning {
  color: var(--c-warn);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  word-break: keep-all;
}

.tx-list__title:focus {
  outline: none;
}

.tx-list__title:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
}

.tx-name__text {
  color: var(--c-ink);
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.tx-name__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 0 10px;
  color: var(--c-muted);
  font-size: var(--fs-xs);
}

.tx-name__anomaly {
  color: var(--c-excess);
  font-weight: var(--fw-semibold);
}

.tx-amount {
  text-align: right;
  font-weight: 650;
}

/* 표 배치의 거래 유형 열. 배지·색 없이 보조 글자. 취소 거래·모르는 유형은 빈칸이다. */
.tx-type {
  color: var(--c-muted);
  font-size: 13px;
  text-align: center;
  white-space: nowrap;
}

/* 카드 배치에서만 날짜 옆에 보인다(표 배치에서는 거래 유형 열을 쓴다).
   nowrap: 큰 금액 옆 좁은 칸에서도 "지출"이 "지/출"로 갈라지지 않게, 줄바꿈은 "·" 앞에서만 한다(320 측정). */
.tx-date__type {
  display: none;
  color: var(--c-body);
  white-space: nowrap;
}

.tx-more {
  display: grid;
  justify-items: center;
  gap: 8px;
  margin-top: 16px;
}

/* A1: 불러오는 중에도 비활성으로 만들지 않으므로(포커스 유지) 보이는 모양만 비활성과 같게 한다. */
.tx-more :deep([aria-disabled='true']) {
  border-color: #e4e9ef;
  background: #e4e9ef;
  color: #5e6b7a;
  cursor: not-allowed;
}

.tx-more__message {
  display: grid;
  gap: 2px;
  text-align: center;
  word-break: keep-all;
}

.tx-more__error {
  color: var(--c-danger);
  font-weight: var(--fw-semibold);
}

.tx-more__detail {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

/* A1·B1: KPI 영역 폭 기준 배치. 3열 → (좁으면) 2열[총 수입 | 총 지출 / 수입·지출 차이] → (더 좁으면) 1열. */
@container tx-kpi (max-width: 900px) {
  .tx-metric__cell {
    padding: 16px 18px;
  }
}

@container tx-kpi (max-width: 759px) {
  .tx-metric {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .tx-metric__cell:last-child {
    grid-column: 1 / -1;
    border-left: 0;
    border-top: 1px solid var(--c-line);
  }

  .tx-metric__value {
    font-size: clamp(20px, calc((50cqi - 44px) / var(--kpi-fit, 10.6)), 30px);
  }
}

@container tx-kpi (max-width: 489px) {
  .tx-metric {
    grid-template-columns: minmax(0, 1fr);
  }

  .tx-metric__cell + .tx-metric__cell {
    border-left: 0;
    border-top: 1px solid var(--c-line);
  }

  .tx-metric__value {
    font-size: clamp(20px, calc((100cqi - 40px) / var(--kpi-fit, 10.6)), 30px);
  }
}

/*
 * B6: 표가 들어가지 않는 폭이면 카드 배치. 측정한 최소 폭은
 * 날짜 92 + 카테고리 122 + 거래 내용 110 + 거래 유형 80 + 금액 154(12자리, 오른쪽 여백 포함) + 간격 16×4 = 622px.
 * 여기에 기존과 같은 여유 12px를 더해 634px(4열일 때 499, 유형 글자를 금액 옆에 붙였을 때 519).
 */
@container tx-list (max-width: 634px) {
  .tx-table {
    display: block;
  }

  .tx-row {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 2px 12px;
    padding: 12px 0;
  }

  .tx-row--head {
    display: none;
  }

  .tx-name {
    grid-row: 1;
    grid-column: 1;
  }

  .tx-name__text {
    font-weight: var(--fw-semibold);
  }

  .tx-amount {
    grid-row: 1;
    grid-column: 2;
    align-self: start;
    font-size: 15px;
  }

  .tx-date {
    grid-row: 2;
    grid-column: 1;
    font-size: 13px;
  }

  .tx-cat {
    grid-row: 2;
    grid-column: 2;
    color: var(--c-muted);
    font-size: 12px;
    text-align: right;
  }

  /* (B11) 카드 배치: 거래 유형은 날짜 옆("2026.12.22 · 지출"), 거래 유형 열은 숨긴다(같은 글자를 두 번 읽지 않게). */
  .tx-date__type {
    display: inline;
  }

  .tx-type {
    display: none;
  }
}

@media (max-width: 1150px) {
  /* 761px(사이드바 있음)에서도 탭·[필터]·두 버튼이 한 줄에 들어간다. */
  .tx-tools {
    column-gap: 8px;
  }

  .tx-entry .tx-import,
  .tx-entry .tx-register {
    padding-inline: 15px;
  }

  .tx-custom,
  .tx-filters {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 760px) {
  .tx-page {
    gap: 14px;
  }

  /* B7 실패 포커스: 실패 안내·[다시 시도]가 상단 고정 헤더·하단 메뉴에 가리지 않을 만큼만 스크롤한다. */
  .tx-list__failure,
  .tx-list__failure :deep(button),
  .tx-kpi__state,
  .tx-kpi__state :deep(button),
  .tx-more,
  .tx-list__title,
  .tx-name__open,
  .tx-filter-toggle,
  .tx-bar .tx-pill {
    scroll-margin-top: calc(var(--mobile-topbar-h) + 8px);
    scroll-margin-bottom: calc(var(--bottom-nav-h) + 16px + env(safe-area-inset-bottom));
  }

  .tx-bar .tx-pills {
    flex-wrap: nowrap;
    width: 100%;
    gap: 4px;
  }

  /* 탭·[필터]는 한 줄 그대로, [CSV 업로드][거래 등록]은 그 아래 한 줄에 같은 폭(P7-5C). */
  .tx-tools {
    flex-wrap: wrap;
  }

  .tx-tools .tx-pills {
    flex: 1 1 0;
    flex-wrap: nowrap;
  }

  .tx-entry {
    flex: 1 0 100%;
  }

  .tx-entry .tx-import,
  .tx-entry .tx-register {
    flex: 1 1 0;
    padding-inline: 8px;
  }

  .tx-pill {
    flex: 1 1 auto;
    min-width: 0;
    padding: 7px 2px;
  }

  .tx-filter-toggle {
    flex: none;
    padding: 7px 12px;
  }

  .tx-custom,
  .tx-filters {
    grid-template-columns: minmax(0, 1fr);
    padding: 16px;
  }

  .tx-custom__actions {
    padding-bottom: 0;
  }

  .tx-custom__actions :deep(.base-button),
  .tx-filters__actions :deep(.base-button) {
    flex: 1 1 0;
  }

  /* 모바일 KPI는 테두리 없는 모양(시안). 칸 구분은 가는 선 대신 간격으로 하고, 배치·글자 크기는 위 컨테이너 질의를 따른다. */
  .tx-metric {
    column-gap: 16px;
    padding: 0;
    border: 0;
    border-radius: 0;
  }

  .tx-metric__cell,
  .tx-metric__cell:last-child {
    padding: 6px 0;
    border-left: 0;
    border-top: 0;
  }

  .tx-metric__cell + .tx-metric__cell {
    border-left: 0;
    border-top: 0;
  }

  .tx-metric__label {
    font-size: 14px;
  }

  .tx-filters__foot {
    display: grid;
    justify-content: stretch;
  }

  .tx-filters__actions {
    margin-left: 0;
  }

  .tx-kpi__custom {
    padding: 14px 16px;
  }

  .tx-list {
    padding: 17px 16px;
    border-radius: 10px;
  }

  .tx-list__title {
    font-size: 18px;
  }

  .tx-list__head {
    margin-bottom: 8px;
  }

  .tx-table {
    display: block;
  }

  .tx-row {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 2px 12px;
    padding: 12px 0;
  }

  .tx-row--head {
    display: none;
  }

  .tx-name {
    grid-row: 1;
    grid-column: 1;
  }

  .tx-name__text {
    font-weight: var(--fw-semibold);
  }

  .tx-amount {
    grid-row: 1;
    grid-column: 2;
    align-self: start;
    font-size: 15px;
  }

  .tx-date {
    grid-row: 2;
    grid-column: 1;
    font-size: 13px;
  }

  .tx-cat {
    grid-row: 2;
    grid-column: 2;
    color: var(--c-muted);
    font-size: 12px;
    text-align: right;
  }

  /* (B11) 카드 배치: 거래 유형은 날짜 옆("2026.12.22 · 지출"), 거래 유형 열은 숨긴다(같은 글자를 두 번 읽지 않게). */
  .tx-date__type {
    display: inline;
  }

  .tx-type {
    display: none;
  }

  .tx-more :deep(.base-button) {
    width: 100%;
  }
}
</style>
