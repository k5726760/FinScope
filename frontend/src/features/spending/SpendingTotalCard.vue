<script setup lang="ts">
// 총 소비 금액: 합계, 카테고리 비중 도넛, 고정비·변동비·미분류. 모두 서버 값이고 비율은 서버 문자열 그대로다.
import { computed, onMounted, ref, shallowRef, type Component } from 'vue'
import type { SpendingOverview } from '@/api/types'
import { WAIT_TEXT } from '@/components/analysis/waitText'
import type { Outcome } from '@/composables/analysisOutcome'
import CardFailure from '@/features/home/CardFailure.vue'
import HomeCard from '@/features/home/HomeCard.vue'
import QualityNote from '@/features/home/QualityNote.vue'
import { fitRatio, type Failable, type QualityNotes } from '@/features/home/display'
import { HOME_TEXT as H } from '@/features/home/texts'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { TX_TEXT } from '@/features/transactions/texts'
import { formatWon } from '@/utils/format'
import { categoryName, donutColor, donutLegend } from './display'
import { SPENDING_TEXT as T } from './texts'

const props = defineProps<{
  outcome: Outcome
  spending: SpendingOverview | null
  provisional: boolean
  /** 60초 자동 확인이 끝났고 다른 대기 카드가 없음 → 여기서 직접 확인할 수 있게 한다 */
  stopped: boolean
  requesting: boolean
  notes: QualityNotes
  failure: Failable | null
  /** 결과는 있지만 다시 확인하다 실패했을 때 */
  recheckFailure: Failable | null
}>()
defineEmits<{ retry: []; check: [] }>()

const categories = computed(() => props.spending?.categories ?? [])
const legend = computed(() => donutLegend(categories.value))
const types = computed(() => {
  const s = props.spending
  if (!s) return []
  const t = TX_TEXT.expenseTypes
  return [
    { name: t.FIXED, amount: s.fixedSpent },
    { name: t.VARIABLE, amount: s.variableSpent },
    { name: t.UNCLASSIFIED, amount: s.unclassifiedSpent },
  ]
})
const summary = computed(() => `${T.share} 차트. ${legend.value.map((l) => (l.share === null ? l.name : `${l.name} ${l.share}%`)).join(', ')}.`)

const donut = shallowRef<Component | null>(null)
const donutFailed = ref(false)
const pointed = ref<number | null>(null)
const tip = computed(() => (pointed.value === null ? null : (categories.value[pointed.value] ?? null)))
onMounted(async () => {
  try {
    donut.value = (await import('@/components/charts/CategoryDonutCanvas.vue')).default
  } catch {
    donutFailed.value = true
  }
})
const state = computed(() => `${props.outcome}-${props.stopped}-${props.recheckFailure !== null}`)
</script>

