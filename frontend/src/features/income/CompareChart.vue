<script setup lang="ts">
// 기존·변경 소득의 월말 예상 잔액 비교: 범례, 선 차트, 같은 값의 표. 같은 기준으로 확인된 두 전망만 받는다.
import { computed, onMounted, ref, shallowRef, type Component } from 'vue'
import type { MonthlyBalance } from '@/api/types'
import ChartWithTable, { type ChartTableRow } from '@/components/charts/ChartWithTable.vue'
import { monthText } from '@/components/charts/balancePoints'
import { CHART_TEXT as C } from '@/components/charts/chartText'
import type { ChartMarker } from '@/components/charts/longChart'
import { formatWon } from '@/utils/format'
import { INCOME_TEXT as T } from './texts'

const props = defineProps<{ current: readonly MonthlyBalance[]; changed: readonly MonthlyBalance[]; markers: readonly ChartMarker[] }>()

const rows = computed<ChartTableRow[]>(() =>
  props.changed.flatMap((b) => {
    const a = props.current.find((x) => x.month === b.month)
    return a
      ? [
          {
            key: b.month,
            name: monthText(b.month),
            value: formatWon(a.endBalance),
            negative: a.endBalance < 0,
            second: { value: formatWon(b.endBalance), negative: b.endBalance < 0 },
            notes: props.markers.filter((m) => m.month === b.month).map((m) => m.label),
          },
        ]
      : []
  }),
)
const chartKey = computed(() => props.markers.map((m) => m.month + m.label).join())

const failed = ref(false)
const canvas = shallowRef<Component | null>(null)
onMounted(async () => {
  try {
    canvas.value = (await import('@/components/charts/BalanceCompareCanvas.vue')).default
  } catch {
    failed.value = true
  }
})
</script>

<template>
  <div class="compare-chart">
    <ul class="compare-chart__legend" :aria-label="T.legend">
      <li>
        <svg width="34" height="12" aria-hidden="true"><path d="M1 6h32" class="compare-chart__dash" /><path d="M17 2l4 4-4 4-4-4z" class="compare-chart__diamond" /></svg>{{ C.currentIncome }}
      </li>
      <li>
        <svg width="34" height="12" aria-hidden="true"><path d="M1 6h32" class="compare-chart__line" /><circle cx="17" cy="6" r="3.5" class="compare-chart__dot" /></svg>{{ C.changedIncome }}
      </li>
    </ul>
    <ChartWithTable :caption="T.compareTable" :columns="[C.month, C.currentIncome, C.changedIncome]" :rows="rows" :failed="failed" scroll>
      <component :is="canvas" v-if="canvas" :key="chartKey" :current="current" :changed="changed" :markers="markers" @failed="failed = true" />
      <p v-else class="compare-chart__loading">{{ C.loading }}</p>
    </ChartWithTable>
  </div>
</template>

<style scoped>
.compare-chart {
  display: grid;
  gap: 8px;
  min-width: 0;
}

.compare-chart__legend {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 4px 20px;
  margin: 0;
  padding: 0;
  color: var(--c-body);
  font-size: var(--fs-sm);
  list-style: none;
}

.compare-chart__legend li {
  display: flex;
  gap: 8px;
  align-items: center;
}

.compare-chart__legend path,
.compare-chart__legend circle {
  fill: none;
  stroke-width: 2;
}

.compare-chart__legend .compare-chart__dash {
  stroke: var(--c-muted);
  stroke-dasharray: 6 4;
}

.compare-chart__legend .compare-chart__diamond {
  fill: var(--c-surface);
  stroke: var(--c-muted);
}

.compare-chart__legend .compare-chart__line {
  stroke: var(--c-chart);
  stroke-width: 2.5;
}

.compare-chart__legend .compare-chart__dot {
  fill: var(--c-surface);
  stroke: var(--c-chart);
}

/* 13개월은 모두 펼쳐 두고, 금액이 길어 폭이 모자랄 때만 표 안에서 옆으로 스크롤한다. */
.compare-chart :deep(.chart-table__frame--scroll) {
  max-height: none;
}

.compare-chart :deep(td),
.compare-chart :deep(thead th:last-child) {
  padding-right: 0;
}

.compare-chart__loading {
  color: var(--c-muted);
  animation: compare-chart-loading 0.01s 0.3s both;
}

@keyframes compare-chart-loading {
  from {
    visibility: hidden;
  }

  to {
    visibility: visible;
  }
}
</style>
