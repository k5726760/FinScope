<script setup lang="ts">
// 서비스 점검 시작·안내 수정·종료(GET·PUT /admin/service-mode). 켜는 순간 회원 기능이 중단되고, 예상 종료 시각이 지나도 자동으로 끝나지 않는다.
import { computed, ref } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import { fetchServiceMode, updateServiceMode } from '@/api/endpoints/admin'
import type { ServiceModeBody, ServiceModeState } from '@/api/types'
import { useServiceStatusStore } from '@/stores/serviceStatus'
import { formatKstDateTime } from '@/utils/format'
import ConfirmDialog from './ConfirmDialog.vue'
import DateTimeField from './DateTimeField.vue'
import EditFrame from './EditFrame.vue'
import TextArea from './TextArea.vue'
import { textError, toInputTime, toServerTime } from './input'
import { ADMIN_TEXT as T } from './texts'
import { useVersionedForm } from './useVersionedForm'

const service = useServiceStatusStore()
const f = useVersionedForm({
  fields: ['message', 'expectedEndAt'],
  empty: () => ({ message: '', end: '', endBad: false }),
  toForm: (m: ServiceModeState) => ({ message: m.message ?? '', end: toInputTime(m.expectedEndAt), endBad: false }),
  validate: (v) => {
    const errors: Record<string, string> = {}
    const message = textError(v.message, '안내 문구는', 500, null)
    if (message) errors.message = message
    if (v.endBad) errors.expectedEndAt = T.incompleteTime
    return errors
  },
  fetch: fetchServiceMode,
})
const { item, form, fields, submitting, busy, blocked, saved, root } = f
const on = computed(() => item.value?.enabled === true)
const dialog = ref<'start' | 'end' | null>(null)

/** 공백만 입력한 문구는 입력하지 않은 것으로 본다. */
function body(): ServiceModeBody {
  const v = form.value
  return { enabled: true, message: v.message.trim() === '' ? null : v.message, expectedEndAt: toServerTime(v.end, item.value?.expectedEndAt ?? null) }
}

/** 다른 화면의 점검 안내와 이동 제한이 바뀐 상태를 바로 따르게 한다. */
async function syncStatus(): Promise<void> {
  try {
    await service.refresh()
  } catch {
    // 상태 조회만 실패했다. 방금 서버가 돌려준 저장 결과를 쓴다.
    const m = item.value
    if (m) service.status = { mode: m.enabled ? 'ON' : 'OFF', message: m.message, expectedEndAt: m.expectedEndAt, checkedAt: m.updatedAt }
  }
}

async function save(): Promise<void> {
  if (!(await f.save((etag) => updateServiceMode(body(), etag)))) return
  saved.value = T.saved
  await syncStatus()
}

function openStart(): void {
  if (!blocked.value && f.check()) dialog.value = 'start'
}

function openEnd(): void {
  saved.value = ''
  dialog.value = 'end'
}

async function send(): Promise<void> {
  const next = dialog.value === 'start' ? body() : { enabled: false, message: null, expectedEndAt: null }
  f.apply(await updateServiceMode(next, f.currentEtag()))
}

async function onDone(): Promise<void> {
  saved.value = dialog.value === 'start' ? T.started : T.ended
  dialog.value = null
  await syncStatus()
}

/** 충돌했거나 결과를 알 수 없으면 입력은 두고 실제 상태를 다시 읽는다. */
async function onClose(refresh: boolean): Promise<void> {
  dialog.value = null
  if (!refresh) return
  await f.recheck()
  await syncStatus()
}
</script>

