<script setup lang="ts">
// 소비 분석(P7_FINAL_UI_SPEC S01, 확정 시안 03-spending). 조회와 대기는 useSpendingPage가 맡고 여기서는 나눠 보여 준다.
// - 고른 기간은 주소(?period=)에 남겨 새로고침과 뒤로·앞으로 가기에도 유지한다. 쓸 수 없는 값이면 이번 달이다(D7).
// - 월별 비교는 기간의 마지막 달까지 6개월이고, 일일 예산은 기간과 관계없이 예산 기준일까지 7일이다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { SPENDING_PERIODS } from '@/api/endpoints/spending'
import { isApiError } from '@/api/errors'
import type { SpendingPeriod } from '@/api/types'
import { waitMessage } from '@/components/analysis/waitText'
import type { Outcome } from '@/composables/analysisOutcome'
import { useRetryAfter } from '@/composables/useRetryAfter'
import CardFailure from '@/features/home/CardFailure.vue'
import { NO_NOTES, qualityNotes, withoutShown, type Failable } from '@/features/home/display'
import { HOME_TEXT as H } from '@/features/home/texts'
import '@/features/home/home.css'
import { periodFromQuery } from '@/features/transactions/filters'
import { PERIOD_OPTIONS, rangeLabel } from '@/features/transactions/period'
import { formatWon } from '@/utils/format'
import AnomalyCard from './AnomalyCard.vue'
import CategoryCard from './CategoryCard.vue'
import DailyBudgetWeekCard from './DailyBudgetWeekCard.vue'
import MonthlySpendingCard from './MonthlySpendingCard.vue'
import SpendingTotalCard from './SpendingTotalCard.vue'
import { SPENDING_TEXT as T } from './texts'
import { useSpendingPage } from './useSpendingPage'

const route = useRoute()
const router = useRouter()
const ownPath = route.path
const fromRoute = (): SpendingPeriod => periodFromQuery(route.query.period) ?? 'THIS_MONTH'

const page = useSpendingPage(fromRoute())
const { period, spending, anomalies, budget, outcomes, overall, wait, items, hasMore, moreLoading, moreFailure } = page
const options = PERIOD_OPTIONS.filter((o): o is { value: SpendingPeriod; label: string } => SPENDING_PERIODS.some((p) => p === o.value))

// ── 기간 ──
/** 서버가 정한 재요청 제한 동안에는 기간도 바꾸지 않는다(거래 내역과 같은 정책). */
const limit = useRetryAfter()
watch(
  () => [spending.value.error, anomalies.value.error, moreFailure.error],
  () => limit.start(Math.max(spending.value.blockedSeconds(), anomalies.value.blockedSeconds(), moreFailure.blockedSeconds())),
)
const changed = ref(false)

function choose(next: SpendingPeriod): void {
  if (next === period.value || limit.active.value) return
  changed.value = true
  page.setPeriod(next)
  void router.push({ path: ownPath, query: { period: next } })
}
/** 뒤로·앞으로 가기. 다른 화면으로 나가는 이동의 주소는 읽지 않는다. */
watch(
  () => route.fullPath,
  () => {
    if (route.path === ownPath) page.setPeriod(fromRoute())
  },
)

// ── 처음 여는 동안의 자리 ──
/**
 * 총 소비 결과가 오기 전에는 그 아래 카드의 위치가 정해지지 않는다. 처음 한 번, 아직 불러오는 중인 아래쪽 카드는
 * 자리만 두고 그리지 않아 결과가 올 때 화면이 밀리지 않게 한다. 먼저 도착한 결과는 바로 보여 준다.
 */
const opened = ref(false)
watch(
  () => outcomes.value.spending,
  (now) => {
    if (now !== 'loading' && now !== 'session') opened.value = true
  },
  { flush: 'sync' },
)
const held = (outcome: Outcome) => ({ 'spending-page__held': !opened.value && outcome === 'loading' })

