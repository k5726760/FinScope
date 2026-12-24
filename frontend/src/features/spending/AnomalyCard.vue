<script setup lang="ts">
// 이상 지출 내역(§6.7). 비교 값이 없으면 0원으로 채우지 않고 안내한다. 분석 중인 빈 목록은 "없음"으로 확정하지 않는다.
import { computed, nextTick, ref } from 'vue'
import type { SpendingAnomaly } from '@/api/types'
import BaseButton from '@/components/base/BaseButton.vue'
import type { Outcome } from '@/composables/analysisOutcome'
import CardFailure from '@/features/home/CardFailure.vue'
import HomeCard from '@/features/home/HomeCard.vue'
import type { Failable } from '@/features/home/display'
import { HOME_TEXT as H } from '@/features/home/texts'
import { formatLocalDate, formatWon } from '@/utils/format'
import { baselineMessage, categoryName } from './display'
import { SPENDING_TEXT as T } from './texts'

const props = defineProps<{
  outcome: Outcome
  items: readonly SpendingAnomaly[]
  /** 서버가 센 전체 건수. 아직 모르면 null */
  total: number | null
  pending: boolean
  hasMore: boolean
  moreLoading: boolean
  /** 다음 쪽을 받지 못했을 때 */
  moreFailure: Failable
  failure: Failable | null
  /** 결과는 있지만 다시 받다 실패했을 때 */
  recheckFailure: Failable | null
  loadMore: () => Promise<void>
}>()
defineEmits<{ retry: []; recheck: [] }>()

const list = ref<HTMLElement | null>(null)
const state = computed(() => `${props.outcome}-${props.recheckFailure !== null}`)

/** 이어 받은 뒤 누른 버튼이 사라졌으면 새로 나온 첫 항목으로 이어 간다. */
async function more(): Promise<void> {
  if (props.moreLoading) return
  const count = props.items.length
  const pressed = document.activeElement
  await props.loadMore()
  await nextTick()
  if (pressed?.isConnected || (document.activeElement !== document.body && document.activeElement !== null)) return
  const next = list.value?.children[Math.min(count, props.items.length - 1)] as HTMLElement | undefined
  next?.focus({ preventScroll: true })
  next?.scrollIntoView?.({ block: 'nearest' })
}
</script>

<template>
  <HomeCard id="spending-anomalies" :title="T.anomalies" :state="state">
    <div v-if="outcome === 'ready'" class="anomaly">
      <p v-if="items.length > 0 && total" class="anomaly__count num">{{ T.count(total) }}</p>
      <p v-if="items.length === 0" class="anomaly__empty">{{ pending ? T.anomaliesPending : T.anomaliesEmpty }}</p>
      <ul v-else ref="list" class="anomaly__list">
        <li v-for="a in items" :key="a.transactionId" class="anomaly__item" tabindex="-1">
          <p class="anomaly__name">{{ a.description }}</p>
          <p class="anomaly__amount num">{{ formatWon(a.amount) }}</p>
          <p class="anomaly__meta"><span class="num">{{ formatLocalDate(a.transactedOn) }}</span> · {{ categoryName(a) }}</p>
          <p v-if="baselineMessage(a)" class="anomaly__compare">{{ baselineMessage(a) }}</p>
          <p v-else class="anomaly__compare">{{ T.excess }} <span class="anomaly__excess num">{{ formatWon(a.excessAmount!, true) }}</span></p>
        </li>
      </ul>
      <CardFailure v-if="recheckFailure" class="anomaly__more" :title="T.anomaliesFailed" :source="recheckFailure" @retry="$emit('recheck')" />
      <CardFailure v-else-if="moreFailure.error" class="anomaly__more" :title="T.anomaliesFailed" :source="moreFailure" @retry="more" />
      <div v-else-if="hasMore" class="anomaly__more">
        <BaseButton class="anomaly__button" block variant="secondary" :aria-disabled="moreLoading ? 'true' : undefined" @click="more">
          <span class="visually-hidden">{{ T.anomalies }}&nbsp;</span>{{ moreLoading ? H.loading : T.more }}
        </BaseButton>
      </div>
    </div>
    <div v-else class="home-card__state">
      <CardFailure v-if="failure" :title="T.anomaliesFailed" :source="failure" @retry="$emit('retry')" />
      <p v-else-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ H.loading }}</p>
      <p v-else class="home-card__message">{{ T.anomaliesFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.anomaly {
  word-break: keep-all;
}

.anomaly__count {
  margin: -6px 0 6px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.anomaly__empty {
  color: var(--c-muted);
}

.anomaly__list {
  margin: 0;
  padding: 0;
  list-style: none;
}

/* 이름이 길면 이름만 줄을 바꾸고, 금액이 길면 다음 줄로 내린다. */
.anomaly__item {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 2px 12px;
  padding: 11px 0;
  border-bottom: 1px solid #edf0f4;
  scroll-margin: 84px 0 100px;
}

.anomaly__item:last-child {
  border-bottom: 0;
}

.anomaly__item:focus:not(:focus-visible) {
  outline: none;
}

.anomaly__name {
  flex: 1 1 110px;
  min-width: 0;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  overflow-wrap: anywhere;
}

.anomaly__amount {
  margin-left: auto;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
}

.anomaly__meta,
.anomaly__compare {
  flex: 1 0 100%;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.anomaly__excess {
  color: var(--c-excess);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
}

.anomaly__more {
  margin-top: 12px;
}

.anomaly__button {
  scroll-margin: 84px 0 100px;
}
</style>
