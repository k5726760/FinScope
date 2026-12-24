<script setup lang="ts">
// 월별 소비 비교: 조회 기간의 마지막 달까지 6개월(서버 값). 기간보다 넓을 수 있어 실제 범위를 함께 적는다.
import { computed, onMounted, ref, shallowRef, type Component } from 'vue'
import type { SpendingOverview } from '@/api/types'
import ChartWithTable, { type ChartTableRow } from '@/components/charts/ChartWithTable.vue'
import { CHART_TEXT as C } from '@/components/charts/chartText'
import type { Outcome } from '@/composables/analysisOutcome'
import HomeCard from '@/features/home/HomeCard.vue'
import { HOME_TEXT as H } from '@/features/home/texts'
import { formatWon } from '@/utils/format'
import { trendMonthText, trendRange, trendSummary } from './display'
import { SPENDING_TEXT as T } from './texts'

const props = defineProps<{ outcome: Outcome; spending: SpendingOverview | null }>()

const trend = computed(() => props.spending?.monthlyTrend ?? [])
const bars = computed(() => trend.value.map((m) => ({ month: m.month, name: trendMonthText(m), amount: m.totalSpent, partial: m.partial })))
const rows = computed<ChartTableRow[]>(() => bars.value.map((b) => ({ key: b.month, name: b.name, value: formatWon(b.amount) })))

const failed = ref(false)
const canvas = shallowRef<Component | null>(null)
onMounted(async () => {
  try {
    canvas.value = (await import('@/components/charts/MonthlyBarCanvas.vue')).default
  } catch {
    failed.value = true
  }
})
</script>

<template>
  <HomeCard id="spending-monthly" :title="T.monthly" :state="outcome">
    <div v-if="outcome === 'ready' && spending" class="monthly">
      <p class="monthly__range num">{{ trendRange(trend) }}</p>
      <p v-if="bars.every((b) => b.amount === 0)" class="monthly__empty">{{ T.empty }}</p>
      <ChartWithTable v-else :caption="T.monthly" :columns="[C.month, T.monthlySpent]" :rows="rows" :failed="failed">
        <component :is="canvas" v-if="canvas" :bars="bars" :label="trendSummary(trend)" @failed="failed = true" />
      </ChartWithTable>
      <p v-if="bars.some((b) => b.partial && b.amount > 0)" class="monthly__legend"><span aria-hidden="true"></span>{{ T.partial }}</p>
    </div>
    <div v-else class="home-card__state" :class="{ monthly__loading: outcome === 'loading' || outcome === 'session' }">
      <p v-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ H.loading }}</p>
      <p v-else class="home-card__message">{{ H.spendingFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.monthly {
  position: relative;
}

.monthly__range {
  margin: -6px 0 14px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.monthly__empty {
  color: var(--c-muted);
}

.monthly__legend {
  display: flex;
  align-items: center;
  gap: 7px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.monthly__legend span {
  width: 14px;
  height: 14px;
  border: 1.5px dashed var(--c-chart);
  background: rgb(71 126 175 / 12%);
}

.monthly__loading {
  min-height: 330px;
}
</style>