<template>
  <HomeCard id="spending-total" :title="T.total" :state="state">
    <div v-if="outcome === 'ready' && spending" class="total">
      <p class="total__amount" :style="{ '--fit': fitRatio([formatWon(spending.totalSpent)]) }"><KpiAmount :amount="spending.totalSpent" /></p>
      <p v-if="categories.length === 0" class="total__empty">{{ T.empty }}</p>
      <template v-else>
        <div class="total__share">
          <div v-if="!donutFailed" class="total__donut">
            <span class="total__caption" aria-hidden="true">{{ T.share }}</span>
            <component
              :is="donut"
              v-if="donut"
              :amounts="categories.map((c) => c.amount)"
              :colors="categories.map((_, i) => donutColor(i))"
              :label="summary"
              @failed="donutFailed = true"
              @point="pointed = $event"
            />
          </div>
          <ul class="total__legend">
            <li v-for="l in legend" :key="l.key">
              <span class="total__swatch" :style="{ background: l.color }" aria-hidden="true"></span>
              <span class="total__name">{{ l.name }}</span>
              <span v-if="l.share !== null" class="total__percent num">{{ l.share }}%</span>
            </li>
          </ul>
          <p v-if="tip" class="total__tip" aria-hidden="true">
            <span>{{ categoryName(tip) }}</span>
            <strong class="num">{{ formatWon(tip.amount) }}</strong>
            <span class="num">{{ tip.share }}%</span>
          </p>
        </div>
        <dl class="total__types">
          <div v-for="t in types" :key="t.name"><dt>{{ t.name }}</dt><dd><KpiAmount :amount="t.amount" /></dd></div>
        </dl>
      </template>
      <CardFailure v-if="recheckFailure" class="total__recheck" :title="H.spendingFailed" :source="recheckFailure" @retry="$emit('check')" />
      <div v-else-if="provisional" class="total__pending">
        <p>{{ stopped ? WAIT_TEXT.manual : H.spendingPending }}</p>
        <button v-if="stopped" type="button" class="total__check" :aria-disabled="requesting ? 'true' : undefined" @click="requesting || $emit('check')">
          {{ WAIT_TEXT.recheck }}
        </button>
      </div>
      <QualityNote :notes="notes" />
    </div>
    <div v-else class="home-card__state" :class="{ total__loading: outcome === 'loading' || outcome === 'session' }">
      <CardFailure v-if="failure" :title="H.spendingFailed" :source="failure" @retry="$emit('retry')" />
      <p v-else-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ H.loading }}</p>
      <p v-else class="home-card__message">{{ H.spendingFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.total {
  container: spending-total / inline-size;
  word-break: keep-all;
}

.total__amount {
  font-size: clamp(20px, calc(100cqi / var(--fit)), 30px);
  font-weight: var(--fw-bold);
  line-height: 1.4;
}

.total__empty,
.total__pending {
  margin-top: 14px;
  color: var(--c-muted);
}

.total__pending {
  font-size: var(--fs-sm);
}

.total__recheck {
  margin-top: 14px;
}

.total__check {
  min-height: var(--touch-min);
  margin-top: 8px;
  padding: 8px 16px;
  border: 1px solid #9eb8d3;
  border-radius: 7px;
  background: #fff;
  color: var(--c-link);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  cursor: pointer;
  scroll-margin: 84px 0 100px;
}

.total__check[aria-disabled='true'] {
  border-color: var(--c-line);
  background: var(--c-side);
  color: #5e6b7a;
  cursor: not-allowed;
}

.total__share {
  position: relative;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 14px 20px;
  margin-top: 16px;
}

.total__donut {
  position: relative;
  flex: none;
  width: 132px;
  height: 132px;
}

/* 캔버스보다 뒤에 둔다. */
.total__caption {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  color: var(--c-muted);
  font-size: 13px;
}

.total__legend {
  display: grid;
  flex: 1 1 130px;
  gap: 10px;
  min-width: 0;
  margin: 0;
  padding: 0;
  list-style: none;
  font-size: var(--fs-sm);
}

.total__legend li {
  display: grid;
  grid-template-columns: 10px minmax(0, 1fr) auto;
  gap: 7px;
  align-items: baseline;
}

.total__swatch {
  width: 10px;
  height: 10px;
  border-radius: 3px;
}

.total__name {
  overflow-wrap: anywhere;
}

.total__percent {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.total__tip {
  position: absolute;
  z-index: 1;
  top: 100%;
  left: 0;
  display: grid;
  gap: 2px;
  max-width: 100%;
  margin-top: 6px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--c-ink);
  color: #fff;
  font-size: 12px;
  line-height: 1.4;
  overflow-wrap: anywhere;
  pointer-events: none;
}

.total__tip strong {
  font-size: 14px;
}

.total__types {
  display: grid;
  gap: 8px;
  margin: 18px 0 0;
  padding-top: 14px;
  border-top: 1px solid var(--c-line);
}

.total__types div {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 0 12px;
}

.total__types dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.total__types dd {
  margin: 0 0 0 auto;
  font-weight: var(--fw-semibold);
}

.total__loading {
  min-height: 330px;
}
</style>
