<script setup lang="ts">
// 인증이 확인된 홈(P7_FINAL_UI_SPEC H01, 확정 시안 "분석대기 보완시안" 배치). 조회와 대기는 useHomeDashboard가 맡고 여기서는 나눠 보여 준다.
// - 거래를 등록하면 분석이 새로 시작되므로 조회 묶음을 새로 만들어 처음부터 다시 받는다. 이전 묶음의 요청과 타이머는 함께 정리된다.
// - 모두 실패하면 안내와 [다시 시도]를 화면 위에 한 번만 두고, 카드에는 무엇을 불러오지 못했는지만 남긴다.
import { computed, effectScope, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { RouterLink } from 'vue-router'
import type { CreatedTransaction } from '@/api/endpoints/transactions'
import { isApiError } from '@/api/errors'
import BaseButton from '@/components/base/BaseButton.vue'
import { waitMessage } from '@/components/analysis/waitText'
import type { Outcome } from '@/composables/analysisOutcome'
import { kstToday } from '@/features/finance/kstDate'
import TransactionCreateDialog from '@/features/transactions/TransactionCreateDialog.vue'
import { TX_EDIT_TEXT as E } from '@/features/transactions/texts'
import BalanceOutlookCard from './BalanceOutlookCard.vue'
import CardFailure from './CardFailure.vue'
import DailyBudgetCard from './DailyBudgetCard.vue'
import HomeCard from './HomeCard.vue'
import HomeKpi from './HomeKpi.vue'
import RecentTransactionsCard from './RecentTransactionsCard.vue'
import SpendingCard from './SpendingCard.vue'
import { NO_NOTES, qualityNotes, withoutShown, type Failable } from './display'
import { HOME_TEXT as T } from './texts'
import { useHomeDashboard } from './useHomeDashboard'
import './home.css'

let scope = effectScope(true)
const dash = shallowRef(scope.run(() => useHomeDashboard())!)

/** 조회 묶음을 새로 만들어 전부 다시 받는다. */
function refresh(): void {
  scope.stop()
  scope = effectScope(true)
  dash.value = scope.run(() => useHomeDashboard())!
  done.value = false
  dash.value.start()
}

const outcomes = computed(() => dash.value.outcomes.value)
const phase = computed(() => dash.value.wait.phase.value)
const allFailed = computed(() => dash.value.overall.value === 'totalFailure')

const FAILED: readonly Outcome[] = ['failed', 'limited', 'maintenance']
/** 그 카드에서 다시 시도할 수 있는 실패만 넘긴다. 모두 실패했거나, 재무정보 때문에 요청하지 않은 카드는 다른 곳에서 다시 시도한다. */
function failureOf(outcome: Outcome, r: Failable & { status: string }): Failable | null {
  return !allFailed.value && FAILED.includes(outcome) && r.status === 'error' ? r : null
}
const serverMessage = (e: unknown) => (isApiError(e) ? e.serverMessage : null)

/** 모두 실패했을 때 대표로 보여 줄 실패: 점검 → 요청 제한 → 그 밖. */
const allFailure = computed<Failable | null>(() => {
  if (!allFailed.value) return null
  const { profile, runway, budget, spending, recent } = dash.value
  const o = outcomes.value
  const list = [
    { outcome: o.profile, r: profile },
    { outcome: o.runway, r: runway },
    { outcome: o.budget, r: budget },
    { outcome: o.spending, r: spending },
    { outcome: o.recent, r: recent },
  ].filter((x) => x.r.status === 'error')
  const found = list.find((x) => x.outcome === 'maintenance') ?? list.find((x) => x.outcome === 'limited') ?? list[0]
  return found?.r ?? null
})

const runwayNotes = computed(() => (dash.value.runway.data ? qualityNotes(dash.value.runway.data.forecast) : NO_NOTES))
const budgetNotes = computed(() => (dash.value.budget.data ? qualityNotes(dash.value.budget.data.forecast) : NO_NOTES))
const spendingNotes = computed(() => ({ unresolved: dash.value.spending.data?.analysisIntegrity === 'UNRESOLVED', oldDate: null }))
const forecastNotes = computed(() => ({
  unresolved: runwayNotes.value.unresolved || budgetNotes.value.unresolved,
  oldDate: runwayNotes.value.oldDate ?? budgetNotes.value.oldDate,
}))

// ── 분석 대기: 카드가 둘이어도 화면 읽기 프로그램에는 한 번만 알린다 ──
const waitingCards = computed(() => [outcomes.value.runway, outcomes.value.budget].filter((o) => o === 'waiting').length)
const done = ref(false)
watch(
  () => [outcomes.value.runway, outcomes.value.budget] as const,
  (now, before) => {
    if (now.some((o, i) => o === 'ready' && before[i] === 'waiting')) done.value = true
  },
)
const announcement = computed(() => {
  if (waitingCards.value > 0) {
    const m = waitMessage(phase.value)
    return `${m.title} ${m.detail}`
  }
  return done.value ? T.waitDone : ''
})

const checkButton = ref<HTMLButtonElement | null>(null)
const checkPressed = ref(false)
watch(
  () => dash.value.wait.checking.value,
  (on) => {
    if (!on) checkPressed.value = false
  },
)
function checkAll(): void {
  if (checkPressed.value) return
  // 자동 확인이 진행 중이면 새 요청을 만들지 않고 그 결과를 기다린다.
  checkPressed.value = dash.value.wait.checkAll() || dash.value.wait.checking.value
}
watch(waitingCards, async (n, before) => {
  // 공통 버튼이 사라질 때 거기 있던 포커스만 첫 카드 제목으로 옮긴다.
  if (before < 2 || n >= 2 || document.activeElement !== checkButton.value) return
  await nextTick()
  if (document.activeElement === document.body) document.getElementById('home-outlook')?.focus({ preventScroll: true })
})

// ── 모두 실패 → [다시 시도]: 안내가 사라지면 본문으로 ──
const failureBox = ref<HTMLElement | null>(null)
async function retryAll(): Promise<void> {
  const held = failureBox.value?.contains(document.activeElement) === true
  refresh()
  await nextTick()
  if (held && document.activeElement === document.body) document.getElementById('main')?.focus({ preventScroll: true })
}

// ── 거래 등록(기존 대화상자) ──
const createOpen = ref(false)
const today = ref(kstToday())
const registerButton = ref<InstanceType<typeof BaseButton> | null>(null)
const created = ref<{ warning: string | null } | null>(null)

function openCreate(): void {
  created.value = null
  today.value = kstToday()
  createOpen.value = true
}

function onCreated(result: CreatedTransaction): void {
  createOpen.value = false
  const others = result.possibleDuplicates.filter((id) => id !== result.item.id).length
  created.value = { warning: others > 0 ? E.createdDuplicate(others) : null }
  refresh()
}

onMounted(() => dash.value.start())
onBeforeUnmount(() => scope.stop())
</script>

<template>
  <div class="home">
    <p class="visually-hidden" role="status">{{ announcement }}</p>

    <div v-if="allFailure" ref="failureBox" class="home__failure">
      <CardFailure :source="allFailure" @retry="retryAll" />
    </div>

    <div v-if="waitingCards >= 2" class="home__check">
      <button ref="checkButton" type="button" class="home__check-button" :aria-disabled="checkPressed ? 'true' : undefined" @click="checkAll">
        {{ T.checkAll }}
      </button>
    </div>

    <HomeKpi
      :profile-outcome="outcomes.profile"
      :runway-outcome="outcomes.runway"
      :profile="dash.profile.data?.profile ?? null"
      :runway="dash.runway.data"
      :failure="failureOf(outcomes.profile, dash.profile)"
      @retry="dash.retryProfile"
    />

    <div class="home__grid">
      <BalanceOutlookCard
        class="home__outlook"
        :outcome="outcomes.runway"
        :runway="dash.runway.data"
        :notes="runwayNotes"
        :phase="phase"
        :requesting="dash.runway.requesting"
        :server-message="serverMessage(dash.runway.error)"
        :failure="failureOf(outcomes.runway, dash.runway)"
        @check="dash.runway.check"
        @retry="dash.runway.load"
      />
      <DailyBudgetCard
        class="home__budget"
        :outcome="outcomes.budget"
        :budget="dash.budget.data"
        :notes="withoutShown(budgetNotes, runwayNotes)"
        :phase="phase"
        :requesting="dash.budget.requesting"
        :server-message="serverMessage(dash.budget.error)"
        :failure="failureOf(outcomes.budget, dash.budget)"
        @check="dash.budget.check"
        @retry="dash.budget.load"
      />
      <SpendingCard
        class="home__spending"
        :outcome="outcomes.spending"
        :spending="dash.spending.data"
        :provisional="dash.spending.provisional"
        :notes="withoutShown(spendingNotes, forecastNotes)"
        :failure="failureOf(outcomes.spending, dash.spending)"
        @retry="dash.spending.load"
      />
      <RecentTransactionsCard
        class="home__recent"
        :outcome="outcomes.recent"
        :items="dash.recent.data ?? []"
        :categories="dash.categories.data ?? []"
        :categories-ready="dash.categories.status === 'success' || dash.categories.status === 'error'"
        :failure="failureOf(outcomes.recent, dash.recent)"
        @retry="dash.recent.load"
      />
      <HomeCard id="home-register" class="home__register" :title="T.register">
        <div role="status">
          <div v-if="created" class="home__created">
            <p class="home__created-title">{{ E.createdTitle }}</p>
            <p v-if="created.warning" class="home__created-warning">{{ created.warning }}</p>
          </div>
        </div>
        <div class="home__register-actions">
          <BaseButton ref="registerButton" block class="home__register-button" @click="openCreate">{{ E.registerButton }}</BaseButton>
          <RouterLink to="/transactions/import" class="home__import">{{ E.importLink }}</RouterLink>
        </div>
      </HomeCard>
    </div>

    <TransactionCreateDialog
      v-if="createOpen"
      :categories="dash.categories.data ?? []"
      :categories-failed="dash.categories.status === 'error'"
      :categories-loading="dash.categories.status === 'loading'"
      :today="today"
      :return-focus="() => registerButton?.$el"
      @close="createOpen = false"
      @created="onCreated"
      @retry-categories="dash.categories.load"
    />
  </div>
</template>

<style scoped>
.home {
  display: grid;
  gap: 20px;
  min-width: 0;
}

.home__failure {
  padding: 20px 22px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  word-break: keep-all;
}

.home__check {
  display: flex;
  justify-content: flex-end;
}

.home__check-button,
.home__import {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: var(--touch-min);
  padding: 10px 19px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-body);
  font-weight: var(--fw-semibold);
  text-decoration: none;
  white-space: nowrap;
  cursor: pointer;
}