// ── 실패 ──
const allFailed = computed(() => overall.value === 'totalFailure')
const FAILED: readonly Outcome[] = ['failed', 'limited', 'maintenance']
/** 그 카드에서 다시 시도할 수 있는 실패만 넘긴다. 모두 실패했으면 화면 위에서 한 번만 다시 시도한다. */
function failureOf(outcome: Outcome, r: Failable): Failable | null {
  return !allFailed.value && FAILED.includes(outcome) ? r : null
}
/** 결과를 보여 주는 중에 다시 확인하다 실패함. */
function recheckOf(r: Failable & { status: string }): Failable | null {
  return r.status === 'success' && r.error !== null ? r : null
}
const allFailure = computed<Failable | null>(() => {
  if (!allFailed.value) return null
  const o = outcomes.value
  const list = [
    { outcome: o.spending, r: spending.value },
    { outcome: o.anomalies, r: anomalies.value },
    { outcome: o.budget, r: budget },
  ]
  return (list.find((x) => x.outcome === 'maintenance') ?? list.find((x) => x.outcome === 'limited') ?? list[0]!).r
})
const failureBox = ref<HTMLElement | null>(null)
async function retryAll(): Promise<void> {
  const held = failureBox.value?.contains(document.activeElement) === true
  page.retryAll()
  await nextTick()
  if (held && document.activeElement === document.body) document.getElementById('main')?.focus({ preventScroll: true })
}

// ── 품질 안내·분석 대기 ──
const spendingNotes = computed(() => ({ unresolved: spending.value.data?.analysisIntegrity === 'UNRESOLVED', oldDate: null }))
const budgetNotes = computed(() => withoutShown(budget.data ? qualityNotes(budget.data.forecast) : NO_NOTES, spendingNotes.value))
const serverMessage = computed(() => (isApiError(budget.error) ? budget.error.serverMessage : null))
const phase = computed(() => wait.phase.value)
/** 일일 예산이 대기 중이면 그 카드의 버튼을 쓴다. */
const stopped = computed(() => spending.value.provisional && phase.value === 'stopped' && outcomes.value.budget !== 'waiting')

const budgetDone = ref(false)
watch(
  () => outcomes.value.budget,
  (now, before) => {
    if (now === 'ready' && before === 'waiting') budgetDone.value = true
  },
)
/** 화면 읽기 프로그램 알림: 분석 대기와 완료, 기간을 바꾼 뒤의 합계. */
const announcement = computed(() => {
  if (outcomes.value.budget === 'waiting') {
    const m = waitMessage(phase.value)
    return `${m.title} ${m.detail}`
  }
  const s = spending.value.data
  if (changed.value) return s ? `${rangeLabel(s)} ${T.total} ${formatWon(s.totalSpent)}` : ''
  return budgetDone.value ? H.waitDone : ''
})

onMounted(page.start)
onBeforeUnmount(limit.clear)
</script>

<template>
  <div class="spending-page">
    <p class="visually-hidden" role="status">{{ announcement }}</p>

    <div class="spending-page__bar">
      <div class="spending-page__periods" role="group" :aria-label="T.periodGroup">
        <button
          v-for="o in options"
          :key="o.value"
          type="button"
          class="spending-page__period"
          :class="{ 'spending-page__period--on': period === o.value }"
          :aria-pressed="period === o.value ? 'true' : 'false'"
          :aria-disabled="limit.active.value && period !== o.value ? 'true' : undefined"
          @click="choose(o.value)"
        >
          {{ o.label }}
        </button>
      </div>
      <!-- 모바일에서는 한 줄을 차지하므로 결과가 오기 전에도 자리를 둔다. -->
      <p class="spending-page__range num"><template v-if="spending.data"><span class="visually-hidden">{{ T.periodGroup }}&nbsp;</span>{{ rangeLabel(spending.data) }}</template><template v-else>&nbsp;</template></p>
    </div>

    <div v-if="allFailure" ref="failureBox" class="spending-page__failure">
      <CardFailure :source="allFailure" @retry="retryAll" />
    </div>

    <div class="spending-page__grid">
      <SpendingTotalCard
        class="spending-page__total"
        :outcome="outcomes.spending"
        :spending="spending.data"
        :provisional="spending.provisional"
        :stopped="stopped"
        :requesting="spending.requesting"
        :notes="spendingNotes"
        :failure="failureOf(outcomes.spending, spending)"
        :recheck-failure="recheckOf(spending)"
        @retry="spending.load"
        @check="spending.check"
      />
      <MonthlySpendingCard class="spending-page__monthly" :class="held(outcomes.spending)" :outcome="outcomes.spending" :spending="spending.data" />
      <AnomalyCard
        class="spending-page__anomalies"
        :class="held(outcomes.anomalies)"
        :outcome="outcomes.anomalies"
        :items="items"
        :total="spending.data?.anomalyCount ?? null"
        :pending="anomalies.data?.analysisPending === true"
        :has-more="hasMore"
        :more-loading="moreLoading"
        :more-failure="moreFailure"
        :failure="failureOf(outcomes.anomalies, anomalies)"
        :recheck-failure="recheckOf(anomalies)"
        :load-more="page.loadMore"
        @retry="anomalies.load"
        @recheck="anomalies.refresh"
      />
      <CategoryCard class="spending-page__categories" :class="held(outcomes.spending)" :outcome="outcomes.spending" :spending="spending.data" />
      <DailyBudgetWeekCard
        class="spending-page__budget"
        :class="held(outcomes.budget)"
        :outcome="outcomes.budget"
        :budget="budget.data"
        :notes="budgetNotes"
        :phase="phase"
        :requesting="budget.requesting"
        :server-message="serverMessage"
        :failure="failureOf(outcomes.budget, budget)"
        @check="budget.check"
        @retry="budget.load"
      />
    </div>
  </div>
