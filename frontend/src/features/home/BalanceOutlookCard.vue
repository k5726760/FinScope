<script setup lang="ts">
// 홈 잔액 전망 카드. 상태 문장 1개와 기준 월부터 7개 월말 잔액 차트. 월중 부족·소진은 문장으로만 알린다.
import { computed } from 'vue'
import AnalysisWaitCard from '@/components/analysis/AnalysisWaitCard.vue'
import BalanceChart from '@/components/charts/BalanceChart.vue'
import type { RunwayResponse } from '@/api/types'
import type { Outcome } from '@/composables/analysisOutcome'
import type { WaitPhase } from '@/composables/useAnalysisWaitCoordinator'
import CardFailure from './CardFailure.vue'
import HomeCard from './HomeCard.vue'
import QualityNote from './QualityNote.vue'
import { HOME_BALANCE_MONTHS, type Failable, type QualityNotes } from './display'
import { HOME_TEXT as T, outlookSentence } from './texts'

const props = defineProps<{
  outcome: Outcome
  runway: RunwayResponse | null
  notes: QualityNotes
  phase: WaitPhase
  requesting: boolean
  /** 데이터 부족일 때 서버 문구 */
  serverMessage: string | null
  /** 이 카드에서 다시 시도할 수 있을 때만 */
  failure: Failable | null
}>()
defineEmits<{ check: []; retry: [] }>()

// 서버 값이 바뀔 때만 차트를 다시 그린다.
const points = computed(() => props.runway?.monthlyBalances.slice(0, HOME_BALANCE_MONTHS) ?? [])
</script>

<template>
  <HomeCard id="home-outlook" :title="T.outlook" :state="outcome" :busy="outcome === 'waiting' && phase !== 'stopped'" to="/balance" :link-text="T.detail">
    <template v-if="outcome === 'ready' && runway">
      <p class="outlook__sentence">{{ outlookSentence(runway) }}</p>
      <BalanceChart class="outlook__chart" :points="points" />
      <QualityNote :notes="notes" />
    </template>
    <AnalysisWaitCard v-else-if="outcome === 'waiting'" :phase="phase" :requesting="requesting" @check="$emit('check')" />
    <div v-else class="home-card__state" :class="{ outlook__loading: outcome === 'loading' || outcome === 'session' }">
      <p v-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ T.loading }}</p>
      <p v-else-if="outcome === 'profileRequired'" class="home-card__message">{{ T.profileRequired }}</p>
      <p v-else-if="outcome === 'insufficientData'" class="home-card__message">{{ serverMessage }}</p>
      <CardFailure v-else-if="failure" :title="T.outlookFailed" :source="failure" @retry="$emit('retry')" />
      <p v-else class="home-card__message">{{ T.outlookFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.outlook__sentence {
  color: var(--c-ink);
  font-size: 16px;
  font-weight: var(--fw-medium);
  word-break: keep-all;
  text-wrap: pretty;
}

.outlook__chart {
  margin-top: 12px;
}

/* 불러오는 동안만 결과(차트)에 가까운 높이를 잡아 아래 카드가 밀리지 않게 한다. 결과·실패·미등록 상태의 높이는 그대로다.
   PC는 정상 결과와 같은 높이(카드 446px), 모바일은 결과가 짧은 상태에서도 덜 당겨지도록 조금 낮게(카드 365px) 잡는다. */
.outlook__loading {
  min-height: 358px;
}

@media (max-width: 760px) {
  .outlook__sentence {
    font-size: 15px;
  }

  .outlook__loading {
    min-height: 287px;
  }
}
</style>
