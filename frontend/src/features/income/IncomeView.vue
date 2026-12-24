<script setup lang="ts">
// 소득 변화 분석(P7_FINAL_UI_SPEC I01, 확정 시안 05-income). 조회·비교 기준 확인은 useIncomePage가 맡는다.
// 입력값은 이 화면에만 두고 주소·저장소·로그에 남기지 않으며, 세션이 끝나면 비운다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { isApiError } from '@/api/errors'
import { onSessionEnd } from '@/app/session'
import AnalysisWaitCard from '@/components/analysis/AnalysisWaitCard.vue'
import { waitMessage } from '@/components/analysis/waitText'
import { useRetryAfter } from '@/composables/useRetryAfter'
import RegisterProfile from '@/features/balance/RegisterProfile.vue'
import { fixedMessage } from '@/features/balance/failure'
import { amountToDigits } from '@/features/finance/moneyInput'
import CardFailure from '@/features/home/CardFailure.vue'
import HomeCard from '@/features/home/HomeCard.vue'
import { HOME_TEXT as H } from '@/features/home/texts'
import '@/features/home/home.css'
import CashflowCard from './CashflowCard.vue'
import IncomeConditions from './IncomeConditions.vue'
import ResultCard from './ResultCard.vue'
import SavingsCard from './SavingsCard.vue'
import { emptyIncomeForm, INCOME_FIELDS, toIncomeRequest, type IncomeErrors, type IncomeForm } from './incomeForm'
import { INCOME_TEXT as T } from './texts'
import { sameRequest, useIncomePage } from './useIncomePage'

const page = useIncomePage()
const { profile, runway, simulation, submitted, comparison, baseline, profileOutcome, runwayOutcome, simulationOutcome, wait } = page

const form = ref<IncomeForm>(emptyIncomeForm())
const conditions = ref<InstanceType<typeof IncomeConditions> | null>(null)
const resultCard = ref<InstanceType<typeof ResultCard> | null>(null)
const phase = computed(() => wait.phase.value)

const required = computed(() => [profileOutcome.value, runwayOutcome.value, simulationOutcome.value].includes('profileRequired'))
/** 처음 받은 재무정보의 목표 저축액으로만 채운다. 그 뒤에는 사용자가 넣은 값을 바꾸지 않는다. */
let filled = false
watch(
  () => profile.data,
  (p) => {
    if (!p || filled) return
    filled = true
    form.value = { ...form.value, targetSavings: amountToDigits(p.profile.targetSavings) }
  },
)
const offSession = onSessionEnd(() => {
  form.value = emptyIncomeForm()
  submittedFrom = null
})

/** 보여 주는 결과와 지금 입력이 다름 */
const dirty = computed(() => {
  if (submitted.value === null || simulation.value.data === null) return false
  const now = toIncomeRequest(form.value)
  return now === null || !sameRequest(now, submitted.value)
})

// ── 서버가 정한 재요청 제한 ──
const limit = useRetryAfter()
watch(
  () => simulation.value.error,
  () => limit.start(simulation.value.blockedSeconds()),
)

const busy = computed(() => simulation.value.status === 'loading' || (simulation.value.status === 'waiting' && simulation.value.requesting))
const noData = computed(() => fixedMessage(runway.error))
const blocked = computed(() => limit.active.value || runwayOutcome.value === 'insufficientData')

/** 비교를 보낼 때 초점이 있던 요소(버튼, Enter로 보냈으면 입력란) */
let submittedFrom: Element | null = null

function submit(): void {
  const body = toIncomeRequest(form.value)
  if (body && page.submit(body)) submittedFrom = document.activeElement
}

// ── 서버의 입력 오류를 해당 입력란에 붙인다 ──
const fieldErrors = computed<IncomeErrors | null>(() => {
  const e = simulation.value.error
  if (!isApiError(e) || e.status !== 400) return null
  const out: IncomeErrors = {}
  for (const f of e.fieldErrors) {
    const field = INCOME_FIELDS.find((x) => x === f.field)
    if (field) out[field] = f.message ?? e.serverMessage ?? T.resultFailed
  }
  return Object.keys(out).length > 0 ? out : null
})
watch(fieldErrors, (e) => {
  if (e) void conditions.value?.showErrors(e)
})