</template>

<style scoped>
.spending-page {
  display: grid;
  gap: 18px;
  min-width: 0;
}

.spending-page__bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  min-width: 0;
}

/* 기간 버튼은 거래 내역과 같은 모양이다. */
.spending-page__periods {
  display: flex;
  gap: 6px;
  min-width: 0;
}

.spending-page__period {
  min-height: var(--touch-min);
  padding: 7px 15px;
  border: 1px solid var(--c-line);
  border-radius: 7px;
  background: #fff;
  color: var(--c-body);
  white-space: nowrap;
  cursor: pointer;
  scroll-margin: 84px 0 100px;
}

.spending-page__period--on {
  border-color: #d5e4f2;
  background: var(--c-select-bg);
  color: var(--c-select);
  font-weight: var(--fw-semibold);
}

.spending-page__period[aria-disabled='true'] {
  background: var(--c-side);
  color: #5e6b7a;
  cursor: not-allowed;
}

.spending-page__range {
  color: var(--c-muted);
}

.spending-page__failure {
  padding: 20px 22px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  word-break: keep-all;
}

.spending-page__grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 18px;
}

.spending-page__categories {
  grid-column: span 2;
}

/* 첫 줄의 카드는 위치가 정해져 있으므로 그대로 보인다. */
.spending-page__categories.spending-page__held,
.spending-page__budget.spending-page__held {
  visibility: hidden;
}

/* "불러오는 중" 글자는 애니메이션으로 다시 보이게 되므로 함께 멈춘다. */
.spending-page__categories.spending-page__held :deep(.home-card__loading),
.spending-page__budget.spending-page__held :deep(.home-card__loading) {
  animation: none;
}

/* 태블릿: 총 소비와 월별 비교를 나란히, 나머지는 한 줄씩(보완 시안). */
@media (max-width: 1150px) {
  .spending-page__grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .spending-page__anomalies,
  .spending-page__budget {
    grid-column: span 2;
  }

  .spending-page__anomalies.spending-page__held {
    visibility: hidden;
  }

  .spending-page__anomalies.spending-page__held :deep(.home-card__loading) {
    animation: none;
  }
}

@media (max-width: 760px) {
  .spending-page__periods {
    width: 100%;
    gap: 4px;
  }

  .spending-page__period {
    flex: 1 1 auto;
    padding: 7px 2px;
  }

  .spending-page__grid {
    grid-template-columns: minmax(0, 1fr);
    gap: 14px;
  }

  .spending-page__grid > * {
    grid-column: auto;
  }

  .spending-page__monthly.spending-page__held {
    visibility: hidden;
  }

  .spending-page__monthly.spending-page__held :deep(.home-card__loading) {
    animation: none;
  }
}
</style>
