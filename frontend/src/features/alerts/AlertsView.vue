<script setup lang="ts">
// 알림(명세 §8, API §6). 문장은 서버 message를 해석하지 않고 종류·카테고리·금액으로 만든다.
// 읽음 처리는 사용자가 [읽음 처리]를 누르거나 [거래 보기]로 연 창이 거래를 불러왔을 때만 한다(2026-12-26 사용자 결정).
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { fetchAlertPage, markAlertRead } from '@/api/endpoints/alerts'
import { fetchCategories } from '@/api/endpoints/categories'
import type { AlertItem, AnomalyAlert, CategoryItem } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { useCursorList } from '@/composables/useCursorList'
import { kstToday } from '@/features/finance/kstDate'
import CardFailure from '@/features/home/CardFailure.vue'
import TransactionDetailDialog from '@/features/transactions/TransactionDetailDialog.vue'
import { categoryLabel } from '@/features/transactions/display'
import { toTxFeedback } from '@/features/transactions/feedback'
import type { DetailChange } from '@/features/transactions/transactionForm'
import { useAuthStore } from '@/stores/auth'
import { useUnreadAlertsStore } from '@/stores/unreadAlerts'
import { formatLocalDate, formatWon } from '@/utils/format'
import { ALERT_TEXT as T } from './texts'

const route = useRoute()
const auth = useAuthStore()
const bell = useUnreadAlertsStore()
const unreadOnly = computed(() => route.query.tab === 'unread')
const list = useCursorList<AlertItem>((cursor, signal) => fetchAlertPage(unreadOnly.value, cursor, signal))
const { items, status, failure, hasNext, more, staleList } = list

const root = ref<HTMLElement | null>(null)
/** 읽음 처리 요청 중인 알림. 같은 알림에 요청을 두 번 보내지 않는다. */
const reading = reactive(new Set<number>())
const rowError = ref<{ id: number; title: string; detail: string | null } | null>(null)
const announcement = ref('')

const categories = ref<CategoryItem[]>([])
const categoriesFailed = ref(false)
const categoriesLoading = ref(false)
const opened = ref<{ alertId: number; isRead: boolean; transactionId: number; today: string } | null>(null)
let reloadOnClose = false
let returnId: number | null = null
/** 화면을 떠나거나 로그아웃하면 올라간다. 그 전에 보낸 요청의 결과로 창을 열거나 읽음 처리하지 않는다. */
let visit = 0

async function loadCategories(): Promise<void> {
  if (categoriesLoading.value) return
  categoriesLoading.value = true
  try {
    categories.value = await fetchCategories()
    categoriesFailed.value = false
  } catch {
    categoriesFailed.value = true
  } finally {
    categoriesLoading.value = false
  }
}

function detailText(a: AnomalyAlert): string {
  const amount = formatWon(a.payload.amount)
  return a.payload.category === null ? amount : `${categoryLabel(a.payload.category, categories.value)} ${amount}`
}

/** 버튼 이름에 어느 알림인지 넣는다(같은 버튼이 여러 개). */
function nameOf(a: AlertItem): string {
  return `${formatLocalDate(a.alertDate)} ${a.alertType === 'ANOMALY_DETECTED' ? detailText(a) : T.budget}`
}

/** 읽지 않음 목록은 읽은 알림이 빠지므로 처음부터 다시 받는다(커서가 어긋나지 않게). */
async function afterRead(id: number): Promise<void> {
  list.patch(id, { isRead: true })
  void bell.check()
  if (!unreadOnly.value) return
  if (opened.value) reloadOnClose = true
  else await reloadKeepingFocus()
}

async function reloadKeepingFocus(): Promise<void> {
  await list.load(true)
  await restoreFocus(null)
}

/** 처리 중 비활성된 버튼은 포커스를 잃는다. 끝나면 그 버튼으로, 사라졌으면 목록으로 돌려놓는다. */
async function restoreFocus(trigger: Element | null): Promise<void> {
  await nextTick()
  if (opened.value || (document.activeElement !== null && document.activeElement !== document.body)) return
  const target = trigger instanceof HTMLElement && trigger.isConnected && trigger !== document.body ? trigger : root.value
  target?.focus({ preventScroll: true })
}

function fail(id: number, title: string, e: unknown): void {
  const fb = toTxFeedback(e)
  if (fb.kind !== 'ignore') rowError.value = { id, title, detail: fb.message }
}

