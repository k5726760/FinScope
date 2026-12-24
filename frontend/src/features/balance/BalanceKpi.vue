<script setup lang="ts">
// 잔액 전망 지표(P7_FINAL_UI_SPEC §6.4, D2): 현재 잔액 → 6개월 뒤 예상 잔액(강조) → 월 순현금흐름. 값을 계산하지 않는다.
// 값이 없으면 이유에 따라 글자로 나누고 0원으로 바꾸지 않는다.
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import type { ProfileResponse, RunwayResponse } from '@/api/types'
import { monthEndText } from '@/components/charts/balancePoints'
import type { Outcome } from '@/composables/analysisOutcome'
import CardFailure from '@/features/home/CardFailure.vue'
import { fitRatio, type Failable } from '@/features/home/display'
import { HOME_TEXT as H } from '@/features/home/texts'
import { useKeepFocus } from '@/features/home/useKeepFocus'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { formatWon } from '@/utils/format'
import { balanceOf, sixMonthsLater } from './outlook'
import { BALANCE_TEXT as T } from './texts'

const props = defineProps<{
  profileOutcome: Outcome
  runwayOutcome: Outcome
  profile: ProfileResponse | null
  runway: RunwayResponse | null
  failure: Failable | null
}>()
defineEmits<{ retry: [] }>()

const root = ref<HTMLElement | null>(null)
useKeepFocus(root, () => root.value, () => props.profileOutcome)

function missing(outcome: Outcome): string {
  if (outcome === 'loading' || outcome === 'session') return H.loading
  return outcome === 'waiting' ? H.kpiWaiting : H.kpiUnknown
}

const later = computed(() => {
  if (!props.runway) return null
  const month = sixMonthsLater(props.runway.forecast.targetMonth)
  return { label: T.sixMonths(monthEndText(month)), amount: balanceOf(props.runway.monthlyBalances, month) }
})
const netTone = computed(() => {
  const v = props.runway?.netCashflow ?? 0
  return v > 0 ? 'income' : v < 0 ? 'expense' : 'plain'
})
const style = computed(() => {
  const amounts = [props.profile?.currentBalance, later.value?.amount].filter((v): v is number => v !== null && v !== undefined).map((v) => formatWon(v))
  if (props.runway) amounts.push(formatWon(props.runway.netCashflow, true))
  return { '--fit': fitRatio(amounts) }
})
</script>

<template>
  <section ref="root" class="balance-kpi" tabindex="-1" :aria-label="T.kpiRegion">
    <dl class="balance-kpi__grid" :style="style">
      <div class="balance-kpi__cell">
        <dt class="balance-kpi__label"><AppIcon name="wallet" class="balance-kpi__icon" />{{ H.balance }}</dt>
        <dd class="balance-kpi__value" :class="{ 'balance-kpi__value--none': !profile }">
          <KpiAmount v-if="profile" :amount="profile.currentBalance" /><template v-else>{{ missing(profileOutcome) }}</template>
        </dd>
        <dd v-if="profile" class="balance-kpi__sub num">{{ H.basisDate(profile.balanceAsOf) }}</dd>
        <dd v-if="profile?.staleBalance" class="balance-kpi__stale">
          <span>{{ H.staleBalance }}</span> <RouterLink to="/finance" class="balance-kpi__edit">{{ H.editProfile }}</RouterLink>
        </dd>
      </div>
      <div class="balance-kpi__cell balance-kpi__cell--main">
        <dt class="balance-kpi__label"><AppIcon name="trend" class="balance-kpi__icon" />{{ later?.label ?? T.sixMonthsUnknown }}</dt>
        <dd class="balance-kpi__value" :class="{ 'balance-kpi__value--none': later?.amount == null }">
          <KpiAmount v-if="later && later.amount !== null" :amount="later.amount" :tone="later.amount < 0 ? 'expense' : 'plain'" />
          <template v-else>{{ missing(runwayOutcome === 'ready' ? 'failed' : runwayOutcome) }}</template>
        </dd>
      </div>
      <div class="balance-kpi__cell">
        <dt class="balance-kpi__label"><AppIcon name="coins" class="balance-kpi__icon" />{{ H.netCashflow }}</dt>
        <dd class="balance-kpi__value" :class="{ 'balance-kpi__value--none': !runway }">
          <KpiAmount v-if="runway" :amount="runway.netCashflow" :tone="netTone" show-plus /><template v-else>{{ missing(runwayOutcome) }}</template>
        </dd>
        <dd v-if="runway && runway.expectedNetCashflow !== null" class="balance-kpi__sub num">{{ T.expectedBasis(formatWon(runway.expectedNetCashflow, true)) }}</dd>
      </div>
    </dl>
    <CardFailure v-if="failure" class="balance-kpi__failure" :title="H.profileFailed" :source="failure" @retry="$emit('retry')" />
  </section>
