<script setup lang="ts">
// [이메일 인증하기]의 확인이 실패했을 때의 안내. 인증 여부를 단정하지 않고, 화면을 옮기지 않은 이유만 알린다.
import { RouterLink } from 'vue-router'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { AUTH_TEXT } from './texts'
import type { useAuthSubmit } from './useAuthSubmit'

const props = defineProps<{ state: ReturnType<typeof useAuthSubmit> }>()
const { formError, maintenance, wait, limit } = props.state
</script>

<template>
  <div v-if="wait || formError" class="verify-failed">
    <RetryAfterNotice
      v-if="wait"
      :title="AUTH_TEXT.verifyCheckFailed"
      :detail="wait.detail ? `${wait.title} ${wait.detail}` : wait.title"
      :remaining="limit.remaining.value"
      :initial-seconds="wait.initialSeconds"
      :label="AUTH_TEXT.retryLabel"
    />
    <template v-else>
      <StatusMessage :title="AUTH_TEXT.verifyCheckFailed" :detail="formError" tone="danger" live="assertive" />
      <RouterLink v-if="maintenance" to="/maintenance" class="verify-failed__link">{{ AUTH_TEXT.maintenanceLink }}</RouterLink>
    </template>
  </div>
</template>

<style scoped>
.verify-failed {
  display: grid;
  gap: 8px;
  min-width: 0;
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.verify-failed__link {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  font-size: var(--fs-sm);
}
</style>
