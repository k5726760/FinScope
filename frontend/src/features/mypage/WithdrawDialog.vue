<script setup lang="ts">
// 회원 탈퇴. 삭제 경고 → 현재 비밀번호와 확인란 → 서버가 비밀번호 확인(POST /me/password-verification) → 마지막 확인 → 탈퇴 요청 1건
// (POST /me/withdrawal). 앞의 확인은 안내용이고 서버는 탈퇴 요청에서 비밀번호와 모든 조건을 다시 확인한다. 탈퇴 요청의 204에서만 완료다.
// 비밀번호 확인이 실패하거나 결과를 받지 못하면 아무것도 바뀌지 않았으므로 입력 단계에 머문다. 결과 불명 안내는 탈퇴 요청에만 쓴다.
// 단계가 바뀔 때마다 포커스는 제목으로 가고 위험 버튼에 두지 않는다. 서버가 분명히 거부하면 입력 단계로 돌아가 이유를 보여 준다.
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import TextField from '@/components/base/TextField.vue'
import { verifyPassword, withdraw } from '@/api/endpoints/account'
import { useAuthStore } from '@/stores/auth'
import FormFeedback from './FormFeedback.vue'
import UnknownResult from './UnknownResult.vue'
import { MYPAGE_TEXT as T } from './texts'
import { useTokenEnding } from './useTokenEnding'

const emit = defineEmits<{ close: []; busy: [value: boolean] }>()

const auth = useAuthStore()
const id = useId()
const formId = `withdraw-${id}`
const warningId = `withdraw-warning-${id}`
const dialog = ref<InstanceType<typeof BaseDialog> | null>(null)
const field = ref<InstanceType<typeof TextField> | null>(null)
const password = ref('')
const agreed = ref(false)
const step = ref<'form' | 'last'>('form')
const { submitting, fields, formError, maintenance, wait, limit, blocked, run, unknown, send, leaveUnknown } = useTokenEnding(['currentPassword'], {
  path: '/',
  notice: { kind: 'withdrawn' },
})

function clear(): void {
  password.value = ''
  agreed.value = false
}
// 비밀번호 확인 중에는 닫을 수 있다(서버에서 바뀌는 것이 없다). 탈퇴 요청 중에만 닫기와 화면 이동을 막는다.
const checking = computed(() => submitting.value && step.value === 'form')
const withdrawing = computed(() => submitting.value && step.value === 'last')
watch(withdrawing, (v) => emit('busy', v))
let closed = false
onBeforeUnmount(() => {
  closed = true
  clear()
})

async function show(next: 'form' | 'last'): Promise<void> {
  step.value = next
  await nextTick()
  dialog.value?.focusHeading()
}

async function toLast(): Promise<void> {
  if (blocked.value || !agreed.value || password.value === '') return
  // 입력란이 잠기며 포커스가 창 밖으로 빠지지 않게 먼저 제목으로 옮긴다.
  dialog.value?.focusHeading()
  const verified = await run(() => verifyPassword(password.value))
  // 확인하는 동안 창을 닫았거나 세션이 끝났으면 늦게 온 결과를 쓰지 않는다.
  if (closed || !auth.isAuthenticated) return
  if (verified) {
    await show('last')
    return
  }
  if (fields.value.currentPassword) password.value = ''
  await nextTick()
  field.value?.focus()
}

async function submit(): Promise<void> {
  if (step.value !== 'last') return
  const rejected = await send(() => withdraw(password.value), clear)
  if (!rejected || !auth.isAuthenticated) return
  const mismatch = !!rejected.fields.currentPassword
  if (mismatch) password.value = ''
  await show('form')
  if (mismatch) field.value?.focus()
}
</script>

<template>
  <UnknownResult v-if="unknown" :title="T.withdrawUnknownTitle" :detail="T.withdrawUnknownDetail" @confirm="leaveUnknown" />
  <BaseDialog v-else ref="dialog" :title="step === 'form' ? T.withdraw : T.withdrawLastTitle" :busy="withdrawing" :describedby="warningId" @close="emit('close')">
    <div class="body">
      <p :id="warningId" class="warning">탈퇴하면 <strong>계정과 저장된 데이터가 삭제</strong>되며<br /><strong>복구할 수 없습니다.</strong></p>
      <form v-if="step === 'form'" :id="formId" class="body" novalidate @submit.prevent="toLast">
        <TextField ref="field" v-model="password" :label="T.currentPassword" type="password" name="currentPassword" autocomplete="current-password" revealable :disabled="checking" :error="fields.currentPassword ?? null" />
        <label class="agree"><input v-model="agreed" type="checkbox" name="agree" :disabled="checking" /><span>{{ T.withdrawAgree }}</span></label>
        <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" />
      </form>
      <p v-else class="target">{{ T.withdrawLastTarget }}<strong>{{ auth.me?.email }}</strong></p>
    </div>
    <template #footer>
      <BaseButton variant="secondary" :disabled="withdrawing" @click="emit('close')">{{ T.cancel }}</BaseButton>
      <BaseButton v-if="step === 'form'" key="next" type="submit" :form="formId" variant="danger" :loading="checking" :disabled="!agreed || password === '' || blocked">{{ checking ? T.withdrawing : T.withdrawNext }}</BaseButton>
      <BaseButton v-else key="withdraw" variant="danger" :loading="submitting" @click="submit">{{ submitting ? T.withdrawing : T.withdraw }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.body {
  display: grid;
  gap: 16px;
}

.warning {
  font-size: 1rem;
  line-height: 1.7;
}

.warning strong {
  color: var(--c-danger);
}

.agree {
  display: flex;
  align-items: center;
  gap: 12px;
  min-height: var(--touch-min);
  cursor: pointer;
}

.agree input {
  flex: none;
  width: 20px;
  height: 20px;
  margin: 0;
  accent-color: var(--c-brand);
}

.target {
  display: grid;
  gap: 4px;
  padding: 14px 16px;
  border-radius: var(--radius-control);
  background: var(--c-side);
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.target strong {
  color: var(--c-ink);
  font-size: 1rem;
  overflow-wrap: anywhere;
}
</style>
