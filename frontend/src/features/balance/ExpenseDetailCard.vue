<script setup lang="ts">
// 예상 지출 상세(D1). 처음 펼칠 때만 조회한다. 고정비를 구분할 수 없는 응답을 0원이나 "없음"으로 바꾸지 않는다.
import { computed, ref } from 'vue'
import AnalysisWaitCard from '@/components/analysis/AnalysisWaitCard.vue'
import type { ForecastResponse } from '@/api/types'
import { monthText } from '@/components/charts/balancePoints'
import type { Outcome } from '@/composables/analysisOutcome'
import type { WaitPhase } from '@/composables/useAnalysisWaitCoordinator'
import CardFailure from '@/features/home/CardFailure.vue'
import QualityNote from '@/features/home/QualityNote.vue'
import { NO_NOTES, qualityNotes, withoutShown, type Failable, type QualityNotes } from '@/features/home/display'
import { HOME_TEXT as H } from '@/features/home/texts'
import { useKeepFocus } from '@/features/home/useKeepFocus'
import { formatWon } from '@/utils/format'
import { formatDecimalWon } from './outlook'
import { BALANCE_TEXT as T } from './texts'

const props = defineProps<{
  outcome: Outcome
  forecast: ForecastResponse | null
  phase: WaitPhase
  requesting: boolean
  serverMessage: string | null
  failure: Failable | null
  /** 전망 요약에서 이미 보여 준 품질 안내 */
  shownNotes: QualityNotes
}>()
const emit = defineEmits<{ open: []; check: []; retry: [] }>()

const open = ref(false)
const root = ref<HTMLElement | null>(null)
const button = ref<HTMLButtonElement | null>(null)
useKeepFocus(root, () => button.value, () => props.outcome)

function toggle(): void {
  open.value = !open.value
  if (open.value) emit('open')
}

const rows = computed(() => {
  const f = props.forecast
  if (!f) return []
  const average = f.variableDailyAverage ?? f.totalDailyAverage
  return [
    { label: T.predicted(monthText(f.quality.targetMonth)), value: f.predictedMonthlyExpense === null ? H.kpiUnknown : formatWon(f.predictedMonthlyExpense) },
    { label: T.longTermExpense, value: formatWon(f.longTermMonthlyExpense) },
    { label: T.fixedTotal, value: f.fixedMonthlyTotal === null ? T.fixedUnknown : formatWon(f.fixedMonthlyTotal) },
    { label: f.variableDailyAverage === null ? T.totalAverage : T.variableAverage, value: average === null ? H.kpiUnknown : formatDecimalWon(average) },
  ]
})
const notes = computed(() => withoutShown(props.forecast ? qualityNotes(props.forecast.quality) : NO_NOTES, props.shownNotes))
</script>

<template>
  <section ref="root" class="card detail" aria-labelledby="balance-detail">
    <h2 class="detail__heading">
      <button id="balance-detail" ref="button" type="button" class="detail__toggle" :aria-expanded="open" aria-controls="balance-detail-body" @click="toggle">
        {{ T.detail }}<span class="detail__arrow" :class="{ 'detail__arrow--open': open }" aria-hidden="true"></span>
      </button>
    </h2>
    <div v-show="open" id="balance-detail-body" class="detail__body">
      <template v-if="outcome === 'ready' && forecast">
        <dl class="detail__rows">
          <div v-for="r in rows" :key="r.label" class="detail__row">
            <dt>{{ r.label }}</dt>
            <dd class="num">{{ r.value }}</dd>
          </div>
        </dl>
        <div v-if="forecast.fixedBreakdownAvailable" class="detail__fixed">
          <h3 class="detail__sub">{{ T.fixedList }}</h3>
          <ul v-if="forecast.fixedSchedule.length > 0" class="detail__list">
            <li v-for="(f, i) in forecast.fixedSchedule" :key="i">
              <span class="detail__name">{{ f.name }}</span>
              <span class="detail__day num">{{ T.billingDay(f.billingDay) }}</span>
              <span class="detail__amount num">{{ formatWon(f.amount) }}</span>
            </li>
          </ul>
          <p v-else class="detail__none">{{ T.fixedNone }}</p>
        </div>
        <QualityNote :notes="notes" />
      </template>
      <AnalysisWaitCard v-else-if="outcome === 'waiting'" :phase="phase" :requesting="requesting" @check="$emit('check')" />
      <div v-else class="home-card__state">
        <p v-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ H.loading }}</p>
        <p v-else-if="serverMessage" class="home-card__message">{{ serverMessage }}</p>
        <CardFailure v-else-if="failure" :title="T.detailFailed" :source="failure" @retry="$emit('retry')" />
      </div>
    </div>
  </section>
</template>

<style scoped>
.detail {
  padding: 8px 22px;
}

.detail__heading {
  margin: 0;
  font-size: 18px;
}

.detail__toggle {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  min-height: 52px;
  padding: 0;
  border: 0;
  background: none;
  color: var(--c-ink);
  font-size: 18px;
  font-weight: var(--fw-bold);
  letter-spacing: -0.4px;
  text-align: left;
  cursor: pointer;
  scroll-margin: 84px 0 100px;
}

.detail__arrow {
  width: 9px;
  height: 9px;
  margin: -4px 4px 0 0;
  border-right: 2px solid var(--c-muted);
  border-bottom: 2px solid var(--c-muted);
  transform: rotate(45deg);
}

.detail__arrow--open {
  margin-top: 6px;
  transform: rotate(-135deg);
}

.detail__body {
  padding: 6px 0 16px;
  word-break: keep-all;
}

.detail__rows {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 40px;
  margin: 0;
}

.detail__row {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 2px 16px;
  padding: 12px 0;
  border-bottom: 1px solid var(--c-line);
}

.detail__row dt,
.detail__day {
  color: var(--c-muted);
  font-size: 15px;
}

.detail__row dd {
  min-width: 0;
  margin: 0 0 0 auto;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  text-align: right;
  overflow-wrap: anywhere;
}

.detail__sub {
  margin: 20px 0 4px;
  font-size: 16px;
  font-weight: var(--fw-semibold);
}

.detail__list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.detail__list li {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto minmax(110px, auto);
  gap: 2px 16px;
  align-items: baseline;
  padding: 10px 0;
  border-bottom: 1px solid var(--c-line);
}

.detail__name {
  overflow-wrap: anywhere;
}

.detail__amount {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  text-align: right;
}

.detail__none {
  color: var(--c-muted);
}

@media (max-width: 760px) {
  .detail {
    padding: 6px 16px;
    border-radius: 10px;
  }

  .detail__rows {
    grid-template-columns: minmax(0, 1fr);
  }

  /* 이름과 금액을 한 줄에, 결제일은 이름 아래에 둔다. */
  .detail__list li {
    grid-template-columns: minmax(0, 1fr) auto;
  }

  .detail__amount {
    grid-row: 1;
    grid-column: 2;
  }

  .detail__day {
    grid-row: 2;
    font-size: 13px;
  }
}
</style>
