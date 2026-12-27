<script setup lang="ts">
// 관리자 권한 부여(API §9.3): 회원 번호 입력 → 회원 확인 → 네 값 표시 → 확인 창 → 부여.
// 부여 요청은 입력값이 아니라 확인 응답의 회원 번호로만 보낸다. 번호를 고치면 확인 결과를 바로 지우고, 늦게 온 이전 응답은 버린다.
// 화면의 확인은 실수를 막는 용도다. 대상의 존재·이메일 인증·현재 권한과 요청한 관리자의 권한은 서버가 부여할 때 다시 확인한다.
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import TextField from '@/components/base/TextField.vue'
import { fetchAdminUser, grantAdmin } from '@/api/endpoints/admin'
import type { AdminUser } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { useAuthSubmit } from '@/features/auth/useAuthSubmit'
import FormFeedback from '@/features/mypage/FormFeedback.vue'
import ConfirmDialog from './ConfirmDialog.vue'
import { ADMIN_TEXT as T } from './texts'

const emit = defineEmits<{ start: []; done: [changed: boolean]; refresh: [] }>()

const { submitting, fields, formError, maintenance, wait, limit, blocked, clearMessages, run } = useAuthSubmit([])
const number = ref('')
const found = ref<AdminUser | null>(null)
const target = ref<AdminUser | null>(null)
const field = ref<InstanceType<typeof TextField> | null>(null)
let controller: AbortController | null = null
let changed = false

function clearFound(): void {
  controller?.abort()
  controller = null
  found.value = null
  target.value = null
  clearMessages()
}

// 입력이 바뀌는 즉시 지운다(다음 화면 갱신을 기다리지 않는다).
watch(number, clearFound, { flush: 'sync' })

async function lookup(): Promise<void> {
  if (blocked.value) return
  clearFound()
  emit('start')
  const text = number.value.trim()
  const id = /^[1-9]\d*$/.test(text) ? Number(text) : 0
  if (!Number.isSafeInteger(id) || id === 0) {
    fields.value = { userId: text === '' ? T.grantRequired : T.grantInvalid }
    field.value?.focus()
    return
  }
  const mine = (controller = new AbortController())
  const trigger = document.activeElement
  await run(async () => {
    try {
      const user = await fetchAdminUser(id, mine.signal)
      if (mine === controller) found.value = user
    } catch (e) {
      if (mine === controller) throw e
    }
  })
  // 확인 중 비활성된 버튼은 초점을 잃는다. 그 사이 다른 곳으로 옮겼으면 건드리지 않는다.
  await nextTick()
  if (document.activeElement === document.body && trigger instanceof HTMLElement && trigger.isConnected) trigger.focus({ preventScroll: true })
}

async function send(): Promise<void> {
  if (target.value) changed = await grantAdmin(target.value.userId)
}

function onDone(): void {
  number.value = ''
  clearFound()
  emit('done', changed)
}

/** 거부됐거나 결과를 알 수 없으면 확인한 내용이 이미 달라졌을 수 있다. 지우고 다시 확인하게 한다. */
function onClose(refresh: boolean): void {
  target.value = null
  if (!refresh) return
  clearFound()
  emit('refresh')
}

const offSession = onSessionEnd(() => {
  number.value = ''
  clearFound()
})
onBeforeUnmount(() => {
  offSession()
  controller?.abort()
  controller = null
})
</script>

<template>
  <section class="grant" aria-labelledby="grant-title">
    <h2 id="grant-title" class="grant__title">{{ T.grantTitle }}</h2>
    <p class="note">{{ T.grantNote }}</p>
    <form class="grant__form" novalidate @submit.prevent="lookup">
      <TextField ref="field" v-model="number" class="grant__field" :label="T.userId" inputmode="numeric" required :error="fields.userId" />
      <div class="grant__check">
        <BaseButton type="submit" variant="secondary" :loading="submitting" :disabled="limit.active.value">{{ submitting ? T.lookingUp : T.lookup }}</BaseButton>
      </div>
    </form>
    <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" />
    <div aria-live="polite">
      <div v-if="found" class="found">
        <dl class="facts facts--row">
          <dt>{{ T.userId }}</dt>
          <dd class="num">{{ found.userId }}</dd>
          <dt>{{ T.email }}</dt>
          <dd>{{ found.email }}</dd>
          <dt>{{ T.currentRole }}</dt>
          <dd>{{ T.role[found.role] }}</dd>
          <dt>{{ T.emailVerified }}</dt>
          <dd>{{ found.emailVerified ? T.verified : T.unverified }}</dd>
        </dl>
        <p v-if="found.role === 'ROLE_ADMIN'" class="found__stop">{{ T.alreadyAdmin }}</p>
        <p v-else-if="!found.emailVerified" class="found__stop">{{ T.grantUnverified }}</p>
        <div v-else><BaseButton @click="target = found">{{ T.grant }}</BaseButton></div>
      </div>
    </div>

    <ConfirmDialog v-if="target" :title="T.grantConfirmTitle" :confirm-label="T.grant" :check-label="T.grantCheck" :task="send" @close="onClose" @done="onDone">
      <dl class="facts">
        <dt>{{ T.email }}</dt>
        <dd>{{ target.email }}</dd>
        <dt>{{ T.userId }}</dt>
        <dd class="num">{{ target.userId }}</dd>
      </dl>
      <p>{{ T.grantEffect }}</p>
      <p>{{ T.grantLogout }}</p>
    </ConfirmDialog>
  </section>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.grant {
  display: grid;
  gap: 14px;
  max-width: 760px;
  margin-top: 12px;
}

.grant__title {
  font-size: var(--fs-lg);
}

.grant__form {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}

.grant__field {
  flex: 0 1 280px;
}

/* 라벨 높이만큼 내려 입력란과 나란히 둔다(오류가 생겨도 버튼이 움직이지 않는다). */
.grant__check {
  flex: none;
  padding-top: calc(1lh + 5px);
  font-size: var(--fs-sm);
}

.found {
  display: grid;
  gap: 16px;
  padding: 18px 20px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
}

.found__stop {
  color: var(--c-warn);
  font-weight: var(--fw-semibold);
}
</style>
