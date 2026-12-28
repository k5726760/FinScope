<script setup lang="ts">
// 점검 일정 등록·수정·취소(API §9.4). 안내용 일정이며 실제 점검은 서비스 점검 화면에서 시작하고 끝낸다. 취소하면 되돌릴 수 없다.
import { computed, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import TextField from '@/components/base/TextField.vue'
import { cancelMaintenanceWindow, createMaintenanceWindow, fetchMaintenanceWindow, updateMaintenanceWindow } from '@/api/endpoints/admin'
import { ApiError } from '@/api/errors'
import type { AdminMaintenanceWindow, MaintenanceWindowBody } from '@/api/types'
import { focusMainIfLost } from '@/app/logout'
import { usePageTitle } from '@/app/pageTitle'
import { formatKstDateTime } from '@/utils/format'
import ConfirmDialog from './ConfirmDialog.vue'
import DateTimeField from './DateTimeField.vue'
import EditActions from './EditActions.vue'
import EditFrame from './EditFrame.vue'
import TextArea from './TextArea.vue'
import { clearFlash, setFlash } from './flash'
import { routeId, textError, toInputTime, toServerTime, windowPeriod } from './input'
import { ADMIN_TEXT as T } from './texts'
import { useVersionedForm } from './useVersionedForm'

const LIST = '/admin/maintenance'
const route = useRoute()
const router = useRouter()
const isNew = route.path === `${LIST}/new`
const id = routeId(route.params.id)

const f = useVersionedForm({
  fields: ['title', 'body', 'scheduledStartAt', 'scheduledEndAt'],
  empty: () => ({ title: '', body: '', start: '', startBad: false, end: '', endBad: false }),
  toForm: (w: AdminMaintenanceWindow) => ({ title: w.title, body: w.body, start: toInputTime(w.scheduledStartAt), startBad: false, end: toInputTime(w.scheduledEndAt), endBad: false }),
  validate: (v) => {
    const errors: Record<string, string> = {}
    const title = textError(v.title, '제목은', 100, T.requiredTitle)
    const body = textError(v.body, '본문은', 2000, T.requiredBody)
    if (title) errors.title = title
    if (body) errors.body = body
    if (v.startBad) errors.scheduledStartAt = T.incompleteTime
    else if (v.start === '') errors.scheduledStartAt = T.requiredStart
    if (v.endBad) errors.scheduledEndAt = T.incompleteTime
    else if (v.end === '') errors.scheduledEndAt = T.requiredEnd
    return errors
  },
  fetch: isNew ? null : (signal) => (id === null ? Promise.reject(new ApiError({ kind: 'http', status: 404 })) : fetchMaintenanceWindow(id, signal)),
})
const { item, form, fields, submitting, busy, dirty, blocked, saved, root } = f
const cancelled = computed(() => item.value?.status === 'CANCELLED')
const confirming = ref(false)
usePageTitle(() => (cancelled.value ? T.windowDetail : null))

function body(): MaintenanceWindowBody {
  const v = form.value
  return {
    title: v.title,
    body: v.body,
    scheduledStartAt: toServerTime(v.start, item.value?.scheduledStartAt ?? null) ?? '',
    scheduledEndAt: toServerTime(v.end, item.value?.scheduledEndAt ?? null) ?? '',
  }
}

async function save(): Promise<void> {
  const next = await f.save((etag) => (isNew ? createMaintenanceWindow(body()) : updateMaintenanceWindow(id ?? 0, body(), etag)))
  if (!next) return
  if (!isNew) {
    saved.value = T.saved
    return
  }
  setFlash(T.windowCreated)
  await router.replace(`${LIST}/${next.item.id}`)
  await focusMainIfLost()
}

function openCancel(): void {
  saved.value = ''
  clearFlash()
  confirming.value = true
}

async function send(): Promise<void> {
  if (item.value) f.apply(await cancelMaintenanceWindow(item.value.id, f.currentEtag()))
}

async function onDone(): Promise<void> {
  confirming.value = false
  saved.value = T.windowCancelled
  await focusMainIfLost()
}

async function onClose(refresh: boolean): Promise<void> {
  confirming.value = false
  if (refresh) await f.load()
}
</script>

<template>
  <div ref="root" class="page">
    <EditFrame :f="f" :failed-text="T.windowsFailed" :missing-text="T.windowMissing" :list-path="LIST" :readonly="cancelled">
      <StatusMessage v-if="cancelled" :title="T.windowIsCancelled" :detail="T.windowReadonly" tone="warning" />
      <p v-else class="note">{{ T.windowNote }}</p>
      <dl v-if="item" class="facts facts--row">
        <dt>{{ T.status }}</dt>
        <dd>{{ cancelled ? T.cancelled : T.scheduled }}</dd>
        <dt>{{ T.updatedAt }}</dt>
        <dd class="num">{{ formatKstDateTime(item.updatedAt) }}</dd>
      </dl>
      <dl v-if="item && cancelled" class="facts">
        <dt>{{ T.title }}</dt>
        <dd>{{ item.title }}</dd>
        <dt>{{ T.body }}</dt>
        <dd class="pre">{{ item.body }}</dd>
        <dt>{{ T.windowPeriod }}</dt>
        <dd class="num">{{ windowPeriod(item) }}</dd>
      </dl>
      <form v-else id="window-form" class="form" novalidate @submit.prevent="save">
        <TextField v-model="form.title" :label="T.title" required :error="fields.title" :disabled="busy" />
        <TextArea v-model="form.body" :label="T.body" :max="2000" :rows="8" required :error="fields.body" :disabled="busy" />
        <div class="pair">
          <DateTimeField v-model="form.start" v-model:incomplete="form.startBad" :label="T.windowStart" required :error="fields.scheduledStartAt" :disabled="busy" />
          <DateTimeField v-model="form.end" v-model:incomplete="form.endBad" :label="T.windowEnd" required :error="fields.scheduledEndAt" :disabled="busy" />
        </div>
      </form>
      <template v-if="item && !cancelled" #latest>
        <dl class="facts">
          <dt>{{ T.title }}</dt>
          <dd>{{ item.title }}</dd>
          <dt>{{ T.body }}</dt>
          <dd class="pre">{{ item.body }}</dd>
          <dt>{{ T.windowPeriod }}</dt>
          <dd class="num">{{ windowPeriod(item) }}</dd>
        </dl>
      </template>
      <template #actions>
        <div class="form">
          <p v-if="!cancelled" class="note">{{ T.windowPublicNote }}</p>
          <!-- 취소된 일정은 [목록으로]만 남는다. 저장 버튼 자리(오른쪽)에 홀로 두지 않고 왼쪽에서 시작한다. -->
          <EditActions :class="{ 'only-back': cancelled }">
            <template v-if="item && !cancelled" #status>
              <BaseButton variant="danger" :disabled="blocked || dirty" :aria-describedby="dirty ? 'save-first' : undefined" @click="openCancel">{{ T.windowCancel }}</BaseButton>
            </template>
            <RouterLink :to="LIST" class="go go--secondary">{{ T.toList }}</RouterLink>
            <BaseButton v-if="!cancelled" type="submit" form="window-form" :loading="submitting" :disabled="blocked">{{ submitting ? T.saving : isNew ? T.windowCreateAction : T.save }}</BaseButton>
          </EditActions>
          <p v-if="item && !cancelled && dirty" id="save-first" class="note">{{ T.saveFirst }}</p>
        </div>
      </template>
    </EditFrame>
    <div v-if="f.status.value === 'missing'"><RouterLink :to="LIST" class="go go--secondary">{{ T.toList }}</RouterLink></div>

    <ConfirmDialog v-if="confirming && item" :title="T.windowCancelTitle" :confirm-label="T.windowCancel" danger :task="send" @close="onClose" @done="onDone">
      <dl class="facts">
        <dt>{{ T.title }}</dt>
        <dd>{{ item.title }}</dd>
        <dt>{{ T.windowPeriod }}</dt>
        <dd class="num">{{ windowPeriod(item) }}</dd>
      </dl>
      <p>{{ T.windowCancelDetail }}</p>
      <p>{{ T.windowCancelMode }}</p>
    </ConfirmDialog>
  </div>
</template>

<style scoped src="./admin.css"></style>

<style scoped>
.only-back :deep(.edit-actions__group--main) {
  margin-left: 0;
}
</style>
