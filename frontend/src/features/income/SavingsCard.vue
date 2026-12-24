<script setup lang="ts">
// 저축 가능 여부와 추가 소비 가능 금액(D8). 추가 소비 금액은 소득이 늘어난 부분에서만 나온다(SPEC §3.E).
// 쓸 수 있는 금액만 보이지 않게 잔액 부족·소진 안내를 같은 카드에 함께 둔다.
import { computed } from 'vue'
import AppIcon from '@/components/base/AppIcon.vue'
import type { IncomeSimulationResponse } from '@/api/types'
import { outlookSentence } from '@/features/home/texts'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { formatWon } from '@/utils/format'
import { INCOME_TEXT as T } from './texts'

const props = defineProps<{ result: IncomeSimulationResponse }>()

const status = computed(() => {
  const r = props.result
  if (r.savingsStatus === 'NO_TARGET') return T.noTarget
  return r.savingsStatus === 'ACHIEVABLE' ? T.achievable : T.shortfall(formatWon(r.savingsShortfall))
})
const advice = computed(() => {
  const r = props.result
  const need = r.requiredExpenseReduction
  const out: string[] = []
  if (r.newMonthlyDeficit > 0) out.push(T.breakEven(formatWon(need.toBreakEven)))
  if (r.savingsStatus === 'NOT_ACHIEVABLE') {
    out.push(need.toMeetSavings > r.newRunway.longTermMonthlyExpense ? T.cannotReduce : T.reduce(formatWon(need.toMeetSavings)))
  }
  return out
})
const risk = computed(() => {
  const r = props.result.newRunway
  if (r.status === 'SUSTAINABLE') return null
  return r.status === 'CASH_SHORTAGE' ? T.riskShortage : outlookSentence(r)
})
</script>

<template>
  <section class="card savings" aria-labelledby="income-savings">
    <h2 id="income-savings" class="savings__title">{{ T.savings }}</h2>
    <p v-if="risk" class="savings__risk"><AppIcon name="alert" class="savings__icon" />{{ risk }}</p>
    <div class="savings__grid">
      <div class="savings__part">
        <p class="savings__status">{{ status }}</p>
        <p v-for="a in advice" :key="a" class="savings__help">{{ a }}</p>
      </div>
      <div class="savings__part">
        <h3 class="savings__name">{{ T.extra }}</h3>
        <dl class="savings__amounts">
          <div>
            <dt>{{ T.extraMonthly }}</dt>
            <dd><KpiAmount :amount="result.extraMonthlyBudget" /></dd>
          </div>
          <div>
            <dt>{{ T.extraDaily }}</dt>
            <dd><KpiAmount :amount="result.extraDailyBudget" /></dd>
          </div>
        </dl>
        <p class="savings__help">{{ T.extraHelp }}</p>
        <p v-if="result.extraMonthlyBudget > 0" class="savings__help">{{ T.extraCaution }}</p>
      </div>
    </div>
  </section>
</template>

<style scoped>
.savings {
  container: savings / inline-size;
  padding: 22px;
  word-break: keep-all;
}

.savings__title {
  margin-bottom: 14px;
  font-size: 21px;
  font-weight: var(--fw-bold);
  letter-spacing: -0.4px;
}

.savings__risk {
  display: flex;
  gap: 8px;
  align-items: flex-start;
  margin-bottom: 16px;
  padding: 12px 14px;
  border: 1px solid var(--c-line);
  border-radius: 8px;
  color: var(--c-danger);
  font-weight: var(--fw-semibold);
}

.savings__icon {
  flex: none;
  width: 20px;
  height: 20px;
  margin-top: 2px;
}

.savings__grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 18px 32px;
}

.savings__part {
  display: grid;
  align-content: start;
  gap: 6px;
  min-width: 0;
}

.savings__status {
  color: var(--c-ink);
  font-size: 17px;
  font-weight: var(--fw-semibold);
}

.savings__name {
  color: var(--c-body);
  font-size: 15px;
  font-weight: var(--fw-semibold);
}

.savings__help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  text-wrap: pretty;
}

.savings__amounts {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 28px;
  margin: 0;
}

.savings__amounts div {
  display: flex;
  gap: 8px;
  align-items: baseline;
  min-width: 0;
}

.savings__amounts dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  white-space: nowrap;
}

.savings__amounts dd {
  min-width: 0;
  margin: 0;
  font-size: 20px;
  font-weight: var(--fw-bold);
}

@container savings (max-width: 520px) {
  .savings__grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .savings__part + .savings__part {
    padding-top: 16px;
    border-top: 1px solid var(--c-line);
  }
}

@media (max-width: 760px) {
  .savings {
    padding: 17px 16px;
    border-radius: 10px;
  }

  .savings__title {
    font-size: 18px;
  }

  .savings__status {
    font-size: 16px;
  }
}
</style>
