<script setup lang="ts">
// 월말 예상 잔액: 마지막 달 금액, 선 차트, 같은 값의 표. 받은 점을 순서대로 모두 보여 준다(개수는 쓰는 화면이 정한다).
import { computed, onMounted, ref, shallowRef, type Component } from 'vue'
import type { MonthlyBalance } from '@/api/types'
import { formatWon } from '@/utils/format'
import ChartWithTable, { type ChartTableRow } from './ChartWithTable.vue'
import { monthEndText, monthText } from './balancePoints'
import { CHART_TEXT as T } from './chartText'
import type { ChartMarker } from './longChart'

const props = withDefaults(
  defineProps<{
    points: readonly MonthlyBalance[]
    /** 12개월·5년처럼 달이 많은 차트. 표는 안쪽에서 스크롤한다 */
    long?: boolean
    markers?: readonly ChartMarker[]
  }>(),
  { long: false, markers: () => [] },
)

const last = computed(() => props.points[props.points.length - 1])
const rows = computed<ChartTableRow[]>(() =>
  props.points.map((p) => ({
    key: p.month,
    name: monthText(p.month),
    value: formatWon(p.endBalance),
    negative: p.endBalance < 0,
    notes: props.markers.filter((m) => m.month === p.month).map((m) => m.label),
  })),
)

/** 표시 날짜와 점 모양은 차트를 만들 때 정해지므로 바뀌면 새로 만든다. */
const chartKey = computed(() => [props.long, props.points.length > 24, ...props.markers.map((m) => m.month + m.label)].join())

const failed = ref(false)
const canvas = shallowRef<Component | null>(null)
onMounted(async () => {
  try {
    canvas.value = (await import('./BalanceLineCanvas.vue')).default
  } catch {
    failed.value = true
  }
})
</script>

<template>
  <div class="balance-chart">
    <p v-if="last" class="balance-chart__last">
      <span>{{ monthEndText(last.month) }}</span>
      <strong class="num" :class="{ 'balance-chart__negative': last.endBalance < 0 }">{{ formatWon(last.endBalance) }}</strong>
    </p>
    <ChartWithTable :caption="T.monthEndBalance" :columns="[T.month, T.monthEndBalance]" :rows="rows" :failed="failed" :scroll="long && points.length > 24">
      <component :is="canvas" v-if="canvas" :key="chartKey" :points="points" :long="long" :markers="markers" @failed="failed = true" />
      <p v-else class="balance-chart__loading">{{ T.loading }}</p>
    </ChartWithTable>
  </div>
</template>

<style scoped>
.balance-chart {
  display: grid;
  gap: 8px;
  min-width: 0;
}

.balance-chart__last {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: flex-end;
  gap: 0 8px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.balance-chart__last strong {
  color: var(--c-ink);
  font-size: 16px;
  font-weight: var(--fw-bold);
  white-space: nowrap;
}

.balance-chart__last .balance-chart__negative {
  color: var(--c-danger);
}

/* 차트 파일은 대부분 바로 오므로 0.3초 뒤에만 보인다(홈 카드와 같은 기준). */
.balance-chart__loading {
  color: var(--c-muted);
  animation: balance-chart-loading 0.01s 0.3s both;
}

@keyframes balance-chart-loading {
  from {
    visibility: hidden;
  }

  to {
    visibility: visible;
  }
}
</style>
