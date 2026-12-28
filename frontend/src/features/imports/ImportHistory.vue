<script setup lang="ts">
// 업로드 이력 목록(P7_FINAL_UI_SPEC §15.5, API §4.3). 목록과 상태만 보여 주고, 결과·상태 확인은 부모(ImportView)가 연다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import type { ImportDetail, ImportSummary } from '@/api/types'
import { formatKstDateTime } from '@/utils/format'
import { formatCount } from './importForm'
import ImportWaitNotice from './ImportWaitNotice.vue'
import { IMPORT_TEXT as T, historyCounts, historyStatus, sourceTypeLabel } from './texts'
import { useImportHistory } from './useImportHistory'
import { isFinished } from './useImportPolling'

const props = defineProps<{
  /** 상태 확인이 받은 최신 값(목록에 반영) */
  latest: ImportDetail | null
  /** 지금 위에 보이는 업로드 */
  viewingId: number | null
  /** 파일을 보내는 중에는 다른 업로드를 열지 않는다(전송이 끊기지 않게) */
  disabled: boolean
}>()

const emit = defineEmits<{
  open: [item: ImportSummary]
  /** 처음 들어와 이력을 받았을 때 한 번. 처리 중인 업로드가 있으면 그 항목 */
  ready: [active: ImportSummary | null]
}>()

const { items, loaded, loading, hasNext, failure, wait, remaining, limited, unseen, refresh, more, apply, expect } = useImportHistory()
const box = ref<HTMLElement | null>(null)
const title = ref<HTMLElement | null>(null)
let disposed = false

const active = computed(() => items.value.find((x) => !isFinished(x)) ?? null)
const announce = computed(() => {
  if (!loaded.value || loading.value !== null) return ''
  if (items.value.length === 0) return unseen.value ? '' : T.historyEmpty
  return T.historyCount(formatCount(items.value.length))
})

const rows = computed(() =>
  items.value.map((s) => ({
    item: s,
    meta: [formatKstDateTime(s.createdAt), sourceTypeLabel(s.sourceType)].filter((x) => x !== null),
    status: historyStatus(s),
    counts: historyCounts(s, formatCount),
  })),
)

watch(
  () => props.latest,
  (d) => {
    if (d) apply(d)
  },
)

function focusItem(id: number): void {
  const target = box.value?.querySelector<HTMLElement>(`[data-import="${id}"]`) ?? title.value
  target?.focus({ preventScroll: true })
  target?.scrollIntoView?.({ block: 'nearest' })
}

/** 누른 버튼이 사라지거나 비활성이 되어 포커스를 잃었을 때만 목록 안으로 옮긴다. */
async function keepFocus(fallback: () => HTMLElement | null | undefined): Promise<void> {
  await nextTick()
  const now = document.activeElement
  if (disposed || (now && now !== document.body && !now.matches(':disabled'))) return
  fallback()?.focus({ preventScroll: true })
}

async function reload(): Promise<boolean> {
  const inside = !!box.value?.contains(document.activeElement)
  const ok = await refresh()
  if (inside) void keepFocus(() => title.value)
  return ok
}

async function loadMore(): Promise<void> {
  const count = items.value.length
  await more()
  // 마지막 쪽이면 [더 보기]가 사라진다. 새로 나온 첫 항목으로 이어 간다.
  void keepFocus(() => box.value?.querySelectorAll<HTMLElement>('[data-import]')[count] ?? title.value)
}

onMounted(async () => {
  if ((await refresh()) && !disposed) emit('ready', active.value)
})
onBeforeUnmount(() => {
  disposed = true
})

defineExpose({ refresh, expect, focusItem, active })
</script>

