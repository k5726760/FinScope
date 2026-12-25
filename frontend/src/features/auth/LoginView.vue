<script setup lang="ts">
// P02 로그인(확정 시안 09-login). 성공 응답(200 + 토큰 모양)일 때만 세션을 시작하고, 돌아갈 곳은 내부 경로만 허용한다.
// 401 INVALID_CREDENTIALS는 어느 쪽이 틀렸는지 알리지 않는 서버 문구를 폼 오류로 보여 준다.
import { nextTick, onMounted, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import TextField from '@/components/base/TextField.vue'
import { login } from '@/api/endpoints/auth'
import { safeRedirect } from '@/app/guards'
import { useAuthStore } from '@/stores/auth'
import { takeFlowNotice } from './flowNotice'
import { AUTH_TEXT } from './texts'
import { useAuthSubmit } from './useAuthSubmit'
import './auth.css'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const email = ref('')
const password = ref('')
const notice = ref<string | null>(null)
const emailField = ref<InstanceType<typeof TextField> | null>(null)
const passwordField = ref<InstanceType<typeof TextField> | null>(null)

const form = useAuthSubmit(['email', 'password'])
const { submitting, fields, formError, maintenance, wait, limit, blocked } = form

onMounted(() => {
  const n = takeFlowNotice()
  if (n?.kind === 'session-expired') notice.value = AUTH_TEXT.loginRequired
  if (n?.kind === 'password-changed') notice.value = AUTH_TEXT.passwordChanged
  if (n?.kind === 'logged-out-all') notice.value = AUTH_TEXT.loggedOutAll
})

function focusFirstError(): void {
  void nextTick(() => {
    if (fields.value.email) emailField.value?.focus()
    else if (fields.value.password) passwordField.value?.focus()
  })
}

async function submit(): Promise<void> {
  if (blocked.value) return
  const local: Record<string, string> = {}
  if (email.value.trim() === '') local.email = AUTH_TEXT.requiredEmail
  if (password.value === '') local.password = AUTH_TEXT.requiredPassword
  if (Object.keys(local).length > 0) {
    form.clearMessages()
    fields.value = local
    focusFirstError()
    return
  }
  let failed = false
  await form.run(
    async () => {
      const res = await login({ email: email.value.trim(), password: password.value })
      const started = await auth.signIn(res?.accessToken)
      if (!started) {
        failed = true
        formError.value = AUTH_TEXT.serverError
        return
      }
      password.value = ''
      await router.replace(safeRedirect(route.query.redirect))
    },
    () => focusFirstError(),
  )
  if (failed) focusFirstError()
}
</script>

<template>
  <section class="auth" aria-labelledby="login-title">
    <h1 id="login-title" class="auth__title">{{ AUTH_TEXT.login }}</h1>
    <StatusMessage v-if="notice" class="auth__notice" :title="notice" live="polite" />
    <form class="auth__form" novalidate @submit.prevent="submit">
      <TextField
        ref="emailField"
        v-model="email"
        :label="AUTH_TEXT.email"
        type="email"
        name="email"
        autocomplete="email"
        inputmode="email"
        :error="fields.email ?? null"
      />
      <TextField
        ref="passwordField"
        v-model="password"
        :label="AUTH_TEXT.passwordLabel"
        type="password"
        name="password"
        autocomplete="current-password"
        revealable
        :reveal-text="AUTH_TEXT.reveal"
        :conceal-text="AUTH_TEXT.conceal"
        :error="fields.password ?? null"
      />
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
      <BaseButton type="submit" class="auth__submit" block :loading="submitting" :disabled="limit.active.value">{{ AUTH_TEXT.login }}</BaseButton>
    </form>
    <p class="auth__center">
      <RouterLink to="/password-reset" class="auth__link">{{ AUTH_TEXT.forgotPassword }}</RouterLink>
    </p>
    <p class="auth__switch">
      <span>{{ AUTH_TEXT.noAccount }}</span>
      <RouterLink to="/signup" class="auth__link">{{ AUTH_TEXT.signup }}</RouterLink>
    </p>
  </section>
</template>
