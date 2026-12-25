<script setup lang="ts">
// 대화상자 안의 서버 안내: 대기(429·503), 폼 오류(점검 링크 포함), 충돌·결과 불명 안내.
import { RouterLink } from 'vue-router'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import { AUTH_TEXT } from '@/features/auth/texts'
import type { WaitNotice } from '@/features/auth/useAuthSubmit'
import type { SaveNotice } from './useProfileSave'

withDefaults(defineProps<{ wait: WaitNotice | null; remaining: number; error: string | null; maintenance: boolean; notice?: SaveNotice | null }>(), { notice: null })
</script>

<template>
  <div v-if="wait || error || notice" class="feedback">
    <RetryAfterNotice v-if="wait" :title="wait.title" :detail="wait.detail" :remaining="remaining" :initial-seconds="wait.initialSeconds" :label="AUTH_TEXT.retryLabel" />
    <p v-if="error" class="feedback__error" role="alert">
      {{ error }}
      <RouterLink v-if="maintenance" to="/maintenance" class="feedback__link">{{ AUTH_TEXT.maintenanceLink }}</RouterLink>
    </p>
    <div v-if="notice" class="feedback__notice" role="alert">
      <p class="feedback__title">{{ notice.title }}</p>
      <p>{{ notice.detail }}</p>
      <slot v-if="notice.latest" />
    </div>
  </div>
</template>

<style scoped>
.feedback {
  display: grid;
  gap: 12px;
}

.feedback__error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.feedback__link {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
}

.feedback__notice {
  display: grid;
  gap: 4px;
  padding: 14px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
  font-size: var(--fs-sm);
}

.feedback__title {
  color: var(--c-warn);
  font-weight: var(--fw-bold);
}
</style>
