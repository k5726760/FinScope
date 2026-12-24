<script setup lang="ts">
// 홈 핵심 금액(P7_FINAL_UI_SPEC §6.3): 현재 잔액(재무정보), 장기 예상 월 지출·월 순현금흐름(런웨이). 값을 계산하지 않는다.
// 값이 없을 때는 이유에 따라 "불러오는 중"·"분석 중"·"확인할 수 없음"으로 나누고 0원으로 바꾸지 않는다.
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import type { ProfileResponse, RunwayResponse } from '@/api/types'
import type { Outcome } from '@/composables/analysisOutcome'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { formatWon } from '@/utils/format'
import CardFailure from './CardFailure.vue'
import { fitRatio, type Failable } from './display'
import { HOME_TEXT as T } from './texts'
import { useKeepFocus } from './useKeepFocus'

const props = defineProps<{
  profileOutcome: Outcome
  runwayOutcome: Outcome
  profile: ProfileResponse | null
  runway: RunwayResponse | null
  /** 재무정보 조회 실패를 여기서 안내할 때만(모두 실패하면 화면 위에서 한 번만 안내한다) */
  failure: Failable | null
}>()
defineEmits<{ retry: [] }>()

const root = ref<HTMLElement | null>(null)
useKeepFocus(root, () => root.value, () => props.profileOutcome)

function missing(outcome: Outcome): string {
  if (outcome === 'loading' || outcome === 'session') return T.loading
  return outcome === 'waiting' ? T.kpiWaiting : T.kpiUnknown
}

const netTone = computed(() => {
  const v = props.runway?.netCashflow ?? 0
  return v > 0 ? 'income' : v < 0 ? 'expense' : 'plain'
})

const others = computed(() => (props.runway ? [formatWon(props.runway.longTermMonthlyExpense), formatWon(props.runway.netCashflow, true)] : []))
/** 두 금액이 길면 좁은 화면에서 한 줄에 하나씩 둔다. */
const span = computed(() => {
  const longest = Math.max(0, ...others.value.map((t) => t.length))
  return longest > 14 ? 'long' : longest > 11 ? 'medium' : 'short'
})
const style = computed(() => ({
  '--fit-main': fitRatio(props.profile ? [formatWon(props.profile.currentBalance)] : []),
  '--fit-sub': fitRatio(others.value),
}))
</script>

<template>
  <section ref="root" class="home-kpi" tabindex="-1" :aria-label="T.kpiRegion">
    <div v-if="profileOutcome === 'profileRequired'" class="home-kpi__panel home-kpi__register">
      <p class="home-kpi__register-text">{{ T.profileRequired }}</p>
      <RouterLink to="/finance" class="home-kpi__register-link">{{ T.registerProfile }}</RouterLink>
    </div>
    <template v-else>
      <dl class="home-kpi__panel home-kpi__grid" :class="`home-kpi__grid--${span}`" :style="style">
        <div class="home-kpi__cell home-kpi__cell--main">
          <dt class="home-kpi__label"><AppIcon name="wallet" class="home-kpi__icon" />{{ T.balance }}</dt>
          <dd class="home-kpi__value" :class="{ 'home-kpi__value--none': !profile }">
            <KpiAmount v-if="profile" :amount="profile.currentBalance" />
            <template v-else>{{ missing(profileOutcome) }}</template>
          </dd>
          <dd v-if="profile" class="home-kpi__sub num">{{ T.basisDate(profile.balanceAsOf) }}</dd>
          <dd v-if="profile?.staleBalance" class="home-kpi__stale">
            <span>{{ T.staleBalance }}</span> <RouterLink to="/finance" class="home-kpi__edit">{{ T.editProfile }}</RouterLink>
          </dd>
        </div>
        <div class="home-kpi__cell">
          <dt class="home-kpi__label"><AppIcon name="coins" class="home-kpi__icon" />{{ T.longTermExpense }}</dt>
          <dd class="home-kpi__value" :class="{ 'home-kpi__value--none': !runway }">
            <KpiAmount v-if="runway" :amount="runway.longTermMonthlyExpense" />
            <template v-else>{{ missing(runwayOutcome) }}</template>
          </dd>
          <dd v-if="runway" class="home-kpi__sub">{{ T.longTermExpenseHelp }}</dd>
        </div>
        <div class="home-kpi__cell">
          <dt class="home-kpi__label"><AppIcon name="trend" class="home-kpi__icon" />{{ T.netCashflow }}</dt>
          <dd class="home-kpi__value" :class="{ 'home-kpi__value--none': !runway }">
            <KpiAmount v-if="runway" :amount="runway.netCashflow" :tone="netTone" show-plus />
            <template v-else>{{ missing(runwayOutcome) }}</template>
          </dd>
        </div>
      </dl>
      <CardFailure v-if="failure" class="home-kpi__failure" :title="T.profileFailed" :source="failure" @retry="$emit('retry')" />
    </template>
  </section>
</template>

<style scoped>
.home-kpi {
  display: grid;
  gap: 14px;
  min-width: 0;
  container: home-kpi / inline-size;
  word-break: keep-all;
}

