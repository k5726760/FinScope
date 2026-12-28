<script setup lang="ts">
// P04 메일 링크 확인(/email-verification#token=…). 토큰은 읽은 즉시 주소에서 지우고 이 화면의 메모리에만 둔다.
// 204일 때만 완료로 보여 준다. 쓸 수 없는 토큰(400)은 서버 문구, 429·503은 대기 안내 뒤 같은 토큰으로 다시 시도할 수 있다.
// 링크에 토큰이 없거나 서버가 INVALID_TOKEN이면 "유효하지 않거나 만료된 링크입니다."(토큰 없으면 요청하지 않음). 다른 400은 서버 문구.
// 로그인한 회원이 이미 인증을 마쳤으면 쓸 수 없는 링크여도 다시 요청하라고 하지 않고, 본인 이메일과 함께 이미 인증됐다고 알린다.
// 상태 아이콘(2026-12-22 확정): 확인 중·재시도 = 봉투(액션 블루), 완료 = 봉투+체크(민트, 204 뒤 또는 이미 인증된 본인), 실패 = 봉투+X(위험 색). 장식이라 aria-hidden.
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { confirmEmailVerification } from '@/api/endpoints/auth'
import { useAuthStore } from '@/stores/auth'
import { takeHashToken } from './linkToken'
import { AUTH_TEXT } from './texts'
import { useAuthSubmit } from './useAuthSubmit'
import './auth.css'

type Phase = 'checking' | 'done' | 'invalid' | 'retry'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const phase = ref<Phase>('checking')
const invalidMessage = ref<string>(AUTH_TEXT.invalidLink)
let token: string | null = null

const form = useAuthSubmit(['token'])
const { submitting, formError, maintenance, wait, limit } = form
const signedIn = computed(() => auth.isAuthenticated)
/** 지금 로그인한 회원이 이미 인증을 마쳤는지. 링크로 알아낸 정보가 아니므로 다른 회원의 인증 여부는 드러나지 않는다. */
const selfVerified = computed(() => signedIn.value && auth.emailVerified === true)
const icon = computed(() =>
  phase.value === 'done' || (phase.value === 'invalid' && selfVerified.value)
    ? { name: 'mailcheck' as const, mod: 'auth__mail--done' }
    : phase.value === 'invalid'
      ? { name: 'mailx' as const, mod: 'auth__mail--fail' }
      : { name: 'mail' as const, mod: null },
)

async function confirm(): Promise<void> {
  if (token === null || token === '') {
    phase.value = 'invalid'
    return
  }
  const value = token
  const ok = await form.run(
    async () => {
      await confirmEmailVerification(value)
    },
    (fb) => {
      if (fb.status === 400) {
        // 쓸 수 없는 토큰·형식 오류는 다시 시도해도 같다. 토큰을 버린다.
        token = null
        invalidMessage.value = fb.code === 'INVALID_TOKEN' ? AUTH_TEXT.invalidLink : (fb.fields.token ?? fb.form ?? AUTH_TEXT.invalidLink)
        formError.value = null
        phase.value = 'invalid'
      } else {
        phase.value = 'retry'
      }
    },
  )
  if (ok) {
    token = null
    phase.value = 'done'
    if (auth.isAuthenticated) {
      try {
        await auth.loadMe()
      } catch {
        // 다음 화면 이동 때 가드가 다시 읽는다.
      }
    }
  }
}

function startFromLink(): void {
  token = takeHashToken(router)
  phase.value = 'checking'
  invalidMessage.value = AUTH_TEXT.invalidLink
  form.clearMessages()
  void confirm()
}

onMounted(startFromLink)
// 같은 탭에서 다른 링크를 열어 주소의 #만 바뀐 경우(화면이 다시 만들어지지 않음)에도 토큰을 읽고 지운다.
watch(
  () => route.hash,
  (hash) => {
    if (hash) startFromLink()
  },
)
</script>

<template>
  <section class="auth" aria-labelledby="ev-title">
    <h1 id="ev-title" class="auth__title">{{ AUTH_TEXT.verifyTitle }}</h1>
    <div class="auth__state" :aria-busy="phase === 'checking' ? 'true' : undefined">
      <span class="auth__mail" :class="icon.mod" aria-hidden="true"><AppIcon :name="icon.name" /></span>
      <p v-if="phase === 'checking'" class="auth__headline" role="status">{{ AUTH_TEXT.verifyChecking }}</p>

      <template v-else-if="phase === 'done'">
        <p class="auth__headline" role="status">{{ AUTH_TEXT.verifyDone }}</p>
        <div class="auth__actions">
          <RouterLink v-if="signedIn" to="/home" class="auth__primary-link">{{ AUTH_TEXT.goHome }}</RouterLink>
          <RouterLink v-else to="/login" class="auth__primary-link">{{ AUTH_TEXT.login }}</RouterLink>
        </div>
      </template>

      <template v-else-if="phase === 'invalid' && selfVerified">
        <p class="auth__headline" role="status">{{ AUTH_TEXT.alreadyVerified }}</p>
        <p class="auth__email">{{ auth.me?.email }}</p>
        <div class="auth__actions">
          <RouterLink to="/home" class="auth__primary-link">{{ AUTH_TEXT.goHome }}</RouterLink>
        </div>
      </template>

      <template v-else-if="phase === 'invalid'">
        <div class="auth__result auth__result--center">
          <StatusMessage :title="invalidMessage" :detail="AUTH_TEXT.verifyLinkRetry" tone="danger" live="assertive" />
        </div>
        <div class="auth__actions">
          <RouterLink v-if="signedIn" to="/verify-required" class="auth__primary-link">{{ AUTH_TEXT.verifyGoGuide }}</RouterLink>
          <RouterLink v-else to="/login" class="auth__primary-link">{{ AUTH_TEXT.login }}</RouterLink>
        </div>
      </template>

      <template v-else>
        <div class="auth__result">
          <RetryAfterNotice
            v-if="wait"
            :title="wait.title"
            :detail="wait.detail"
            :remaining="limit.remaining.value"
            :initial-seconds="wait.initialSeconds"
            :label="AUTH_TEXT.retryLabel"
          />
          <p v-if="formError" class="auth__form-error auth__result--center" role="alert">
            {{ formError }}
            <RouterLink v-if="maintenance" to="/maintenance" class="auth__link">{{ AUTH_TEXT.maintenanceLink }}</RouterLink>
          </p>
        </div>
        <div class="auth__actions">
          <BaseButton block :loading="submitting" :disabled="limit.active.value" @click="confirm">{{ AUTH_TEXT.retry }}</BaseButton>
        </div>
      </template>
    </div>
  </section>
</template>
