<script setup lang="ts">
// 429·503 대기 안내(확정 시안 25-rate-limit). 첫 문장만 경고색(#A45100), 나머지는 본문색, 남은 시간은 서버 Retry-After 값만.
// 화면 읽기 프로그램에는 안내가 나타날 때 한 번만 알린다(role=alert 안의 시간은 시작 때 값으로 고정). 매초 바뀌는 시간 표시는 aria-hidden.
import { computed } from 'vue'
import { formatRetryAfter } from '@/composables/useRetryAfter'

const props = withDefaults(
  defineProps<{
    title: string
    detail?: string | null
    /** 남은 초(0이면 시간 줄을 감춘다) */
    remaining?: number
    /** 안내가 나타난 시점의 초(알림용, 바뀌지 않는다). 없으면 시간 알림 없음 */
    initialSeconds?: number | null
    label?: string
  }>(),
  { detail: null, remaining: 0, initialSeconds: null, label: '다시 시도 가능:' },
)

const announced = computed(() => (props.initialSeconds && props.initialSeconds > 0 ? `${props.label} ${formatRetryAfter(props.initialSeconds)}` : null))
</script>

<template>
  <div class="retry-notice">
    <p role="alert" class="retry-notice__message">
      <span class="retry-notice__title">{{ title }}</span>
      <span v-if="detail" class="retry-notice__detail">{{ detail }}</span>
      <span v-if="announced" class="visually-hidden">{{ announced }}</span>
    </p>
    <p v-if="remaining > 0" class="retry-notice__time" aria-hidden="true">
      {{ label }} <strong class="retry-notice__value num">{{ formatRetryAfter(remaining) }}</strong>
    </p>
  </div>
</template>

<style scoped>
.retry-notice {
  display: grid;
  gap: 10px;
  padding: 18px 20px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
  word-break: keep-all;
  overflow-wrap: break-word;
}

.retry-notice__message {
  display: grid;
  gap: 4px;
  margin: 0;
}

.retry-notice__title {
  color: var(--c-warn);
  font-weight: var(--fw-bold);
}

.retry-notice__detail {
  color: var(--c-body);
  font-size: var(--fs-sm);
}

.retry-notice__time {
  margin: 0;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.retry-notice__value {
  color: var(--c-warn);
  font-weight: var(--fw-bold);
}
</style>