/** 초점을 옮기지 않고 결과가 바뀌었을 때만 화면 읽기 프로그램에 따로 알린다. */
const unread = ref(false)
/** 비교가 끝나면 결과 제목으로. 사용자가 그 사이 다른 요소로 옮겼거나 값을 고쳤으면 그대로 둔다. */
watch(
  () => simulation.value.data,
  async (s) => {
    unread.value = false
    if (!s) return
    const active = document.activeElement
    const free = active === null || active === document.body || (active === submittedFrom && !dirty.value)
    await nextTick()
    if (free) resultCard.value?.focus()
    else unread.value = true
  },
)

const announcement = computed(() => {
  if (simulationOutcome.value === 'waiting') {
    const m = waitMessage(phase.value)
    return `${m.title} ${m.detail}`
  }
  return unread.value ? H.waitDone : ''
})

const loading = (o: string) => o === 'loading' || o === 'session'

onMounted(page.start)
onBeforeUnmount(() => {
  offSession()
  limit.clear()
})
</script>

<template>
  <div class="income-page">
    <p class="visually-hidden" role="status">{{ announcement }}</p>
    <RegisterProfile v-if="required" />
    <div v-else class="income-page__grid">
      <IncomeConditions
        v-if="profile.data"
        ref="conditions"
        v-model="form"
        :profile="profile.data.profile"
        :busy="busy"
        :blocked="blocked"
        :dirty="dirty"
        @submit="submit"
      />
      <HomeCard v-else id="income-conditions-state" :title="T.conditions" :state="profileOutcome">
        <div class="home-card__state" :class="{ 'income-page__conditions-loading': loading(profileOutcome) }">
          <p v-if="loading(profileOutcome)" class="home-card__loading">{{ H.loading }}</p>
          <CardFailure v-else :title="H.profileFailed" :source="profile" @retry="page.start" />
        </div>
      </HomeCard>

      <div v-if="simulation.data && submitted" class="income-page__results">
        <ResultCard
          ref="resultCard"
          :simulation="simulation.data"
          :submitted="submitted"
          :comparison="comparison"
          :baseline="baseline"
          :baseline-failure="runway"
          :dirty="dirty"
          @retry-baseline="runway.load"
        />
        <CashflowCard :result="simulation.data.result" />
        <SavingsCard :result="simulation.data.result" />
      </div>
      <HomeCard v-else id="income-result-state" :title="T.result" :state="simulationOutcome" :busy="busy" class="income-page__empty">
        <AnalysisWaitCard v-if="simulationOutcome === 'waiting'" :phase="phase" :requesting="simulation.requesting" @check="simulation.check" />
        <div v-else class="home-card__state">
          <p v-if="simulationOutcome !== 'idle' && loading(simulationOutcome)" class="home-card__loading">{{ H.loading }}</p>
          <p v-else-if="fixedMessage(simulation.error) ?? noData" class="home-card__message">{{ fixedMessage(simulation.error) ?? noData }}</p>
          <CardFailure v-else-if="simulationOutcome !== 'idle' && !fieldErrors" :title="T.resultFailed" :source="simulation" @retry="simulation.load" />
          <p v-else class="income-page__idle">{{ T.idle }}</p>
        </div>
      </HomeCard>
    </div>
  </div>
</template>

<style scoped>
/* 확정 시안의 조건 355 : 결과 867 비율. */
.income-page__grid {
  display: grid;
  grid-template-columns: minmax(0, 355fr) minmax(0, 867fr);
  gap: 18px;
  align-items: start;
}

.income-page__results {
  display: grid;
  gap: 18px;
  min-width: 0;
}

.income-page__empty,
.income-page__conditions-loading {
  min-height: 420px;
}

.income-page__idle {
  color: var(--c-muted);
  word-break: keep-all;
}

@media (max-width: 1150px) {
  .income-page__grid {
    grid-template-columns: minmax(0, 320px) minmax(0, 1fr);
  }
}

/* 사이드바가 있는 태블릿에서는 두 칸으로 나누면 결과가 너무 좁다. */
@media (max-width: 1023px) {
  .income-page__grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .income-page__empty {
    min-height: 0;
  }
}

@media (max-width: 760px) {
  .income-page__grid,
  .income-page__results {
    gap: 14px;
  }
}
</style>
