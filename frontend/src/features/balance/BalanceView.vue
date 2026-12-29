<script setup lang="ts">
// 잔액 전망(P7_FINAL_UI_SPEC B01 §6.4, 확정 시안 04-balance). 조회와 대기는 useBalancePage가 맡고 여기서는 나눠 보여 준다.
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { isApiError } from '@/api/errors'
import { waitMessage } from '@/components/analysis/waitText'
import type { Outcome } from '@/composables/analysisOutcome'
import CardFailure from '@/features/home/CardFailure.vue'
import { NO_NOTES, qualityNotes, type Failable } from '@/features/home/display'
import { HOME_TEXT as H } from '@/features/home/texts'
import '@/features/home/home.css'
import BalanceForecastCard from './BalanceForecastCard.vue'
import BalanceKpi from './BalanceKpi.vue'
import ExpenseDetailCard from './ExpenseDetailCard.vue'
import OutlookSummaryCard from './OutlookSummaryCard.vue'
import RegisterProfile from './RegisterProfile.vue'
import { fixedMessage } from './failure'
import { useBalancePage } from './useBalancePage'

const page = useBalancePage()
const { profile, runway, forecast, outcomes, forecastOutcome, overall, wait } = page

const required = computed(() => outcomes.value.profile === 'profileRequired' || outcomes.value.runway === 'profileRequired')
const phase = computed(() => wait.phase.value)
/** 결과가 있거나 처음 불러오는 동안에는 차트 옆에 요약을 둔다. */
const withSummary = computed(() => ['ready', 'loading', 'session'].includes(outcomes.value.runway))

/** 요약 카드에 나온 품질 안내. 아래 예상 지출 상세에서 되풀이하지 않는다. */
const summaryNotes = computed(() => (runway.data ? qualityNotes(runway.data.forecast) : NO_NOTES))

const FAILED: readonly Outcome[] = ['failed', 'limited', 'maintenance']
const allFailed = computed(() => overall.value === 'totalFailure')
function failureOf(outcome: Outcome, r: Failable): Failable | null {
  return !allFailed.value && FAILED.includes(outcome) ? r : null
}
const failureBox = ref<HTMLElement | null>(null)
async function retryAll(): Promise<void> {
  const held = failureBox.value?.contains(document.activeElement) === true
  void page.start()
  await nextTick()
  if (held && document.activeElement === document.body) document.getElementById('main')?.focus({ preventScroll: true })
}

const done = ref(false)
watch(
  () => [outcomes.value.runway, forecastOutcome.value],
  (now, before) => {
    if (now.some((o, i) => o === 'ready' && before[i] === 'waiting')) done.value = true
  },
)
/** 화면 읽기 프로그램 알림: 분석 대기와 완료 */
const announcement = computed(() => {
  if (outcomes.value.runway === 'waiting' || forecastOutcome.value === 'waiting') {
    const m = waitMessage(phase.value)
    return `${m.title} ${m.detail}`
  }
  return done.value ? H.waitDone : ''
})
const limited = computed(() => (isApiError(profile.error) && profile.error.status === 503 ? profile : runway))

onMounted(page.start)
</script>

<template>
  <div class="balance-page">
    <p class="visually-hidden" role="status">{{ announcement }}</p>
    <RegisterProfile v-if="required" />
    <template v-else>
      <div v-if="allFailed" ref="failureBox" class="balance-page__failure">
        <CardFailure :source="limited" @retry="retryAll" />
      </div>
      <BalanceKpi
        :profile-outcome="outcomes.profile"
        :runway-outcome="outcomes.runway"
        :profile="profile.data?.profile ?? null"
        :runway="runway.data"
        :failure="failureOf(outcomes.profile, profile)"
        @retry="page.start"
      />
      <div class="balance-page__grid" :class="{ 'balance-page__grid--single': !withSummary }">
        <BalanceForecastCard
          :outcome="outcomes.runway"
          :runway="runway.data"
          :phase="phase"
          :requesting="runway.requesting"
          :server-message="fixedMessage(runway.error)"
          :failure="failureOf(outcomes.runway, runway)"
          @check="runway.check"
          @retry="runway.load"
        />
        <OutlookSummaryCard v-if="withSummary" :runway="runway.data" />
      </div>
      <ExpenseDetailCard
        v-if="outcomes.runway === 'ready' || outcomes.runway === 'loading'"
        :outcome="forecastOutcome"
        :forecast="forecast.data"
        :phase="phase"
        :requesting="forecast.requesting"
        :server-message="fixedMessage(forecast.error)"
        :failure="FAILED.includes(forecastOutcome) ? forecast : null"
        :shown-notes="summaryNotes"
        @open="page.openForecast"
        @check="forecast.check"
        @retry="forecast.load"
      />
    </template>
  </div>
</template>

<style scoped>
.balance-page {
  display: grid;
  gap: 18px;
  min-width: 0;
}

.balance-page__failure {
  padding: 20px 22px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  word-break: keep-all;
}

/* 확정 시안의 차트 755 : 요약 466 비율. */
.balance-page__grid {
  display: grid;
  grid-template-columns: minmax(0, 755fr) minmax(0, 466fr);
  gap: 18px;
}

.balance-page__grid--single {
  grid-template-columns: minmax(0, 1fr);
}

@media (max-width: 1150px) {
  .balance-page__grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

@media (max-width: 760px) {
  .balance-page,
  .balance-page__grid {
    gap: 14px;
  }
}
</style>
