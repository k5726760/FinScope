<script setup lang="ts">
// 홈 조회 실패 안내. 서버 문구를 그대로 보여 주고, 서버가 정한 대기 시간 동안에는 [다시 시도]를 막는다(끝나도 자동 요청하지 않는다).
import { computed, watch } from 'vue'
import { RouterLink } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { useRetryAfter } from '@/composables/useRetryAfter'
import { toTxFeedback } from '@/features/transactions/feedback'
import { TX_TEXT } from '@/features/transactions/texts'
import type { Failable } from './display'
import { HOME_TEXT as T } from './texts'

const props = withDefaults(
  defineProps<{
    /** 무엇을 불러오지 못했는지. 없으면 서버 문구가 제목이 된다(모두 실패했을 때) */
    title?: string | null
    source: Failable
  }>(),
  { title: null },
)
defineEmits<{ retry: [] }>()

const limit = useRetryAfter()
const feedback = computed(() => toTxFeedback(props.source.error))
const message = computed(() => (feedback.value.kind === 'ignore' ? null : feedback.value.message))
const initial = props.source.blockedSeconds() || null

watch(() => props.source.error, () => limit.start(props.source.blockedSeconds()), { immediate: true })
</script>

<template>
  <div class="card-failure">
    <RetryAfterNotice
      v-if="feedback.kind === 'wait' && (limit.active.value || initial === null)"
      :title="title ?? message ?? ''"
      :detail="title ? message : null"
      :remaining="limit.remaining.value"
      :initial-seconds="initial"
    />
    <StatusMessage v-else :title="title ?? message ?? ''" :detail="title && feedback.kind !== 'wait' ? message : null" tone="danger" live="polite" />
    <RouterLink v-if="feedback.kind === 'maintenance'" to="/maintenance" class="card-failure__link">{{ T.maintenanceLink }}</RouterLink>
    <p v-if="feedback.kind === 'message' && feedback.traceId" class="card-failure__trace num">{{ TX_TEXT.traceId(feedback.traceId) }}</p>
    <div><BaseButton class="card-failure__retry" variant="secondary" :aria-label="title ? `${T.retry}, ${title}` : undefined" :disabled="limit.active.value" @click="$emit('retry')">{{ T.retry }}</BaseButton></div>
  </div>
</template>

<style scoped>
.card-failure {
  text-wrap: pretty;
  display: grid;
  gap: 12px;
  align-content: start;
}

/* 점검 안내 링크: 글자 모양은 그대로 두고 누르는 높이만 44px로 넓힌다. */
.card-failure__link {
  display: flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-block: -4px;
  scroll-margin: 84px 0 100px;
  justify-self: start;
  font-size: var(--fs-sm);
}

.card-failure__trace {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  overflow-wrap: anywhere;
}

.card-failure__retry {
  scroll-margin: 84px 0 100px;
}
</style>