async function read(a: AlertItem): Promise<void> {
  const mine = visit
  const trigger = document.activeElement
  rowError.value = null
  announcement.value = ''
  if (await markRead(a.id)) announcement.value = T.readDone
  if (mine === visit) await restoreFocus(trigger)
}

/** 반환값: 이번 요청으로 읽음 상태가 됐는지. 화면을 떠났거나 이미 요청 중이면 false. */
async function markRead(id: number): Promise<boolean> {
  if (reading.has(id)) return false
  const mine = visit
  reading.add(id)
  try {
    await markAlertRead(id)
    if (mine !== visit) return false
    await afterRead(id)
    return mine === visit
  } catch (e) {
    if (mine === visit) fail(id, T.readFailed, e)
    return false
  } finally {
    if (mine === visit) reading.delete(id)
  }
}

/** 창을 바로 연다. 거래 조회와 실패·다시 시도는 창이 맡는다. */
function openTransaction(a: AnomalyAlert): void {
  if (opened.value) return
  rowError.value = null
  announcement.value = ''
  returnId = a.id
  opened.value = { alertId: a.id, isRead: a.isRead, transactionId: a.transactionId, today: kstToday() }
}

/** 창이 거래를 불러왔을 때만 온다(실패·닫힌 창·로그아웃 뒤의 응답에는 오지 않는다). 창마다 한 번만 읽음 처리한다. */
function onLoaded(): void {
  const o = opened.value
  if (!o || o.isRead) return
  o.isRead = true
  void markRead(o.alertId)
}

function openButton(): HTMLElement | null {
  return root.value?.querySelector<HTMLElement>(`[data-open="${returnId}"]`) ?? root.value
}

function closeDetail(): void {
  opened.value = null
  if (!reloadOnClose) return
  reloadOnClose = false
  void reloadKeepingFocus()
}

function onChanged(kind: DetailChange): void {
  if (kind !== 'refreshed') reloadOnClose = true
  if (kind === 'deleted') closeDetail()
}

function reset(): void {
  visit += 1
  reading.clear()
  rowError.value = null
  announcement.value = ''
  opened.value = null
  reloadOnClose = false
}

watch(
  unreadOnly,
  () => {
    reset()
    void list.load()
  },
  { immediate: true },
)
void loadCategories()
const offSession = onSessionEnd(reset)
onBeforeUnmount(() => {
  offSession()
  reset()
  void bell.check()
})
</script>