<template>
  <div ref="root" class="page">
    <EditFrame :f="f" :failed-text="T.modeFailed">
      <section v-if="item" class="current" :aria-label="T.modeCurrent">
        <dl class="facts facts--row">
          <dt>{{ T.modeCurrent }}</dt>
          <dd class="current__state" :class="{ 'current__state--on': on }">{{ on ? T.modeOnState : T.modeOffState }}</dd>
          <dt>{{ T.modeChanged }}</dt>
          <dd class="num">{{ formatKstDateTime(item.updatedAt) }}</dd>
        </dl>
        <BaseButton v-if="on" :disabled="blocked" @click="openEnd">{{ T.modeEnd }}</BaseButton>
      </section>
      <p class="note">{{ on ? T.modeOnNote : T.modeNote }}</p>
      <form id="mode-form" class="form" novalidate @submit.prevent="on ? save() : openStart()">
        <TextArea v-model="form.message" :label="`${T.message} (선택)`" :max="500" :rows="4" :help="T.messageHelp" :error="fields.message" :disabled="busy" />
        <DateTimeField v-model="form.end" v-model:incomplete="form.endBad" class="half" :label="`${T.expectedEnd} (선택)`" :help="on ? null : T.expectedHelp" :error="fields.expectedEndAt" :disabled="busy" />
      </form>
      <template v-if="item" #latest>
        <dl class="facts">
          <dt>{{ T.modeCurrent }}</dt>
          <dd>{{ on ? T.modeOnState : T.modeOffState }}</dd>
          <dt>{{ T.message }}</dt>
          <dd class="pre">{{ item.message ?? T.notEntered }}</dd>
          <dt>{{ T.expectedEnd }}</dt>
          <dd class="num">{{ formatKstDateTime(item.expectedEndAt) ?? T.notEntered }}</dd>
        </dl>
      </template>
      <template #actions>
        <div class="actions">
          <BaseButton type="submit" form="mode-form" :variant="on ? 'secondary' : 'primary'" :loading="submitting" :disabled="blocked">{{ submitting ? T.saving : on ? T.modeSave : T.modeStart }}</BaseButton>
        </div>
      </template>
    </EditFrame>

    <ConfirmDialog v-if="dialog === 'start'" :title="T.startTitle" :confirm-label="T.modeStart" danger :check-label="T.startCheck" :task="send" @close="onClose" @done="onDone">
      <dl class="facts impact">
        <dt>{{ T.impactUsers }}</dt>
        <dd>{{ T.impactUsersValue }}</dd>
        <dt>{{ T.impactOff }}</dt>
        <dd>{{ T.impactOffValue }}</dd>
        <dt>{{ T.impactKeep }}</dt>
        <dd>{{ T.impactKeepValue }}</dd>
        <dt>{{ T.impactScreen }}</dt>
        <dd>{{ T.impactScreenValue }}</dd>
        <dt>{{ T.impactAdmin }}</dt>
        <dd>{{ T.impactAdminValue }}</dd>
        <dt>{{ T.message }}</dt>
        <dd class="pre">{{ body().message ?? T.notEntered }}</dd>
        <dt>{{ T.expectedEnd }}</dt>
        <dd class="num">{{ formatKstDateTime(body().expectedEndAt) ?? T.notEntered }}</dd>
      </dl>
      <template #pinned>
        <dl class="facts impact">
          <dt>{{ T.impactEnd }}</dt>
          <dd>{{ T.impactEndValue }}</dd>
        </dl>
      </template>
    </ConfirmDialog>
    <ConfirmDialog v-if="dialog === 'end'" :title="T.endTitle" :confirm-label="T.modeEnd" :task="send" @close="onClose" @done="onDone">
      <p>{{ T.endDetail }}</p>
    </ConfirmDialog>
  </div>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.current {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  max-width: 760px;
}

.current__state {
  font-weight: var(--fw-bold);
}

.current__state--on {
  color: var(--c-warn);
}

/* 나눠 놓은 두 목록의 열을 맞춘다. */
@media (min-width: 761px) {
  .impact {
    grid-template-columns: 9.5rem minmax(0, 1fr);
  }
}

.half {
  max-width: 370px;
}
</style>
