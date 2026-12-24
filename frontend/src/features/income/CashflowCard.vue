<script setup lang="ts">
// 월 순현금흐름 비교(확정 시안 05-income): 기존·변경·차이. 세 값 모두 시뮬레이션 응답 하나에서 온 서버 값이다.
import { computed } from 'vue'
import type { IncomeSimulationResponse } from '@/api/types'
import { fitRatio } from '@/features/home/display'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { formatWon } from '@/utils/format'
import { INCOME_TEXT as T } from './texts'

const props = defineProps<{ result: IncomeSimulationResponse }>()

const cells = computed(() => [
  { label: T.before, amount: props.result.currentNetCashflow },
  { label: T.after, amount: props.result.newNetCashflow },
  { label: T.difference, amount: props.result.incomeChange },
])
const tone = (v: number) => (v > 0 ? 'income' : v < 0 ? 'expense' : 'plain')
const style = computed(() => ({ '--fit': fitRatio(cells.value.map((c) => formatWon(c.amount, true))) }))
</script>

<template>
  <section class="card cashflow" aria-labelledby="income-cashflow">
    <h2 id="income-cashflow" class="cashflow__title">{{ T.cashflow }}</h2>
    <dl class="cashflow__grid" :style="style">
      <div v-for="c in cells" :key="c.label" class="cashflow__cell">
        <dt>{{ c.label }}</dt>
        <dd><KpiAmount :amount="c.amount" :tone="tone(c.amount)" show-plus /></dd>
      </div>
    </dl>
  </section>
</template>

<style scoped>
.cashflow {
  container: cashflow / inline-size;
  padding: 22px;
}

.cashflow__title {
  margin-bottom: 14px;
  font-size: 21px;
  font-weight: var(--fw-bold);
  letter-spacing: -0.4px;
}

.cashflow__grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  margin: 0;
}

.cashflow__cell {
  min-width: 0;
  padding: 0 20px;
}

.cashflow__cell:first-child {
  padding-left: 0;
}

.cashflow__cell + .cashflow__cell {
  border-left: 1px solid var(--c-line);
}

.cashflow__cell dt {
  color: var(--c-muted);
  font-size: 15px;
}

.cashflow__cell dd {
  margin: 4px 0 0;
  font-size: clamp(18px, calc((33.333cqi - 42px) / var(--fit)), 28px);
  font-weight: var(--fw-bold);
  line-height: 1.35;
}

@container cashflow (max-width: 520px) {
  .cashflow__grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .cashflow__cell,
  .cashflow__cell:first-child {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    justify-content: space-between;
    gap: 0 12px;
    padding: 11px 0;
  }

  .cashflow__cell + .cashflow__cell {
    border-top: 1px solid var(--c-line);
    border-left: 0;
  }

  .cashflow__cell dd {
    margin: 0 0 0 auto;
    font-size: 20px;
    text-align: right;
  }
}

@media (max-width: 760px) {
  .cashflow {
    padding: 17px 16px;
    border-radius: 10px;
  }

  .cashflow__title {
    margin-bottom: 6px;
    font-size: 18px;
  }
}
</style>
