<script setup lang="ts">
// P06 이메일 미인증 안내(확정 시안 13-email-verify, 앱 셸 안). 금융 메뉴는 숨기지 않고 이 화면으로 안내한다(D19).
// 재요청: 202 → 서버 안내 문구(확정 원문과 같으면 주요·일반·부가 정보로 나눠 표시), 204 → "이미 인증된 이메일입니다."(내 정보 다시 읽음),
// 429 → 서버 문구 + Retry-After. 202는 "발송을 요청했다"는 뜻이며 메일 도착을 뜻하지 않는다.
// 아이콘: 대기 = 봉투(액션 블루), 204(서버가 인증 완료라고 답함) = 봉투+체크(민트).
// 다른 탭에서 링크로 인증을 마치고 돌아오면(화면이 다시 보일 때) 내 정보를 다시 읽어 홈으로 보낸다.
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { requestEmailVerification } from '@/api/endpoints/auth'
import { safeRedirect } from '@/app/guards'
import { useAuthStore } from '@/stores/auth'
import { AUTH_TEXT } from './texts'
import { useAuthSubmit } from './useAuthSubmit'
import './auth.css'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const sent = ref<string | null>(null)
const alreadyVerified = ref(false)
const email = computed(() => auth.me?.email ?? null)
const sentStructured = computed(() => sent.value === AUTH_TEXT.resendAcceptedServer)
const form = useAuthSubmit([])
const { submitting, formError, maintenance, wait, limit } = form

function goOnIfVerified(): void {
  if (auth.me?.emailVerified === true && !alreadyVerified.value) {
    void router.replace(safeRedirect(route.query.redirect))
  }
}

async function recheck(): Promise<void> {
  if (document.visibilityState !== 'visible' || !auth.isAuthenticated) return
  try {
    await auth.loadMe()
  } catch {
    return
  }
  goOnIfVerified()
}

onMounted(() => {
  goOnIfVerified()
  document.addEventListener('visibilitychange', recheck)
})
onBeforeUnmount(() => document.removeEventListener('visibilitychange', recheck))

async function resend(): Promise<void> {
  sent.value = null
  await form.run(async () => {
    const result = await requestEmailVerification()
    if (result.kind === 'alreadyVerified') {
      alreadyVerified.value = true
      try {
        await auth.loadMe()
      } catch {
        // 서버가 이미 인증됐다고 답했다. 다음 화면 이동 때 가드가 다시 읽는다.
      }
      return
    }
    sent.value = result.message
  })
}
</script>

<template>
  <section class="auth auth--app" aria-labelledby="verify-headline">
    <div class="auth__state">
      <span class="auth__mail" :class="{ 'auth__mail--done': alreadyVerified }" aria-hidden="true">
        <AppIcon :name="alreadyVerified ? 'mailcheck' : 'mail'" />
      </span>
      <template v-if="alreadyVerified">
        <h2 id="verify-headline" class="auth__headline">{{ AUTH_TEXT.alreadyVerified }}</h2>
        <div class="auth__actions">
          <RouterLink to="/home" class="auth__primary-link">{{ AUTH_TEXT.goHome }}</RouterLink>
        </div>
      </template>
      <template v-else>
        <h2 id="verify-headline" class="auth__headline">
          <span class="auth__accent">{{ AUTH_TEXT.verifyHeadlineAccent }}</span>{{ AUTH_TEXT.verifyHeadlineRest }}
        </h2>
        <p v-if="email" class="auth__email">{{ email }}</p>
        <p class="auth__muted">{{ AUTH_TEXT.verifyResendHint }}</p>
        <div class="auth__actions">
          <BaseButton variant="secondary" block :loading="submitting" :disabled="limit.active.value" @click="resend">{{ AUTH_TEXT.verifyResend }}</BaseButton>
        </div>
        <div v-if="sent || wait || formError" class="auth__result">
          <div v-if="sent && sentStructured" class="auth__sent" role="status">
            <p class="auth__sent-title">{{ AUTH_TEXT.resendAcceptedTitle }}</p>
            <p class="auth__sent-body">{{ AUTH_TEXT.resendAcceptedBody }}</p>
            <div class="auth__sent-extra">
              <p>{{ AUTH_TEXT.resendAcceptedInterval }}</p>
              <p>{{ AUTH_TEXT.resendAcceptedQuota }}</p>
            </div>
          </div>
          <StatusMessage v-else-if="sent" class="auth__result--center" :title="sent" live="polite" />
          <RetryAfterNotice
            v-if="wait"
            :title="wait.title"
            :detail="wait.detail"
            :remaining="limit.remaining.value"
            :initial-seconds="wait.initialSeconds"
            :label="AUTH_TEXT.retryLabel"
          />
          <p v-if="formError" class="auth__form-error" role="alert">
            {{ formError }}
            <RouterLink v-if="maintenance" to="/maintenance" class="auth__link">{{ AUTH_TEXT.maintenanceLink }}</RouterLink>
          </p>
        </div>
      </template>
    </div>
  </section>
</template>
