<script setup lang="ts">
// 비교 결과: 적용한 조건, 6개월 뒤 예상 잔액, 변경 후 전망, 비교 차트. 서버가 준 값만 보여 준다.
// 두 전망의 기준이 같다고 확인된 경우(comparison = matched)에만 비교선을 그린다.
import { computed, ref } from 'vue'
import type { IncomeSimulationRequest, RunwayResponse } from '@/api/types'
import { monthEndText } from '@/components/charts/balancePoints'
import { CHART_TEXT as C } from '@/components/charts/chartText'
import OutlookFacts from '@/features/balance/OutlookFacts.vue'
import { balanceOf, longEventLabel, lowEventOf, markerOf, midMonthNote, outlookRows, SHORT_RANGE_POINTS, sixMonthsLater, type LowEvent } from '@/features/balance/outlook'
import { BALANCE_TEXT as B } from '@/features/balance/texts'
import CardFailure from '@/features/home/CardFailure.vue'
import QualityNote from '@/features/home/QualityNote.vue'
import { qualityNotes, type Failable } from '@/features/home/display'
import { outlookSentence } from '@/features/home/texts'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { formatWon } from '@/utils/format'
import CompareChart from './CompareChart.vue'
import { CYCLE_LABEL, INCOME_TEXT as T } from './texts'
import type { Comparison, Simulation } from './useIncomePage'

const props = defineProps<{
  simulation: Simulation
  submitted: IncomeSimulationRequest
  comparison: Comparison
  baseline: RunwayResponse | null
  baselineFailure: Failable
  /** 입력이 이 결과의 조건과 달라짐 */
  dirty: boolean
}>()
defineEmits<{ retryBaseline: [] }>()

const heading = ref<HTMLElement | null>(null)
defineExpose({ focus: () => heading.value?.focus() })

const r = computed(() => props.simulation.result)
const after = computed(() => r.value.newRunway)

const applied = computed(() => {
  const parts = [T.appliedIncome(formatWon(r.value.requestedMonthlyIncome)), T.appliedSavings(formatWon(r.value.targetSavings))]
  if (props.submitted.payCycle) parts.push(CYCLE_LABEL[props.submitted.payCycle])
  return parts.join(' · ')
})
/** 실제로 적용한 소득이 입력과 다르거나, 소득이 그대로이거나 0원일 때만 알린다. */
const appliedNote = computed(() => {
  const s = r.value
  if (s.expectedMonthlyIncome !== null) return T.expectedOnly(formatWon(s.expectedMonthlyIncome))
  if (s.effectiveMonthlyIncome !== s.requestedMonthlyIncome) return T.adjusted(formatWon(s.effectiveMonthlyIncome))
  return s.changeType === 'STOPPED' ? T.stopped : s.changeType === 'UNCHANGED' ? T.unchanged : null
})

const later = computed(() => {
  const month = sixMonthsLater(r.value.forecast.targetMonth)
  return { label: B.sixMonths(monthEndText(month)), amount: balanceOf(after.value.monthlyBalances, month) }
})
const sentence = computed(() => (after.value.status === 'SUSTAINABLE' ? T.sustainable : outlookSentence(after.value)))

const changed = computed(() => after.value.monthlyBalances.slice(0, SHORT_RANGE_POINTS))
const current = computed(() => {
  const months = new Set(changed.value.map((b) => b.month))
  return props.baseline?.monthlyBalances.filter((b) => months.has(b.month)) ?? []
})
const events = computed(() => {
  const list: { e: LowEvent; name: string }[] = []
  const before = props.baseline && lowEventOf(props.baseline)
  const next = lowEventOf(after.value)
  if (before) list.push({ e: before, name: C.currentIncome })
  if (next) list.push({ e: next, name: C.changedIncome })
  return list
})
const inRange = (e: LowEvent) => changed.value.some((b) => b.month === e.date.slice(0, 7))
const markers = computed(() => events.value.filter((x) => inRange(x.e)).map((x) => markerOf(x.e, `${x.name} `)))
const beyond = computed(() => events.value.filter((x) => !inRange(x.e)).map((x) => `${x.name} ${longEventLabel(x.e)}`))
</script>

<template>
  <section class="card result" aria-labelledby="income-result">
    <h2 id="income-result" ref="heading" class="result__title" tabindex="-1">{{ T.result }}</h2>
    <p v-if="dirty" class="result__dirty">{{ T.changed }}</p>
    <p class="result__applied num"><span class="result__applied-name">{{ T.applied }}</span> {{ applied }}</p>
    <p v-if="appliedNote" class="result__applied num">{{ appliedNote }}</p>
    <dl class="result__later">
      <dt>{{ later.label }}</dt>
      <dd>
        <KpiAmount v-if="later.amount !== null" :amount="later.amount" :tone="later.amount < 0 ? 'expense' : 'plain'" />
      </dd>
    </dl>
    <OutlookFacts :sentence="sentence" :note="midMonthNote(after)" :rows="outlookRows(after)" />

    <div class="result__chart">
      <template v-if="comparison === 'matched' && baseline">
        <p class="result__basis"><span>{{ B.monthEndOnly }}</span> <span>{{ B.savingsNotDeducted }}</span></p>
        <CompareChart :current="current" :changed="changed" :markers="markers" />
        <p v-for="b in beyond" :key="b" class="result__beyond">{{ b }}</p>
      </template>
      <CardFailure v-else-if="comparison === 'unavailable'" :title="T.baselineFailed" :source="baselineFailure" @retry="$emit('retryBaseline')" />
      <p v-else-if="comparison === 'mismatch'" class="result__message" role="status">{{ T.mismatch }}</p>
      <p v-else class="result__basis home-card__loading">{{ T.checking }}</p>
    </div>
    <QualityNote :notes="qualityNotes(r.forecast)" />
  </section>
</template>

<style scoped>
.result {
  padding: 22px;
  word-break: keep-all;
}

.result__title {
  min-height: 28px;
  margin-bottom: 8px;
  font-size: 21px;
  font-weight: var(--fw-bold);
  letter-spacing: -0.4px;
  scroll-margin: 84px 0 100px;
}

.result__title:focus:not(:focus-visible) {
  outline: none;
}

.result__dirty {
  margin-bottom: 10px;
  padding: 10px 14px;
  border: 1px solid var(--c-line);
  border-left: 4px solid var(--c-warn);
  border-radius: 8px;
  color: var(--c-warn);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.result__applied {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  overflow-wrap: anywhere;
}

.result__applied-name {
  color: var(--c-body);
  font-weight: var(--fw-semibold);
}

.result__later {
  margin: 16px 0 12px;
}

.result__later dt {
  color: var(--c-muted);
  font-size: 15px;
}

.result__later dd {
  margin: 0;
  font-size: 32px;
  font-weight: var(--fw-bold);
  line-height: 1.35;
}

/* 비교 가능 여부를 확인하는 동안에도 차트 자리를 둔다. */
.result__chart {
  --chart-height: 300px;

  display: grid;
  gap: 8px;
  align-content: start;
  min-height: 414px;
  margin-top: 18px;
}

.result__basis {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.result__basis span {
  display: inline-block;
}

.result__beyond {
  color: var(--c-body);
  font-size: var(--fs-sm);
}

.result__message {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  text-wrap: pretty;
}

@media (max-width: 760px) {
  .result {
    padding: 17px 16px;
    border-radius: 10px;
  }

  .result__title {
    font-size: 18px;
  }

  .result__later dd {
    font-size: 26px;
  }

  .result__chart {
    --chart-height: 220px;

    min-height: 334px;
  }
}
</style>
