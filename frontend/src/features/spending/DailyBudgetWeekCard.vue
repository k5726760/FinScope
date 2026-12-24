<script setup lang="ts">
// 예산 기준일까지 7일의 일일 예산(§6.2). 조회 기간과 관계없다. 남은 예산과 초과 여부는 서버 값이고 막대 폭만 화면에서 정한다.
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import type { DailyBudgetResponse } from '@/api/types'
import AnalysisWaitCard from '@/components/analysis/AnalysisWaitCard.vue'
import type { Outcome } from '@/composables/analysisOutcome'
import type { WaitPhase } from '@/composables/useAnalysisWaitCoordinator'
import CardFailure from '@/features/home/CardFailure.vue'
import HomeCard from '@/features/home/HomeCard.vue'
import QualityNote from '@/features/home/QualityNote.vue'
import { budgetView, type Failable, type QualityNotes } from '@/features/home/display'
import { HOME_TEXT as H } from '@/features/home/texts'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { rangeLabel } from '@/features/transactions/period'
import { formatLocalDate, formatWon } from '@/utils/format'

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
const range = computed(() => {
  const days = props.budget?.days
  return days ? rangeLabel({ from: days[0]!.date, to: days[days.length - 1]!.date }) : ''
})
/** 막대는 예산이 0원보다 클 때만 그린다. 초과 여부는 서버 값으로만 정한다. */
const days = computed(() => {
  const b = props.budget
  if (!b) return []
  const budget = b.dailyBudget
  return b.days.map((d) => ({
    ...d,
    bar: budget === null || budget === 0 ? null : d.exceeded ? 100 : Math.min(1, Math.max(0, d.variableSpent / budget)) * 100,
    allUsed: budget !== null && budget > 0 && d.remaining === 0 && d.exceeded === false,
  }))
})
</script>

<template>
  <HomeCard id="spending-budget" :title="H.budget" :state="outcome" :busy="outcome === 'waiting' && phase !== 'stopped'">
    <div v-if="outcome === 'ready' && budget && view" class="week">
      <p class="week__range num"><span>{{ range }}</span><span v-if="view.basis"> · {{ view.basis }}</span></p>
      <template v-if="view.state === 'unavailable'">
        <p class="home-card__message">{{ H.budgetUnavailable }}</p>
        <p v-if="view.reason" class="week__reason">{{ view.reason }}</p>
      </template>
      <dl v-else class="week__budget"><dt>{{ H.budget }}</dt><dd><KpiAmount :amount="budget.dailyBudget ?? 0" /></dd></dl>
      <ol class="week__list">
        <li v-for="d in days" :key="d.date" class="week__day">
          <p class="week__date num">{{ formatLocalDate(d.date) }}</p>
          <dl class="week__amounts">
            <div><dt>{{ H.budgetSpent }}</dt><dd class="num">{{ formatWon(d.variableSpent) }}</dd></div>
            <div v-if="d.remaining !== null">
              <dt>{{ H.budgetRemaining }}</dt>
              <dd class="num" :class="{ week__minus: d.remaining < 0 }">{{ formatWon(d.remaining) }}</dd>
            </div>
          </dl>
          <div v-if="d.bar !== null" class="week__track" aria-hidden="true">
            <div :class="{ week__over: d.exceeded }" :style="{ width: `${d.bar}%` }"></div>
          </div>
          <p v-if="d.exceeded" class="week__state week__minus">{{ H.budgetExceeded }}</p>
          <p v-else-if="d.allUsed" class="week__state">{{ H.budgetAllUsed }}</p>
        </li>
      </ol>
      <QualityNote :notes="notes" />
    </div>
    <AnalysisWaitCard v-else-if="outcome === 'waiting'" :phase="phase" :requesting="requesting" @check="$emit('check')" />
    <div v-else class="home-card__state">
      <p v-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ H.loading }}</p>
      <template v-else-if="outcome === 'profileRequired'">
        <p class="home-card__message">{{ H.profileRequired }}</p>
        <RouterLink to="/finance" class="week__register">{{ H.registerProfile }}</RouterLink>
      </template>
      <p v-else-if="outcome === 'insufficientData'" class="home-card__message">{{ serverMessage }}</p>
      <CardFailure v-else-if="failure" :title="H.budgetFailed" :source="failure" @retry="$emit('retry')" />
      <p v-else class="home-card__message">{{ H.budgetFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.week {
  container: spending-week / inline-size;
  word-break: keep-all;
}

.week__range {
  margin: -6px 0 14px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.week__range span {
  display: inline-block;
  white-space: pre;
}

.week__reason {
  margin-top: 4px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.week__budget {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 0 12px;
  margin: 0;
}

.week__budget dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.week__budget dd {
  margin: 0 0 0 auto;
  font-size: 21px;
  font-weight: var(--fw-bold);
}

.week__list {
  margin: 12px 0 0;
  padding: 0;
  list-style: none;
}

.week__day {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: 6px 12px;
  align-items: start;
  padding: 10px 0;
  border-top: 1px solid #edf0f4;
  font-size: var(--fs-sm);
}

.week__date {
  color: var(--c-body);
  white-space: nowrap;
}

.week__amounts {
  display: grid;
  gap: 2px;
  margin: 0;
}

.week__amounts div {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 0 8px;
}

.week__amounts dt {
  color: var(--c-muted);
}

.week__amounts dd {
  margin: 0;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
}

/* 날짜 옆에 금액이 다 들어가지 않는 폭: 모든 날의 날짜를 윗줄에 두고 라벨과 금액을 양 끝에 맞춘다. */
@container spending-week (max-width: 270px) {
  .week__day {
    grid-template-columns: minmax(0, 1fr);
    gap: 4px;
  }

  .week__amounts div {
    justify-content: space-between;
  }

  .week__amounts dd {
    margin-left: auto;
  }
}

.week__track {
  grid-column: 1 / -1;
  height: 6px;
  overflow: hidden;
  border-radius: 4px;
  background: #edf1f5;
}

.week__track div {
  height: 100%;
  border-radius: 4px;
  background: #5b91c7;
}

/* 초과는 색만으로 나타내지 않는다: 사선 무늬 + "예산 초과" 글자(홈 일일 예산과 같음). */
.week__track .week__over {
  background: repeating-linear-gradient(135deg, var(--c-expense) 0 6px, #c98a8a 6px 12px);
}

.week__state {
  grid-column: 1 / -1;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.week__minus,
.week__amounts .week__minus {
  color: var(--c-expense);
}

.week__register {
  scroll-margin: 84px 0 100px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: var(--touch-min);
  padding: 12px 19px;
  border-radius: var(--radius-control);
  background: var(--c-brand);
  color: #fff;
  font-weight: var(--fw-semibold);
  text-decoration: none;
  white-space: nowrap;
  justify-self: start;
}
</style>
