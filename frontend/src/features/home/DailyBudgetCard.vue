<script setup lang="ts">
// 홈 일일 예산 카드(P7_FINAL_UI_SPEC §6.2). 남은 예산과 초과 여부는 서버 값이고 막대 폭만 화면에서 정한다.
import { computed } from 'vue'
import AnalysisWaitCard from '@/components/analysis/AnalysisWaitCard.vue'
import type { DailyBudgetResponse } from '@/api/types'
import type { Outcome } from '@/composables/analysisOutcome'
import type { WaitPhase } from '@/composables/useAnalysisWaitCoordinator'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { formatWon } from '@/utils/format'
import CardFailure from './CardFailure.vue'
import HomeCard from './HomeCard.vue'
import QualityNote from './QualityNote.vue'
import { budgetView, fitRatio, type Failable, type QualityNotes } from './display'
import { HOME_TEXT as T } from './texts'

const props = defineProps<{
  outcome: Outcome
  budget: DailyBudgetResponse | null
  notes: QualityNotes
  phase: WaitPhase
  requesting: boolean
  serverMessage: string | null
  failure: Failable | null
}>()
defineEmits<{ check: []; retry: [] }>()

const view = computed(() => (props.budget ? budgetView(props.budget) : null))
const remaining = computed(() => view.value?.remaining ?? 0)
const fit = computed(() => fitRatio([formatWon(remaining.value)]))
</script>

<template>
  <HomeCard id="home-budget" :title="view?.title ?? T.budget" :state="outcome" :busy="outcome === 'waiting' && phase !== 'stopped'">
    <div v-if="outcome === 'ready' && view" class="budget">
      <p v-if="view.basis" class="budget__basis num">{{ view.basis }}</p>
      <template v-if="view.state === 'unavailable'">
        <div class="budget__none">
          <p class="home-card__message">{{ T.budgetUnavailable }}</p>
          <p v-if="view.reason" class="budget__reason">{{ view.reason }}</p>
        </div>
        <dl class="budget__amounts">
          <div class="budget__item"><dt>{{ T.budgetSpent }}</dt><dd><KpiAmount :amount="view.spent" /></dd></div>
        </dl>
      </template>
      <template v-else>
        <dl class="budget__main">
          <dt class="budget__label">{{ T.budgetRemaining }}</dt>
          <dd class="budget__remaining" :style="{ '--fit': fit }"><KpiAmount :amount="remaining" :tone="remaining < 0 ? 'expense' : 'plain'" /></dd>
        </dl>
        <div v-if="view.barWidth !== null" class="budget__track" aria-hidden="true">
          <div class="budget__fill" :class="{ 'budget__fill--over': view.state === 'exceeded' }" :style="{ width: `${view.barWidth}%` }"></div>
        </div>
        <p v-if="view.state === 'exceeded'" class="budget__over">{{ T.budgetExceeded }}</p>
        <p v-else-if="view.state === 'allUsed'" class="budget__used">{{ T.budgetAllUsed }}</p>
        <dl class="budget__amounts">
          <div class="budget__item"><dt>{{ T.budget }}</dt><dd><KpiAmount :amount="view.dailyBudget ?? 0" /></dd></div>
          <div class="budget__item"><dt>{{ T.budgetSpent }}</dt><dd><KpiAmount :amount="view.spent" /></dd></div>
        </dl>
      </template>
      <QualityNote :notes="notes" />
    </div>
    <AnalysisWaitCard v-else-if="outcome === 'waiting'" :phase="phase" :requesting="requesting" @check="$emit('check')" />
    <div v-else class="home-card__state">
      <p v-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ T.loading }}</p>
      <p v-else-if="outcome === 'profileRequired'" class="home-card__message">{{ T.profileRequired }}</p>
      <p v-else-if="outcome === 'insufficientData'" class="home-card__message">{{ serverMessage }}</p>
      <CardFailure v-else-if="failure" :title="T.budgetFailed" :source="failure" @retry="$emit('retry')" />
      <p v-else class="home-card__message">{{ T.budgetFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.budget {
  min-height: 222px;
  container: home-budget / inline-size;
  word-break: keep-all;
}

.budget__basis {
  margin: -6px 0 14px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.budget__main,
.budget__amounts,
.budget dd {
  margin: 0;
}

.budget__label,
.budget__item dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.budget__remaining {
  font-size: clamp(20px, calc(100cqi / var(--fit)), 29px);
  font-weight: var(--fw-bold);
  line-height: 1.45;
}

.budget__track {
  height: 10px;
  margin-top: 14px;
  overflow: hidden;
  border-radius: 6px;
  background: #edf1f5;
}

.budget__fill {
  height: 100%;
  border-radius: 6px;
  background: #5b91c7;
}

/* 초과는 색만으로 나타내지 않는다: 사선 무늬 + "예산 초과" 글자. */
.budget__fill--over {
  background: repeating-linear-gradient(135deg, var(--c-expense) 0 6px, #c98a8a 6px 12px);
}

.budget__over,
.budget__used {
  margin-top: 8px;
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.budget__over {
  color: var(--c-expense);
}

.budget__used {
  color: var(--c-ink);
}

/* 두 금액이 한 줄에 들어가면 반씩, 길면 한 줄에 하나씩. */
.budget__amounts {
  display: flex;
  flex-wrap: wrap;
  gap: 12px 10px;
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px solid var(--c-line);
}

.budget__item {
  flex: 1 1 auto;
  min-width: calc(50% - 5px);
}

.budget__item dd {
  font-size: 21px;
  font-weight: var(--fw-bold);
  line-height: 1.4;
}

.budget__none {
  display: grid;
  gap: 4px;
}

.budget__reason {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

@media (max-width: 760px) {
  .budget {
    min-height: 208px;
  }

  .budget__item dd {
    font-size: 19px;
  }
}
</style>