<template>
  <div v-if="auth.isAuthenticated" class="alerts">
    <nav class="tabs" :aria-label="T.tabsLabel">
      <RouterLink to="/alerts" class="tab" :class="{ 'is-active': !unreadOnly }" :aria-current="unreadOnly ? undefined : 'page'">{{ T.all }}</RouterLink>
      <RouterLink :to="{ path: '/alerts', query: { tab: 'unread' } }" class="tab" :class="{ 'is-active': unreadOnly }" :aria-current="unreadOnly ? 'page' : undefined">{{ T.unreadOnly }}</RouterLink>
    </nav>
    <p class="visually-hidden" role="status">{{ announcement }}</p>

    <p v-if="status === 'loading'" class="state" role="status">{{ T.loading }}</p>
    <div v-else-if="status === 'error'" class="state"><CardFailure :title="T.failed" :source="failure" @retry="list.load()" /></div>
    <template v-else>
      <StatusMessage v-if="staleList" class="stale" :title="T.staleList" tone="warning" live="polite">
        <BaseButton variant="secondary" @click="list.load(true)">{{ T.retry }}</BaseButton>
      </StatusMessage>
      <div ref="root" class="body" tabindex="-1">
        <p v-if="items.length === 0" class="state">{{ unreadOnly ? T.emptyUnread : T.empty }}</p>
        <ul v-else class="list">
          <li v-for="a in items" :key="a.id" class="row" :class="{ 'row--unread': !a.isRead }">
            <div class="text">
              <p class="title">
                <span v-if="!a.isRead" class="unread"><span class="dot" aria-hidden="true" />{{ T.unreadMark }}</span>
                {{ a.alertType === 'ANOMALY_DETECTED' ? T.anomaly : T.budget }}
              </p>
              <p v-if="a.alertType === 'ANOMALY_DETECTED'" class="detail num">
                {{ detailText(a) }}
                <span v-if="a.transactionState !== 'ACTIVE'" class="tag">{{ a.transactionState === 'DELETED' ? T.deleted : T.refunded }}</span>
              </p>
              <p v-else class="detail num">
                <span class="pair">{{ T.spent }} {{ formatWon(a.payload.spent) }}</span>
                <span class="pair">{{ T.budgetAmount }} {{ formatWon(a.payload.budget) }}</span>
                <span class="pair pair--over">{{ T.over }} {{ formatWon(a.payload.over) }}</span>
                <span v-if="a.payload.budgetBasis === 'EXPECTED_INCOME'" class="tag">{{ T.expectedIncome }}</span>
              </p>
              <p class="date num">{{ a.alertType === 'ANOMALY_DETECTED' ? T.anomalyDate : T.budgetDate }} <time :datetime="a.alertDate">{{ formatLocalDate(a.alertDate) }}</time></p>
            </div>
            <div class="actions">
              <BaseButton
                v-if="a.alertType === 'ANOMALY_DETECTED' && a.transactionState !== 'DELETED'"
                variant="secondary"
                :data-open="a.id"
                :aria-label="`${nameOf(a)} ${T.open}`"
                @click="openTransaction(a)"
                >{{ T.open }}</BaseButton
              >
              <BaseButton v-if="!a.isRead" variant="secondary" :aria-label="`${nameOf(a)} ${T.read}`" :loading="reading.has(a.id)" @click="read(a)">{{ reading.has(a.id) ? T.reading : T.read }}</BaseButton>
            </div>
            <StatusMessage v-if="rowError?.id === a.id" class="row__error" :title="rowError.title" :detail="rowError.detail" tone="danger" live="assertive" />
          </li>
        </ul>
      </div>
      <div v-if="hasNext" class="more">
        <p v-if="more === 'error'" class="more__error" role="status">{{ T.moreFailed }}</p>
        <BaseButton variant="secondary" :loading="more === 'loading'" @click="list.loadMore()">{{ more === 'loading' ? T.moreLoading : more === 'error' ? T.retry : T.more }}</BaseButton>
      </div>
    </template>

    <TransactionDetailDialog
      v-if="opened"
      :key="opened.alertId"
      :transaction-id="opened.transactionId"
      :categories="categories"
      :categories-failed="categoriesFailed"
      :categories-loading="categoriesLoading"
      :today="opened.today"
      :return-focus="openButton"
      @close="closeDetail"
      @loaded="onLoaded"
      @changed="onChanged"
      @retry-categories="loadCategories"
    />
  </div>
</template>

<style scoped>
.alerts {
  max-width: 1026px;
  margin: 0 auto;
  word-break: keep-all;
  overflow-wrap: break-word;
}

/* 키보드로 옮긴 초점이 모바일 고정 헤더·하단 메뉴에 가리지 않게 한다. */
.alerts :deep(:is(a, button)) {
  scroll-margin: 84px 0 100px;
}

.tabs {
  display: flex;
  gap: 4px;
  border-bottom: 1px solid var(--c-line);
}

.tab {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-bottom: -1px;
  padding: 0 14px;
  border-bottom: 2px solid transparent;
  color: var(--c-muted);
  font-size: 17px;
  text-decoration: none;
}

.tab:hover {
  color: var(--c-ink);
}

.tab.is-active {
  border-bottom-color: var(--c-brand);
  color: var(--c-brand);
  font-weight: var(--fw-semibold);
}

.body:focus {
  outline: none;
}

.state {
  padding: 40px 14px;
  color: var(--c-muted);
}

.stale {
  margin-top: 16px;
}

.list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px 24px;
  padding: 18px 14px;
  border-bottom: 1px solid var(--c-line);
}

.text {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.title {
  color: var(--c-body);
  font-size: 1.0625rem;
}

.row--unread .title {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.unread {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-right: 8px;
  color: var(--c-brand);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--c-brand);
}

.detail {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 14px;
  color: var(--c-ink);
}

.pair {
  overflow-wrap: anywhere;
}

.pair--over {
  color: var(--c-excess);
  font-weight: var(--fw-semibold);
}

.tag {
  color: var(--c-muted);
}

.date {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
}

.row__error {
  grid-column: 1 / -1;
}

.more {
  display: grid;
  justify-items: center;
  gap: 8px;
  margin-top: 24px;
}

.more__error {
  color: var(--c-warn);
}

@media (max-width: 760px) {
  .tab {
    padding: 0 10px;
    font-size: 15px;
  }

  .row {
    grid-template-columns: minmax(0, 1fr);
    padding: 16px 4px;
  }

  .actions {
    justify-content: flex-start;
  }

  .state {
    padding: 32px 4px;
  }
}
</style>
