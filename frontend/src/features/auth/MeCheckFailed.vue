<script setup lang="ts">
// 내 정보를 읽지 못해 이메일 인증 여부를 모를 때의 안내. 홈과 금융 화면이 함께 쓴다. 금융 API를 부르지 않고 내 정보만 다시 읽는다.
import { nextTick, onMounted, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { focusMainIfLost } from '@/app/logout'
import { useAuthStore } from '@/stores/auth'
import { AUTH_TEXT } from './texts'
import { useAuthSubmit } from './useAuthSubmit'
import './auth.css'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const { submitting, formError, maintenance, wait, limit, run } = useAuthSubmit([])
const root = ref<HTMLElement | null>(null)

async function load(): Promise<void> {
  await auth.loadMe()
}

// 이미 429 대기 중이면 남은 시간을 바로 보여 준다(대기 중에는 스토어가 요청을 보내지 않는다).
onMounted(() => {
  if (auth.meLimited()) void run(load)
})

async function retry(): Promise<void> {
  if (await run(load)) {
    // 미인증으로 확인되면 금융 화면은 기존 정책대로 이메일 인증 안내로 보낸다(홈은 홈 안에서 안내).
    if (auth.emailVerified === false && route.meta.access === 'verified') await router.replace('/verify-required')
    return focusMainIfLost()
  }
  await nextTick()
  // 요청 중 비활성이 된 버튼에서 포커스가 빠졌을 때만 되돌린다(대기 중이라 버튼이 비활성이면 안내 영역으로).
  if (document.activeElement !== document.body) return
  const button = root.value?.querySelector<HTMLButtonElement>('button:not(:disabled)')
  ;(button ?? root.value)?.focus({ preventScroll: true })
}
</script>

<template>
  <section ref="root" class="auth auth--app" tabindex="-1" :aria-label="AUTH_TEXT.meFailed">
    <div class="auth__state">
      <StatusMessage :title="AUTH_TEXT.meFailed" :detail="wait ? null : (formError ?? AUTH_TEXT.meFailedDetail)" live="polite" />
      <RouterLink v-if="maintenance" to="/maintenance" class="auth__link">{{ AUTH_TEXT.maintenanceLink }}</RouterLink>
      <div v-if="wait" class="auth__result">
        <RetryAfterNotice
          :title="wait.title"
          :detail="wait.detail"
          :remaining="limit.remaining.value"
          :initial-seconds="wait.initialSeconds"
          :label="AUTH_TEXT.retryLabel"
        />
      </div>
      <BaseButton :loading="submitting" :disabled="limit.active.value" @click="retry">{{ submitting ? AUTH_TEXT.retrying : AUTH_TEXT.retry }}</BaseButton>
    </div>
  </section>
</template>

<style scoped>
/* 안내 두 문장을 한 줄씩 보여 준다(좁은 화면에서 문장 중간이 끊기지 않게). */
:deep(.status-message__detail) {
  white-space: pre-line;
}

section:focus {
  outline: none;
}
</style>
