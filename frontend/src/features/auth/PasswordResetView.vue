<script setup lang="ts">
// P05 비밀번호 찾기(요청, 확정 시안 14) + 메일 링크 확인(/password-reset#token=…) + 새 비밀번호 입력.
// 요청: 계정 유무와 관계없이 서버가 같은 202 문구를 주므로 그대로 보여 준다(존재 여부를 화면에서 추측하지 않는다).
// 링크: 토큰은 읽은 즉시 주소에서 지우고 메모리에만 둔다. 서버가 쓸 수 있다고 답한 뒤에만 새 비밀번호 입력란을 보여 준다(P7-11B).
// 쓸 수 없는 링크(400)는 만료 화면, 429·5xx·네트워크 오류는 만료와 구분해 다시 시도할 수 있게 한다. 두 화면 모두 입력란이 없다.
// 재설정: 확인 뒤에 만료·사용됐을 수 있으므로 서버가 토큰을 다시 검사한다. 204일 때만 완료이며 기존 로그인은 모두 무효가 되므로 이 탭의 세션도 끝낸다.
import { nextTick, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import TextField from '@/components/base/TextField.vue'
import { confirmPasswordReset, requestPasswordReset, verifyPasswordResetToken } from '@/api/endpoints/auth'
import { focusMainIfLost } from '@/app/logout'
import { useAuthStore } from '@/stores/auth'
import { takeHashToken } from './linkToken'
import { AUTH_TEXT } from './texts'
import { useAuthSubmit } from './useAuthSubmit'
import type { AuthFeedback } from './feedback'
import './auth.css'

type Mode = 'request' | 'checking' | 'retry' | 'invalid' | 'confirm' | 'done'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const mode = ref<Mode>('request')
const invalidMessage = ref<string>(AUTH_TEXT.invalidLink)
let token: string | null = null

// 요청
const email = ref('')
const sent = ref<string | null>(null)
const emailField = ref<InstanceType<typeof TextField> | null>(null)
const req = useAuthSubmit(['email'])

// 링크 확인
const check = useAuthSubmit(['token'])

// 새 비밀번호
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
  invalidMessage.value = AUTH_TEXT.invalidLink
  if (token === '') {
    token = null
    mode.value = 'invalid'
    return
  }
  mode.value = 'checking'
  void checkLink()
}

/** 쓸 수 없는 링크의 안내 문구. INVALID_TOKEN은 확정 문구, 형식 오류 등 다른 400은 서버 문구. */
function invalidText(fb: AuthFeedback): string {
  return fb.code === 'INVALID_TOKEN' ? AUTH_TEXT.invalidLink : (fb.fields.token ?? fb.form ?? AUTH_TEXT.invalidLink)
}

/** 링크를 확인한다. 확인하는 동안 같은 탭에서 다른 링크를 열었으면 이전 결과는 버리고 새 링크를 확인한다. */
async function checkLink(): Promise<void> {
  if (token === null || check.submitting.value) return
  if (check.limit.active.value) {
    mode.value = 'retry'
    return
  }
  const value = token
  const fromRetry = mode.value === 'retry'
  let next = 'retry' as Mode
  const ok = await check.run(
    () => verifyPasswordResetToken(value),
    (fb) => {
      if (fb.status !== 400) return
      next = 'invalid'
      invalidMessage.value = invalidText(fb)
    },
  )
  if (token !== value) {
    invalidMessage.value = AUTH_TEXT.invalidLink
    check.clearMessages()
    await checkLink()
    return
  }
  mode.value = ok ? 'confirm' : next
  if (mode.value === 'invalid') token = null
  // [다시 시도] 버튼이 사라졌으면 포커스를 다음에 쓸 곳으로 옮긴다.
  if (!fromRetry || mode.value === 'retry') return
  await nextTick()
  if (mode.value === 'confirm') newPasswordField.value?.focus()
  else await focusMainIfLost()
}

/** 비밀번호 찾기 화면으로 바꾼다(같은 주소). 메일을 보내거나 이메일을 채우지 않는다. */
async function requestAgain(): Promise<void> {
  mode.value = 'request'
  await nextTick()
  emailField.value?.focus()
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
      // 기다리는 동안 같은 탭에서 다른 링크를 열었다. 이전 링크의 결과로 새 링크를 버리지 않는다.
      if (token !== value) {
        conf.clearMessages()
        return
      }
      if (fb.status === 400 && !fb.fields.newPassword) {
        // 확인한 뒤 만료되거나 사용된 링크(또는 토큰 형식 오류): 같은 링크로는 다시 할 수 없다.
        token = null
        invalidMessage.value = invalidText(fb)
        newPassword.value = ''
        newPasswordConfirm.value = ''
        mode.value = 'invalid'
        void focusMainIfLost()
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

    <div v-else-if="mode !== 'request'" class="auth__state" :aria-busy="mode === 'checking' ? 'true' : undefined">
      <span class="auth__mail" :class="{ 'auth__mail--fail': mode === 'invalid' }" aria-hidden="true">
        <AppIcon :name="mode === 'invalid' ? 'mailx' : 'mail'" />
      </span>
      <p v-if="mode === 'checking'" class="auth__headline" role="status">{{ AUTH_TEXT.resetChecking }}</p>

      <template v-else-if="mode === 'invalid'">
        <div class="auth__result auth__result--center">
          <StatusMessage :title="invalidMessage" :detail="AUTH_TEXT.resetLinkRetry" tone="danger" live="assertive" />
        </div>
        <div class="auth__actions">
          <BaseButton block @click="requestAgain">{{ AUTH_TEXT.resetRequestAgain }}</BaseButton>
        </div>
        <RouterLink to="/login" class="auth__link">{{ AUTH_TEXT.backToLogin }}</RouterLink>
      </template>

      <template v-else>
        <p class="auth__headline">{{ AUTH_TEXT.resetCheckFailed }}</p>
        <div class="auth__result">
          <RetryAfterNotice
            v-if="check.wait.value"
            :title="check.wait.value.title"
            :detail="check.wait.value.detail"
            :remaining="check.limit.remaining.value"
            :initial-seconds="check.wait.value.initialSeconds"
            :label="AUTH_TEXT.retryLabel"
          />
          <p v-if="check.formError.value" class="auth__form-error auth__result--center" role="alert">
            {{ check.formError.value }}
            <RouterLink v-if="check.maintenance.value" to="/maintenance" class="auth__link">{{ AUTH_TEXT.maintenanceLink }}</RouterLink>
          </p>
        </div>
        <div class="auth__actions">
          <BaseButton block :loading="check.submitting.value" :disabled="check.limit.active.value" @click="checkLink">{{ AUTH_TEXT.retry }}</BaseButton>
        </div>
      </template>
    </div>

    <template v-else>
      <p class="auth__lead">{{ AUTH_TEXT.resetLead }}</p>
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

<style scoped>
/* 좁은 화면에서 마지막 어절("주세요.")만 다음 줄에 남지 않게 줄 길이를 고르게 한다. */
.auth__result--center :deep(.status-message__detail),
.auth__form-error.auth__result--center {
  text-wrap: balance;
}
</style>
