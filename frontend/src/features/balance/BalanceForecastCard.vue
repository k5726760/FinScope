<script setup lang="ts">
// 예상 잔액 차트 카드. 매월 말 잔액만 그리고, 월중 소진일·부족일은 그 달의 세로 점선과 표의 같은 문구로 알린다(D3·D5).
import { computed, ref } from 'vue'
import AnalysisWaitCard from '@/components/analysis/AnalysisWaitCard.vue'
import BalanceChart from '@/components/charts/BalanceChart.vue'
import type { RunwayResponse } from '@/api/types'
import type { Outcome } from '@/composables/analysisOutcome'
import type { WaitPhase } from '@/composables/useAnalysisWaitCoordinator'
import CardFailure from '@/features/home/CardFailure.vue'
import HomeCard from '@/features/home/HomeCard.vue'
import type { Failable } from '@/features/home/display'
import { HOME_TEXT as H } from '@/features/home/texts'
import RangeTabs from './RangeTabs.vue'
import { longEventLabel, lowEventOf, markerOf, SHORT_RANGE_POINTS } from './outlook'
import { BALANCE_TEXT as T } from './texts'

const props = defineProps<{
  outcome: Outcome
  runway: RunwayResponse | null
  phase: WaitPhase
  requesting: boolean
  /** 다시 시도해도 같은 결과일 때(데이터 부족·금액 범위 초과)의 서버 문구 */
  serverMessage: string | null
  failure: Failable | null
}>()
defineEmits<{ check: []; retry: [] }>()

const all = ref(false)
const points = computed(() => {
  const balances = props.runway?.monthlyBalances ?? []
  return all.value ? balances : balances.slice(0, SHORT_RANGE_POINTS)
})
const event = computed(() => (props.runway ? lowEventOf(props.runway) : null))
const inRange = computed(() => points.value.some((p) => p.month === event.value?.date.slice(0, 7)))
const markers = computed(() => (event.value && inRange.value ? [markerOf(event.value)] : []))
const loading = computed(() => props.outcome === 'loading' || props.outcome === 'session')
</script>

<template>
  <HomeCard id="balance-chart" :title="T.chart" :state="outcome" :busy="outcome === 'waiting' && phase !== 'stopped'">
    <template v-if="outcome === 'ready' && runway">
      <div class="forecast__bar">
        <p class="forecast__basis"><span>{{ T.monthEndOnly }}</span> <span>{{ T.savingsNotDeducted }}</span></p>
        <RangeTabs :all="all" @change="all = $event" />
      </div>
      <p v-if="event && !inRange" class="forecast__beyond">{{ T.beyondRange(longEventLabel(event)) }}</p>
      <BalanceChart class="forecast__chart" :points="points" long :markers="markers" />
    </template>
    <AnalysisWaitCard v-else-if="outcome === 'waiting'" :phase="phase" :requesting="requesting" @check="$emit('check')" />
    <div v-else class="home-card__state" :class="{ forecast__loading: loading }">
      <p v-if="loading" class="home-card__loading">{{ H.loading }}</p>
      <p v-else-if="serverMessage" class="home-card__message">{{ serverMessage }}</p>
      <CardFailure v-else-if="failure" :title="H.outlookFailed" :source="failure" @retry="$emit('retry')" />
      <p v-else class="home-card__message">{{ H.outlookFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.forecast__bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px 16px;
}

.forecast__basis {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  word-break: keep-all;
}

/* 두 문장을 문장 단위로 나눈다. */
.forecast__basis span {
  display: inline-block;
}

.forecast__beyond {
  margin-top: 8px;
  color: var(--c-danger);
  font-size: var(--fs-sm);
  font-weight: var(--fw-medium);
  word-break: keep-all;
}

.forecast__chart {
  --chart-height: 340px;

  margin-top: 10px;
}

/* 불러오는 동안 결과와 같은 높이를 잡아 아래 내용이 밀리지 않게 한다. */
.forecast__loading {
  min-height: 474px;
}

@media (max-width: 760px) {
  .forecast__chart {
    --chart-height: 220px;
  }

  .forecast__loading {
    min-height: 382px;
  }
}
</style>
