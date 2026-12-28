<script setup lang="ts">
// 비밀번호 변경(PUT /me/password). 204면 지금 토큰도 무효라 세션을 끝내고 로그인 화면으로 간다.
// 현재 비밀번호는 형식을 검사하거나 다듬지 않는다(이전 규칙으로 만든 비밀번호도 있다). 새 비밀번호 규칙은 서버가 판단한다.
import { nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import TextField from '@/components/base/TextField.vue'
import { changePassword } from '@/api/endpoints/account'
import { AUTH_TEXT } from '@/features/auth/texts'
import FormFeedback from './FormFeedback.vue'
import UnknownResult from './UnknownResult.vue'
import { MYPAGE_TEXT as T } from './texts'
import { useTokenEnding } from './useTokenEnding'

const emit = defineEmits<{ close: []; busy: [value: boolean] }>()

const formId = `password-${useId()}`
const current = ref('')
const next = ref('')
const confirm = ref('')
const refs = {
  currentPassword: ref<InstanceType<typeof TextField> | null>(null),
  newPassword: ref<InstanceType<typeof TextField> | null>(null),
  confirm: ref<InstanceType<typeof TextField> | null>(null),
}
const { currentPassword: currentField, newPassword: nextField, confirm: confirmField } = refs
const { submitting, fields, formError, maintenance, wait, limit, blocked, clearMessages, unknown, send, leaveUnknown } = useTokenEnding(['currentPassword', 'newPassword'], {
  path: '/login',
  notice: { kind: 'password-changed' },
})

function clear(): void {
  current.value = ''
  next.value = ''
  confirm.value = ''
}
watch(submitting, (v) => emit('busy', v))
onBeforeUnmount(clear)
onMounted(async () => {
  await nextTick()
  currentField.value?.focus()
})

async function focusFirstError(): Promise<void> {
  await nextTick()
  for (const name of ['currentPassword', 'newPassword', 'confirm'] as const) {
    if (fields.value[name]) return refs[name].value?.focus()
  }
}

async function submit(): Promise<void> {
  if (blocked.value) return
  const local: Record<string, string> = {}
  if (current.value === '') local.currentPassword = T.requiredCurrentPassword
  if (next.value === '') local.newPassword = AUTH_TEXT.requiredNewPassword
  else if (confirm.value !== next.value) local.confirm = AUTH_TEXT.passwordMismatch
  if (Object.keys(local).length > 0) {
    clearMessages()
    fields.value = local
    return focusFirstError()
  }
  const rejected = await send(() => changePassword(current.value, next.value), clear)
  if (!rejected) return
  // 현재 비밀번호가 틀렸을 때만 그 칸을 비운다. 새 비밀번호 두 칸은 다시 입력하지 않게 그대로 둔다.
  if (rejected.code === 'CURRENT_PASSWORD_MISMATCH') current.value = ''
  await focusFirstError()
}
</script>

<template>
  <UnknownResult v-if="unknown" :title="T.unknownTitle" :detail="T.unknownLoginDetail" @confirm="leaveUnknown" />
  <BaseDialog v-else :title="T.passwordChange" :busy="submitting" @close="emit('close')">
    <form :id="formId" class="body" novalidate @submit.prevent="submit">
      <p>{{ T.passwordNote }}</p>
      <TextField ref="currentField" v-model="current" :label="T.currentPassword" type="password" name="currentPassword" autocomplete="current-password" revealable :error="fields.currentPassword ?? null" :disabled="submitting" />
      <TextField
        ref="nextField"
        v-model="next"
        :label="AUTH_TEXT.newPassword"
        type="password"
        name="newPassword"
        autocomplete="new-password"
        revealable
        :help="fields.newPassword ? null : AUTH_TEXT.passwordRule"
        :error="fields.newPassword ?? null"
        :disabled="submitting"
      />
      <TextField ref="confirmField" v-model="confirm" :label="AUTH_TEXT.newPasswordConfirm" type="password" name="newPasswordConfirm" autocomplete="new-password" revealable :error="fields.confirm ?? null" :disabled="submitting" />
      <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" />
    </form>
    <template #footer>
      <BaseButton variant="secondary" :disabled="submitting" @click="emit('close')">{{ T.cancel }}</BaseButton>
      <BaseButton type="submit" :form="formId" :loading="submitting" :disabled="limit.active.value">{{ submitting ? T.withdrawing : T.change }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.body {
  display: grid;
  gap: 18px;
}
</style>