</template>

<style scoped>
.balance-kpi {
  display: grid;
  gap: 14px;
  min-width: 0;
  container: balance-kpi / inline-size;
  word-break: keep-all;
}

.balance-kpi:focus:not(:focus-visible) {
  outline: none;
}

.balance-kpi__grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  margin: 0;
  padding: 5px 0;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  background: #fff;
}

.balance-kpi__cell {
  min-width: 0;
  min-height: 134px;
  padding: 17px 24px;
}

.balance-kpi__cell + .balance-kpi__cell {
  border-left: 1px solid var(--c-line);
}

.balance-kpi__label {
  display: flex;
  gap: 8px;
  align-items: center;
  color: var(--c-body);
  font-size: 15px;
}

.balance-kpi__icon {
  width: 20px;
  height: 20px;
}

/* 칸 안쪽 폭에 가장 긴 금액이 한 줄로 들어가는 크기. 최소 크기에서도 넘치면 쉼표 뒤에서만 줄을 바꾼다. */
.balance-kpi__value {
  display: flex;
  align-items: center;
  min-height: 48px;
  margin: 2px 0 0;
  font-size: clamp(20px, calc((33.333cqi - 50px) / var(--fit)), 28px);
  font-weight: var(--fw-bold);
  line-height: 1.35;
}

.balance-kpi__cell--main .balance-kpi__value {
  font-size: clamp(20px, calc((33.333cqi - 50px) / var(--fit)), 36px);
}

.balance-kpi__value.balance-kpi__value--none {
  color: var(--c-muted);
  font-size: 18px;
  font-weight: var(--fw-semibold);
}

.balance-kpi__sub,
.balance-kpi__stale {
  margin: 0;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.balance-kpi__stale {
  margin-top: 6px;
  color: var(--c-warn);
}

.balance-kpi__edit {
  scroll-margin: 84px 0 100px;
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  margin: -10px 0;
  white-space: nowrap;
}

.balance-kpi__failure {
  padding: 18px 20px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
}

/* 좁은 화면: 한 줄에 하나씩, 이름은 왼쪽 금액은 오른쪽. 금액이 길면 아래 줄로 내린다. */
@container balance-kpi (max-width: 728px) {
  .balance-kpi__grid {
    grid-template-columns: minmax(0, 1fr);
    padding: 0 16px;
  }

  .balance-kpi__cell {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0 12px;
    min-height: 0;
    padding: 12px 0;
  }

  /* 값이 오면 생기는 기준일 줄의 자리를 미리 둔다. */
  .balance-kpi__cell:first-child {
    min-height: 77px;
  }

  .balance-kpi__cell + .balance-kpi__cell {
    border-top: 1px solid var(--c-line);
    border-left: 0;
  }

  .balance-kpi__label {
    gap: 6px;
    font-size: 14px;
  }

  .balance-kpi__icon {
    width: 18px;
    height: 18px;
  }

  .balance-kpi__value {
    min-height: 32px;
    margin: 0 0 0 auto;
    font-size: 20px;
    text-align: right;
  }

  .balance-kpi__cell--main .balance-kpi__value {
    font-size: 24px;
  }

  .balance-kpi__value.balance-kpi__value--none {
    font-size: 16px;
  }

  .balance-kpi__sub,
  .balance-kpi__stale {
    flex-basis: 100%;
    font-size: 13px;
    text-align: right;
  }
}

/* 이름과 금액이 한 줄에 들어가지 않는 폭: 불러오는 동안에도 두 줄로 두어 높이가 바뀌지 않게 한다. */
@container balance-kpi (max-width: 400px) {
  .balance-kpi__cell--main .balance-kpi__value {
    flex-basis: 100%;
    justify-content: flex-end;
    min-height: 33px;
  }
}
</style>