<template>
  <section ref="box" class="card hist" aria-labelledby="import-history-title">
    <div class="hist__head">
      <h2 id="import-history-title" ref="title" class="hist__title" tabindex="-1">{{ T.historyTitle }}</h2>
      <BaseButton v-if="loaded" variant="link" :disabled="limited" :aria-disabled="loading ? 'true' : undefined" @click="reload">
        {{ loading === 'first' ? T.refreshing : T.refresh }}
      </BaseButton>
    </div>
    <p class="visually-hidden" role="status">{{ announce }}</p>

    <div v-if="wait?.stage === 'first' || failure?.stage === 'first'" class="hist__state">
      <ImportWaitNotice v-if="wait" :subject="T.historyFailed" :message="wait.title" :remaining="remaining" :initial-seconds="wait.initialSeconds" :ready="T.historyReady" />
      <template v-else-if="failure">
        <StatusMessage :title="T.historyFailed" :detail="failure.message" tone="danger" live="assertive" />
        <RouterLink v-if="failure.maintenance" to="/maintenance" class="hist__link">{{ T.maintenanceLink }}</RouterLink>
        <p v-if="failure.traceId" class="hist__trace num">{{ T.traceId(failure.traceId) }}</p>
      </template>
      <div v-if="!loaded"><BaseButton variant="secondary" :aria-label="`${T.retry}, ${T.historyFailed}`" :disabled="limited" @click="reload">{{ T.retry }}</BaseButton></div>
    </div>
    <p v-else-if="!loaded || (unseen && loading && items.length === 0)" class="hist__loading">{{ T.historyLoading }}</p>
    <StatusMessage v-else-if="unseen && items.length === 0" class="hist__state" :title="T.historyUnseen" :detail="T.historyUnseenDetail" />

    <StatusMessage v-if="loaded && items.length === 0 && !unseen" class="hist__state" :title="T.historyEmpty" :detail="T.historyEmptyDetail" />
    <ul v-else-if="items.length > 0" class="hist__list">
      <li v-for="r in rows" :key="r.item.importId">
        <button
          type="button"
          class="hist__item"
          :data-import="r.item.importId"
          :aria-current="r.item.importId === viewingId ? 'true' : undefined"
          :disabled="disabled"
          @click="emit('open', r.item)"
        >
          <span class="hist__file">
            <span class="hist__name">{{ r.item.originalFilename }}</span>
            <span class="hist__meta num"><span v-for="m in r.meta" :key="m">{{ m }}</span></span>
          </span>
          <span class="hist__result">
            <span class="hist__status" :class="`hist__status--${r.status.tone}`">{{ r.status.label }}</span>
            <span v-if="r.counts.length > 0" class="hist__counts num"><span v-for="c in r.counts" :key="c">{{ c }}</span></span>
          </span>
        </button>
      </li>
    </ul>

    <div v-if="hasNext" class="hist__more">
      <ImportWaitNotice
        v-if="wait?.stage === 'more'"
        class="hist__notice"
        :subject="T.historyMoreFailed"
        :message="wait.title"
        :remaining="remaining"
        :initial-seconds="wait.initialSeconds"
        :ready="T.historyReady"
      />
      <template v-else-if="failure?.stage === 'more'">
        <StatusMessage class="hist__notice" :title="T.historyMoreFailed" :detail="failure.message" tone="danger" live="assertive" />
        <RouterLink v-if="failure.maintenance" to="/maintenance" class="hist__link">{{ T.maintenanceLink }}</RouterLink>
        <p v-if="failure.traceId" class="hist__trace num">{{ T.traceId(failure.traceId) }}</p>
      </template>
      <BaseButton variant="secondary" :disabled="limited" :aria-disabled="loading ? 'true' : undefined" @click="loadMore">
        {{ loading === 'more' ? T.historyLoadingMore : failure?.stage === 'more' || wait?.stage === 'more' ? T.retry : T.historyMore }}
      </BaseButton>
    </div>
  </section>
</template>

<style scoped>
.hist {
  min-width: 0;
  padding: 24px 32px;
}

.hist__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: var(--touch-min);
}

.hist__title {
  font-size: var(--fs-lg);
  font-weight: var(--fw-bold);
}

.hist__title:focus {
  outline: none;
}

.hist__title:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
}

