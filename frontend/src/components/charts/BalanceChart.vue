<script setup lang="ts">
// 월말 예상 잔액: 마지막 달 금액, 선 차트, 같은 값의 표. 받은 점을 순서대로 모두 보여 준다(개수는 쓰는 화면이 정한다).
import { computed, onMounted, ref, shallowRef, type Component } from 'vue'
import type { MonthlyBalance } from '@/api/types'
import { formatWon } from '@/utils/format'
import ChartWithTable, { type ChartTableRow } from './ChartWithTable.vue'
import { monthEndText, monthText } from './balancePoints'
import { CHART_TEXT as T } from './chartText'

const props = defineProps<{ points: readonly MonthlyBalance[] }>()

const last = computed(() => props.points[props.points.length - 1])
const rows = computed<ChartTableRow[]>(() =>
  props.points.map((p) => ({ key: p.month, name: monthText(p.month), value: formatWon(p.endBalance), negative: p.endBalance < 0 })),
)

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
    <ChartWithTable :caption="T.monthEndBalance" :columns="[T.month, T.monthEndBalance]" :rows="rows" :failed="failed">
      <component :is="canvas" v-if="canvas" :points="points" @failed="failed = true" />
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
