<script setup lang="ts">
// 거래 내역 KPI 금액 전용 표시(A1, 2026-12-22 승인). 공통 MoneyText는 바꾸지 않고 같은 formatWon 결과를 그대로 쓴다.
// 기본은 한 줄이고, 칸보다 길 때만 쉼표 뒤(<wbr>)에서 줄을 바꾼다. 조각을 이은 글자는 원래 금액 문자열과 같다(생략·반올림 없음).
import { computed } from 'vue'
import { formatWon } from '@/utils/format'
import { amountSegments } from './display'

const props = withDefaults(defineProps<{ amount: number; tone?: 'plain' | 'income' | 'expense'; showPlus?: boolean }>(), {
  tone: 'plain',
  showPlus: false,
})

const segments = computed(() => amountSegments(formatWon(props.amount, props.showPlus)))
</script>

<template>
  <!-- prettier-ignore -->
  <span class="kpi-amount num" :class="`kpi-amount--${tone}`"><template v-for="(s, i) in segments" :key="i"><wbr v-if="i > 0" /><span class="kpi-amount__seg">{{ s }}</span></template></span>
</template>

<style scoped>
.kpi-amount {
  letter-spacing: -0.45px;
}

/* 조각 안에서는 줄을 바꾸지 않는다(숫자 중간 줄바꿈 금지). 조각 사이 <wbr>만 줄바꿈 자리다. */
.kpi-amount__seg {
  white-space: nowrap;
}

.kpi-amount--plain {
  color: var(--c-ink);
}

.kpi-amount--income {
  color: var(--c-income);
}

.kpi-amount--expense {
  color: var(--c-expense);
}
</style>