.hist__state {
  display: grid;
  gap: 12px;
  padding: 16px 0;
}

.hist__loading {
  padding: 16px 0;
  color: var(--c-muted);
  animation: hist-appear 0s 0.3s both;
}

@keyframes hist-appear {
  from {
    visibility: hidden;
  }

  to {
    visibility: visible;
  }
}

/* 줄 배치는 화면 폭이 아니라 목록이 실제로 차지하는 폭으로 정한다(태블릿은 옆 메뉴 때문에 더 좁다). */
.hist__list {
  container: import-list / inline-size;
  margin: 8px 0 0;
  padding: 0;
  list-style: none;
}

.hist__list li {
  border-top: 1px solid var(--c-line);
}

/* 줄 배경이 카드 안쪽 여백까지 닿게 하고 글자는 제목과 같은 왼쪽 선에 맞춘다. */
.hist__item {
  display: grid;
  grid-template-columns: minmax(0, 1fr) fit-content(50%);
  gap: 4px 24px;
  align-items: center;
  width: calc(100% + 24px);
  min-height: var(--touch-min);
  margin: 0 -12px;
  padding: 14px 12px;
  border: 0;
  background: none;
  color: var(--c-body);
  text-align: left;
  word-break: keep-all;
  overflow-wrap: anywhere;
  cursor: pointer;
}

.hist__item:hover:not(:disabled) {
  background: var(--c-side);
}

.hist__item[aria-current] {
  background: var(--c-select-bg);
}

.hist__item:disabled {
  cursor: not-allowed;
}

.hist__item:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: -2px;
}

.hist__file,
.hist__result {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.hist__result {
  justify-items: end;
}

.hist__name {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.hist__meta,
.hist__counts {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 12px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.hist__item[aria-current] :is(.hist__meta, .hist__counts) {
  color: var(--c-body);
}

.hist__counts {
  justify-content: flex-end;
}

.hist__meta > span,
.hist__counts > span {
  white-space: nowrap;
}

.hist__status {
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
}

.hist__status--active {
  color: var(--c-select);
}

.hist__status--warn {
  color: var(--c-warn);
}

.hist__status--danger {
  color: var(--c-danger);
}

.hist__more {
  display: grid;
  gap: 12px;
  justify-items: center;
  padding-top: 20px;
  border-top: 1px solid var(--c-line);
}

.hist__notice {
  justify-self: stretch;
}

.hist__link,
.hist__trace {
  justify-self: start;
  font-size: var(--fs-sm);
}

/* 점검 안내 링크: 글자 모양은 그대로 두고 누르는 높이만 44px로 넓힌다. */
.hist__link {
  display: flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-block: -4px;
  scroll-margin-block: calc(var(--mobile-topbar-h) + 8px) calc(var(--bottom-nav-h) + 16px + env(safe-area-inset-bottom));
}

.hist__trace {
  color: var(--c-muted);
}

/* 좁은 목록: 이름 → 날짜·유형 → 상태와 건수(왼쪽 정렬). 건수가 이름 자리를 빼앗지 않게 한다. */
@container import-list (max-width: 720px) {
  .hist__item {
    grid-template-columns: minmax(0, 1fr);
    gap: 6px;
  }

  .hist__result {
    display: flex;
    flex-wrap: wrap;
    gap: 2px 12px;
    align-items: baseline;
  }

  .hist__counts {
    justify-content: flex-start;
  }
}

@media (max-width: 1150px) {
  .hist {
    padding: 20px 24px;
  }
}

@media (max-width: 760px) {
  .hist {
    padding: 14px 18px 18px;
  }

  .hist__item {
    width: calc(100% + 20px);
    margin: 0 -10px;
    padding: 14px 10px;
    scroll-margin-block: calc(var(--mobile-topbar-h) + 8px) calc(var(--bottom-nav-h) + 16px + env(safe-area-inset-bottom));
  }

  .hist__more :deep(.base-button) {
    width: 100%;
  }
}
</style>
