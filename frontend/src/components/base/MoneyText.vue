<script setup lang="ts">
// 서버가 준 원 단위 정수를 표시만 한다. 계산·반올림하지 않는다. null은 0원으로 바꾸지 않고 대체 문구를 쓴다.
import { computed } from 'vue'
import { formatWon } from '@/utils/format'

const props = withDefaults(
  defineProps<{
    amount: number | null
    tone?: 'plain' | 'income' | 'expense' | 'excess' | 'signed'
    showPlus?: boolean
    fallback?: string
  }>(),
  { tone: 'plain', showPlus: false, fallback: '-' },
)

const text = computed(() => (props.amount === null ? props.fallback : formatWon(props.amount, props.showPlus)))
const toneClass = computed(() => {
  if (props.amount === null) return 'money--none'
  if (props.tone === 'signed') return props.amount < 0 ? 'money--expense' : 'money--plain'
  return `money--${props.tone}`
})
</script>

<template>
  <span class="money num" :class="toneClass">{{ text }}</span>
</template>

<style scoped>
.money {
  white-space: nowrap;
  letter-spacing: -0.45px;
}

.money--plain {
  color: var(--c-ink);
}

.money--income {
  color: var(--c-income);
}

.money--expense {
  color: var(--c-expense);
}

.money--excess {
  color: var(--c-excess);
}

.money--none {
  color: var(--c-muted);
}
</style>
