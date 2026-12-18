<script setup lang="ts">
// 주요 문구 + 보조 문구 위계를 고정한 상태 표시. tone은 색과 함께 글자로도 구분되는 경우에만 쓴다(색만으로 상태를 전하지 않는다).
withDefaults(
  defineProps<{
    title: string
    detail?: string | null
    tone?: 'neutral' | 'warning' | 'danger'
    live?: 'off' | 'polite' | 'assertive'
  }>(),
  { detail: null, tone: 'neutral', live: 'off' },
)
</script>

<template>
  <div
    class="status-message"
    :class="`status-message--${tone}`"
    :role="live === 'assertive' ? 'alert' : live === 'polite' ? 'status' : undefined"
  >
    <p class="status-message__title">{{ title }}</p>
    <p v-if="detail" class="status-message__detail">{{ detail }}</p>
    <div v-if="$slots.default" class="status-message__actions"><slot /></div>
  </div>
</template>

<style scoped>
.status-message {
  display: grid;
  gap: 4px;
}

.status-message__title {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.status-message--warning .status-message__title {
  color: var(--c-warn);
}

.status-message--danger .status-message__title {
  color: var(--c-danger);
}

.status-message__detail {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.status-message__actions {
  margin-top: var(--space-2);
}
</style>
