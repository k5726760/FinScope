<script setup lang="ts">
// P05 비밀번호 찾기(요청, 확정 시안 14) + 메일 링크 확인(/password-reset#token=…, 새 비밀번호 입력).
// 요청: 계정 유무와 관계없이 서버가 같은 202 문구를 주므로 그대로 보여 준다(존재 여부를 화면에서 추측하지 않는다).
// 확인: 토큰은 읽은 즉시 주소에서 지우고 메모리에만 둔다. 204일 때만 완료이며 기존 로그인은 모두 무효가 되므로 이 탭의 세션도 끝낸다.
// 쓸 수 없는 토큰이면 서버 문구와 함께 재설정 메일 요청 양식을 보여 준다.
import { nextTick, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import TextField from '@/components/base/TextField.vue'
import { confirmPasswordReset, requestPasswordReset } from '@/api/endpoints/auth'
import { useAuthStore } from '@/stores/auth'
import { takeHashToken } from './linkToken'
import { AUTH_TEXT } from './texts'
import { useAuthSubmit } from './useAuthSubmit'
import './auth.css'

type Mode = 'request' | 'confirm' | 'done'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const mode = ref<Mode>('request')
const tokenProblem = ref<string | null>(null)
let token: string | null = null

// 요청
const email = ref('')
const sent = ref<string | null>(null)
const emailField = ref<InstanceType<typeof TextField> | null>(null)
const req = useAuthSubmit(['email'])

// 확인
const newPassword = ref('')
const newPasswordConfirm = ref('')
const newPasswordField = ref<InstanceType<typeof TextField> | null>(null)
const newPasswordConfirmField = ref<InstanceType<typeof TextField> | null>(null)
const conf = useAuthSubmit(['newPassword', 'token'])

function startFromLink(): void {
  token = takeHashToken(router)
  if (token === null) return
  newPassword.value = ''
  newPasswordConfirm.value = ''
  conf.clearMessages()
  // 같은 화면이 재사용될 때 이전 요청 양식의 입력·결과를 남기지 않는다(서버 대기 시간은 유지).
  email.value = ''
  sent.value = null
  req.clearMessages()
  if (token === '') {
    token = null
    tokenProblem.value = AUTH_TEXT.invalidLink
    mode.value = 'request'
    return
  }
  tokenProblem.value = null
  mode.value = 'confirm'
}

onMounted(startFromLink)
// 같은 탭에서 다른 링크를 열어 주소의 #만 바뀐 경우에도 토큰을 읽고 지운다.
watch(
  () => route.hash,
  (hash) => {
    if (hash) startFromLink()
  },
)

async function submitRequest(): Promise<void> {
  if (req.blocked.value) return
  sent.value = null
  if (email.value.trim() === '') {
    req.clearMessages()
    req.fields.value = { email: AUTH_TEXT.requiredEmail }
    void nextTick(() => emailField.value?.focus())
    return
  }
  await req.run(
    async () => {
      sent.value = (await requestPasswordReset(email.value.trim())) ?? null
    },
    () => void nextTick(() => req.fields.value.email && emailField.value?.focus()),
  )
}

function focusConfirmError(): void {
  void nextTick(() => {
    if (conf.fields.value.newPassword) newPasswordField.value?.focus()
    else if (conf.fields.value.newPasswordConfirm) newPasswordConfirmField.value?.focus()
  })
}

async function submitConfirm(): Promise<void> {
  if (conf.blocked.value || token === null) return
  const local: Record<string, string> = {}
  if (newPassword.value === '') local.newPassword = AUTH_TEXT.requiredNewPassword
  if (newPassword.value !== newPasswordConfirm.value) local.newPasswordConfirm = AUTH_TEXT.passwordMismatch
  if (Object.keys(local).length > 0) {
    conf.clearMessages()
    conf.fields.value = local
    focusConfirmError()
    return
  }
  const value = token
  const ok = await conf.run(
    async () => {
      await confirmPasswordReset(value, newPassword.value)
    },
    (fb) => {
      if (fb.status === 400 && !fb.fields.newPassword) {
        // 쓸 수 없는 토큰(또는 토큰 형식 오류): 같은 링크로는 다시 할 수 없다. 요청 양식으로 바꾼다.
        token = null
        tokenProblem.value = fb.code === 'INVALID_TOKEN' ? AUTH_TEXT.invalidLink : (fb.fields.token ?? fb.form ?? AUTH_TEXT.invalidLink)
        newPassword.value = ''
        newPasswordConfirm.value = ''
        mode.value = 'request'
        return
      }
      focusConfirmError()
    },
  )
  if (!ok) return
  token = null
  newPassword.value = ''
  newPasswordConfirm.value = ''
  // 서버가 기존 로그인 토큰을 모두 무효로 했다. 이 탭에 남은 세션도 정리한다.
  if (auth.isAuthenticated) auth.endSession()
  mode.value = 'done'
}
</script>

<template>
  <section class="auth" aria-labelledby="reset-title">
    <h1 id="reset-title" class="auth__title">{{ AUTH_TEXT.resetTitle }}</h1>

    <template v-if="mode === 'done'">
      <div class="auth__result auth__result--center">
        <StatusMessage :title="AUTH_TEXT.resetDone" :detail="AUTH_TEXT.resetDoneDetail" live="polite" />
        <RouterLink to="/login" class="auth__primary-link">{{ AUTH_TEXT.login }}</RouterLink>
      </div>
    </template>

    <template v-else-if="mode === 'confirm'">
      <form class="auth__form" novalidate @submit.prevent="submitConfirm">
        <TextField
          ref="newPasswordField"
          v-model="newPassword"
          :label="AUTH_TEXT.newPassword"
          type="password"
          name="new-password"
          autocomplete="new-password"
          revealable
          :reveal-text="AUTH_TEXT.reveal"
          :conceal-text="AUTH_TEXT.conceal"
          :help="conf.fields.value.newPassword ? null : AUTH_TEXT.passwordRule"
          :error="conf.fields.value.newPassword ?? null"
        />
        <TextField
          ref="newPasswordConfirmField"
          v-model="newPasswordConfirm"
          :label="AUTH_TEXT.newPasswordConfirm"
          type="password"
          name="new-password-confirm"
          autocomplete="new-password"
          revealable
          :reveal-text="AUTH_TEXT.reveal"
          :conceal-text="AUTH_TEXT.conceal"
          :error="conf.fields.value.newPasswordConfirm ?? null"
        />
        <RetryAfterNotice
          v-if="conf.wait.value"
          :title="conf.wait.value.title"
          :detail="conf.wait.value.detail"
          :remaining="conf.limit.remaining.value"
          :initial-seconds="conf.wait.value.initialSeconds"
          :label="AUTH_TEXT.retryLabel"
        />
        <p v-if="conf.formError.value" class="auth__form-error" role="alert">
          {{ conf.formError.value }}
          <RouterLink v-if="conf.maintenance.value" to="/maintenance" class="auth__link">{{ AUTH_TEXT.maintenanceLink }}</RouterLink>
        </p>
        <BaseButton type="submit" class="auth__submit" block :loading="conf.submitting.value" :disabled="conf.limit.active.value">
          {{ AUTH_TEXT.resetSubmit }}
        </BaseButton>
      </form>
    </template>

    <template v-else>
      <StatusMessage
        v-if="tokenProblem"
        class="auth__notice auth__result--center"
        :title="tokenProblem"
        :detail="AUTH_TEXT.resetLinkRetry"
        tone="danger"
        live="assertive"
      />
      <p v-else class="auth__lead">{{ AUTH_TEXT.resetLead }}</p>
      <form class="auth__form" novalidate @submit.prevent="submitRequest">
        <TextField
          ref="emailField"
          v-model="email"
          :label="AUTH_TEXT.email"
          type="email"
          name="email"
          autocomplete="email"
          inputmode="email"
          :error="req.fields.value.email ?? null"
        />
        <StatusMessage v-if="sent" :title="sent" live="polite" />
        <RetryAfterNotice
          v-if="req.wait.value"
          :title="req.wait.value.title"
          :detail="req.wait.value.detail"
          :remaining="req.limit.remaining.value"
          :initial-seconds="req.wait.value.initialSeconds"
          :label="AUTH_TEXT.retryLabel"
        />
        <p v-if="req.formError.value" class="auth__form-error" role="alert">
          {{ req.formError.value }}
          <RouterLink v-if="req.maintenance.value" to="/maintenance" class="auth__link">{{ AUTH_TEXT.maintenanceLink }}</RouterLink>
        </p>
        <BaseButton type="submit" class="auth__submit" block :loading="req.submitting.value" :disabled="req.limit.active.value">
          {{ AUTH_TEXT.resetSend }}
        </BaseButton>
      </form>
      <p class="auth__center">
        <RouterLink to="/login" class="auth__link">{{ AUTH_TEXT.backToLogin }}</RouterLink>
      </p>
    </template>
  </section>
</template>
