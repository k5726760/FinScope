<script setup lang="ts">
// P03 회원가입(확정 시안 10-signup). 비밀번호 확인은 화면에서만 비교하고(서버로 보내지 않음), 형식·길이·닉네임 규칙은 서버 판정을 따른다.
// 가입(201) 뒤 같은 입력으로 로그인해 이메일 인증 안내로 보낸다(시안 흐름: 가입 → 이메일 인증). 인증 메일 재요청 API가 JWT를 요구하기 때문이다.
// 자동 로그인이 실패하면 가입 완료 안내와 함께 로그인 화면으로 보낸다(이메일만 메모리로 넘기고 비밀번호는 넘기지 않는다).
import { nextTick, ref } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import TextField from '@/components/base/TextField.vue'
import { login, signup } from '@/api/endpoints/auth'
import { useAuthStore } from '@/stores/auth'
import { setFlowNotice } from './flowNotice'
import { AUTH_TEXT } from './texts'
import { useAuthSubmit } from './useAuthSubmit'
import './auth.css'

const router = useRouter()
const auth = useAuthStore()

const email = ref('')
const password = ref('')
const passwordConfirm = ref('')
const nickname = ref('')
const refs = {
  email: ref<InstanceType<typeof TextField> | null>(null),
  password: ref<InstanceType<typeof TextField> | null>(null),
  passwordConfirm: ref<InstanceType<typeof TextField> | null>(null),
  nickname: ref<InstanceType<typeof TextField> | null>(null),
}
const emailField = refs.email
const passwordField = refs.password
const passwordConfirmField = refs.passwordConfirm
const nicknameField = refs.nickname

const ORDER = ['email', 'password', 'passwordConfirm', 'nickname'] as const
const form = useAuthSubmit(['email', 'password', 'nickname'], { EMAIL_ALREADY_EXISTS: 'email' })
const { submitting, fields, formError, maintenance, wait, limit, blocked } = form

function focusFirstError(): void {
  void nextTick(() => {
    const first = ORDER.find((k) => fields.value[k])
    if (first) refs[first].value?.focus()
  })
}

/** 가입은 됐다. 같은 입력으로 로그인해 인증 안내로 간다. 로그인이 안 되면 로그인 화면으로. */
async function continueAfterSignup(address: string, secret: string): Promise<void> {
  try {
    const res = await login({ email: address, password: secret })
    if (await auth.signIn(res?.accessToken)) {
      await router.replace('/verify-required')
      return
    }
  } catch {
    // 아래로(가입은 이미 완료됨)
  }
  setFlowNotice({ kind: 'signup-login-required', email: address })
  await router.replace('/login')
}

async function submit(): Promise<void> {
  if (blocked.value) return
  const local: Record<string, string> = {}
  if (email.value.trim() === '') local.email = AUTH_TEXT.requiredEmail
  if (password.value === '') local.password = AUTH_TEXT.requiredPassword
  if (password.value !== passwordConfirm.value) local.passwordConfirm = AUTH_TEXT.passwordMismatch
  if (Object.keys(local).length > 0) {
    form.clearMessages()
    fields.value = local
    focusFirstError()
    return
  }
  const address = email.value.trim()
  const secret = password.value
  let created = false
  await form.run(
    async () => {
      await signup({ email: address, password: secret, nickname: nickname.value })
      created = true
    },
    () => focusFirstError(),
  )
  if (!created) return
  password.value = ''
  passwordConfirm.value = ''
  submitting.value = true
  try {
    await continueAfterSignup(address, secret)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <section class="auth" aria-labelledby="signup-title">
    <h1 id="signup-title" class="auth__title">{{ AUTH_TEXT.signup }}</h1>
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
        name="new-password"
        autocomplete="new-password"
        revealable
        :reveal-text="AUTH_TEXT.reveal"
        :conceal-text="AUTH_TEXT.conceal"
        :help="fields.password ? null : AUTH_TEXT.passwordRule"
        :error="fields.password ?? null"
      />
      <TextField
        ref="passwordConfirmField"
        v-model="passwordConfirm"
        :label="AUTH_TEXT.passwordConfirm"
        type="password"
        name="new-password-confirm"
        autocomplete="new-password"
        revealable
        :reveal-text="AUTH_TEXT.reveal"
        :conceal-text="AUTH_TEXT.conceal"
        :error="fields.passwordConfirm ?? null"
      />
      <TextField
        ref="nicknameField"
        v-model="nickname"
        :label="AUTH_TEXT.nickname"
        name="nickname"
        autocomplete="nickname"
        :help="AUTH_TEXT.nicknameHelp"
        :error="fields.nickname ?? null"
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
      <BaseButton type="submit" class="auth__submit" block :loading="submitting" :disabled="limit.active.value">{{ AUTH_TEXT.signup }}</BaseButton>
    </form>
    <p class="auth__switch">
      <span>{{ AUTH_TEXT.haveAccount }}</span>
      <RouterLink to="/login" class="auth__link">{{ AUTH_TEXT.login }}</RouterLink>
    </p>
  </section>
</template>