.home__check-button[aria-disabled='true'] {
  border-color: #e4e9ef;
  background: #e4e9ef;
  color: #5e6b7a;
  cursor: not-allowed;
}

/* 넓은 화면은 두 열(1.52:1). 읽는 순서(잔액 전망 → 일일 예산 → 소비 분석 → 최근 거래 → 거래 등록)는 한 열 배치와 같다. */
.home__grid {
  display: grid;
  grid-template-columns: minmax(0, 1.52fr) minmax(0, 1fr);
  grid-template-rows: auto auto 1fr;
  gap: 18px;
  align-items: start;
}

.home__outlook,
.home__budget {
  align-self: stretch;
}

.home__outlook {
  grid-area: 1 / 1;
}

.home__budget {
  grid-area: 1 / 2;
}

.home__spending {
  grid-area: 2 / 2;
}

.home__recent {
  grid-area: 2 / 1 / 4 / 2;
}

.home__register {
  grid-area: 3 / 2;
}

.home__register-actions {
  display: grid;
  gap: 10px;
}

.home__check-button,
.home__register-button,
.home__import {
  scroll-margin: 84px 0 100px;
}

.home__created {
  display: grid;
  gap: 4px;
  margin-bottom: 14px;
  padding: 14px 18px;
  border-radius: var(--radius-card);
  background: var(--c-warn-bg);
  word-break: keep-all;
}

.home__created-title {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.home__created-warning {
  color: var(--c-warn);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

@media (max-width: 1150px) {
  .home__grid {
    display: flex;
    flex-direction: column;
    align-items: stretch;
  }
}

@media (max-width: 760px) {
  .home {
    gap: 18px;
  }

  .home__grid {
    gap: 14px;
  }

  .home__check-button {
    width: 100%;
  }
}
</style>