.home-kpi:focus:not(:focus-visible) {
  outline: none;
}

.home-kpi__panel {
  margin: 0;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  background: #fff;
}

.home-kpi__grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  padding: 5px 0;
}

.home-kpi__cell {
  min-width: 0;
  padding: 17px 24px;
}

.home-kpi__cell + .home-kpi__cell {
  border-left: 1px solid var(--c-line);
}

.home-kpi__label {
  display: flex;
  gap: 8px;
  align-items: center;
  color: var(--c-body);
  font-size: 15px;
}

.home-kpi__icon {
  width: 20px;
  height: 20px;
}

.home-kpi__value {
  display: flex;
  align-items: center;
  min-height: 48px;
  margin: 2px 0 0;
  /* 칸 안쪽 폭에 가장 긴 금액이 한 줄로 들어가는 크기. 최소 20px에서도 넘치면 쉼표 뒤에서만 줄을 바꾼다. */
  font-size: clamp(20px, calc((33.333cqi - 50px) / var(--fit-sub)), 28px);
  font-weight: var(--fw-bold);
  line-height: 1.35;
}

/* 시안의 첫 번째 정보: 현재 잔액만 한 단계 크게. */
.home-kpi__cell--main .home-kpi__value {
  font-size: clamp(20px, calc((33.333cqi - 50px) / var(--fit-main)), 36px);
}

.home-kpi__value.home-kpi__value--none {
  color: var(--c-muted);
  font-size: 18px;
  font-weight: var(--fw-semibold);
}

.home-kpi__sub {
  margin: 0;
  color: var(--c-muted);
  font-size: var(--fs-sm);
  text-wrap: balance;
}

.home-kpi__stale {
  margin: 6px 0 0;
  color: var(--c-warn);
  font-size: var(--fs-sm);
}

.home-kpi__edit {
  scroll-margin: 84px 0 100px;
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  margin: -10px 0;
  white-space: nowrap;
}

.home-kpi__register {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 14px 24px;
  padding: 22px 24px;
}

.home-kpi__register-text {
  flex: 1 1 260px;
  color: var(--c-ink);
  font-size: 17px;
  font-weight: var(--fw-semibold);
  text-wrap: balance;
}

.home-kpi__register-link {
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
}

.home-kpi__failure {
  padding: 18px 20px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
}

/* 모바일 시안: 현재 잔액 한 줄, 나머지 두 값은 아래 두 칸. 배치는 실제 영역 폭으로 정한다. */
@container home-kpi (max-width: 728px) {
  .home-kpi__grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    padding: 0;
    border: 0;
  }

  .home-kpi__cell {
    padding: 14px 0 4px 14px;
  }

  .home-kpi__cell + .home-kpi__cell {
    border-left: 0;
  }

  .home-kpi__cell:nth-child(2) {
    padding-right: 12px;
    padding-left: 0;
  }

  .home-kpi__cell:nth-child(3) {
    border-left: 1px solid var(--c-line);
  }

  .home-kpi__cell--main {
    grid-column: 1 / -1;
    padding: 4px 0 18px;
    border-bottom: 1px solid var(--c-line);
  }

  .home-kpi__label {
    gap: 5px;
    font-size: 13px;
  }

  .home-kpi__icon {
    width: 17px;
    height: 17px;
  }

  .home-kpi__value {
    min-height: 36px;
    font-size: clamp(20px, calc((50cqi - 16px) / var(--fit-sub)), 24px);
  }

  .home-kpi__cell--main .home-kpi__value {
    font-size: clamp(20px, calc(100cqi / var(--fit-main)), 34px);
  }

  .home-kpi__value.home-kpi__value--none {
    font-size: 16px;
  }

  .home-kpi__sub,
  .home-kpi__stale {
    font-size: 13px;
  }

  .home-kpi__register {
    padding: 18px 16px;
  }

  .home-kpi__register-text {
    font-size: 16px;
  }

  .home-kpi__register-link {
    flex: 1 1 auto;
  }
}

/* 두 칸에 금액이 들어가지 않는 폭이면 한 줄에 하나씩. */
@container home-kpi (max-width: 480px) {
  .home-kpi__grid--long {
    grid-template-columns: minmax(0, 1fr);
  }

  .home-kpi__grid--long .home-kpi__cell:nth-child(n + 2) {
    padding: 14px 0 12px;
    border-left: 0;
  }

  .home-kpi__grid--long .home-kpi__cell:nth-child(3) {
    border-top: 1px solid var(--c-line);
  }

  .home-kpi__grid--long .home-kpi__value {
    font-size: clamp(20px, calc(100cqi / var(--fit-sub)), 24px);
  }
}

@container home-kpi (max-width: 350px) {
  .home-kpi__grid--medium {
    grid-template-columns: minmax(0, 1fr);
  }

  .home-kpi__grid--medium .home-kpi__cell:nth-child(n + 2) {
    padding: 14px 0 12px;
    border-left: 0;
  }

  .home-kpi__grid--medium .home-kpi__cell:nth-child(3) {
    border-top: 1px solid var(--c-line);
  }
}
</style>
