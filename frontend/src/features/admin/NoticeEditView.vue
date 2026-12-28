<script setup lang="ts">
// 공지 작성·수정·게시·게시 취소·삭제(API §9.4). 본문은 일반 텍스트다. 작성하면 초안이고, 게시해야 공개된다.
import { computed, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import TextField from '@/components/base/TextField.vue'
import { createNotice, deleteNotice, fetchAdminNotice, setNoticePublished, updateNotice } from '@/api/endpoints/admin'
import { ApiError } from '@/api/errors'
import type { AdminNotice, NoticeBody } from '@/api/types'
import { focusMainIfLost } from '@/app/logout'
import { usePageTitle } from '@/app/pageTitle'
import { formatKstDateTime } from '@/utils/format'
import ConfirmDialog from './ConfirmDialog.vue'
import DateTimeField from './DateTimeField.vue'
import EditActions from './EditActions.vue'
import EditFrame from './EditFrame.vue'
import TextArea from './TextArea.vue'
import { clearFlash, setFlash } from './flash'
import { noticePeriod, routeId, textError, toInputTime, toServerTime } from './input'
import { ADMIN_TEXT as T } from './texts'
import { useVersionedForm } from './useVersionedForm'

const LIST = '/admin/notices'
const route = useRoute()
const router = useRouter()
const isNew = route.path === `${LIST}/new`
const id = routeId(route.params.id)

const f = useVersionedForm({
  fields: ['title', 'body', 'publishStartsAt', 'publishEndsAt'],
  empty: () => ({ title: '', body: '', pinned: false, starts: '', startsBad: false, ends: '', endsBad: false }),
  toForm: (n: AdminNotice) => ({ title: n.title, body: n.body, pinned: n.pinned, starts: toInputTime(n.publishStartsAt), startsBad: false, ends: toInputTime(n.publishEndsAt), endsBad: false }),
  validate: (v) => {
    const errors: Record<string, string> = {}
    const title = textError(v.title, '제목은', 100, T.requiredTitle)
    const body = textError(v.body, '본문은', 5000, T.requiredBody)
    if (title) errors.title = title
    if (body) errors.body = body
    if (v.startsBad) errors.publishStartsAt = T.incompleteTime
    if (v.endsBad) errors.publishEndsAt = T.incompleteTime
    return errors
  },
  fetch: isNew ? null : (signal) => (id === null ? Promise.reject(new ApiError({ kind: 'http', status: 404 })) : fetchAdminNotice(id, signal)),
})
const { item, form, fields, submitting, busy, dirty, blocked, saved, root } = f

usePageTitle(() => (f.status.value === 'missing' ? T.noticesTitle : null))

const live = computed(() => item.value?.status === 'PUBLISHED')
const dialog = ref<'publish' | 'unpublish' | 'remove' | null>(null)
const dialogText = computed(() => {
  if (dialog.value === 'publish') return { title: T.publishTitle, detail: T.publishDetail, action: T.publish }
  if (dialog.value === 'unpublish') return { title: T.unpublishTitle, detail: T.unpublishDetail, action: T.unpublish }
  return { title: T.removeTitle, detail: T.removeDetail, action: T.remove }
})

function body(): NoticeBody {
  const v = form.value
  return {
    title: v.title,
    body: v.body,
    pinned: v.pinned,
    publishStartsAt: toServerTime(v.starts, item.value?.publishStartsAt ?? null),
    publishEndsAt: toServerTime(v.ends, item.value?.publishEndsAt ?? null),
  }
}

async function save(): Promise<void> {
  const next = await f.save((etag) => (isNew ? createNotice(body()) : updateNotice(id ?? 0, body(), etag)))
  if (!next) return
  if (!isNew) {
    saved.value = T.saved
    return
  }
  setFlash(T.noticeCreated)
  await router.replace(`${LIST}/${next.item.id}`)
  await focusMainIfLost()
}

function open(name: 'publish' | 'unpublish' | 'remove'): void {
  saved.value = ''
  clearFlash()
  dialog.value = name
}

async function send(): Promise<void> {
  const n = item.value
  if (!n) return
  if (dialog.value === 'remove') await deleteNotice(n.id, f.currentEtag())
  else f.apply(await setNoticePublished(n.id, dialog.value === 'publish', f.currentEtag()))
}

async function onDone(): Promise<void> {
  const what = dialog.value
  dialog.value = null
  if (what !== 'remove') {
    saved.value = what === 'publish' ? T.publishDone : T.unpublishDone
    return
  }
  f.useLatest()
  setFlash(T.removed)
  await router.replace(LIST)
  await focusMainIfLost()
}

/** 확인 창에서 충돌했거나 결과를 알 수 없으면 현재 상태를 다시 읽는다. 이미 지워졌으면 없는 공지로 보인다. */
async function onClose(refresh: boolean): Promise<void> {
  dialog.value = null
  if (refresh) await f.load()
}
</script>

<template>
  <div ref="root" class="page">
    <EditFrame :f="f" :failed-text="T.noticeFailed" :missing-text="T.noticeMissing" :missing-detail="T.noticeMissingDetail" :list-path="LIST">
      <dl v-if="item" class="facts facts--row">
        <dt>{{ T.status }}</dt>
        <dd>{{ live ? T.published : T.draft }}</dd>
        <dt>{{ T.updatedAt }}</dt>
        <dd class="num">{{ formatKstDateTime(item.updatedAt) }}</dd>
      </dl>
      <form id="notice-form" class="form" novalidate @submit.prevent="save">
        <TextField v-model="form.title" :label="T.title" required :error="fields.title" :disabled="busy" />
        <TextArea v-model="form.body" :label="T.body" :max="5000" :rows="12" required :error="fields.body" :disabled="busy" />
        <div class="pair">
          <DateTimeField v-model="form.starts" v-model:incomplete="form.startsBad" :label="T.startsAt" :help="T.startsHelp" :error="fields.publishStartsAt" :disabled="busy" />
          <DateTimeField v-model="form.ends" v-model:incomplete="form.endsBad" :label="T.endsAt" :help="T.endsHelp" :error="fields.publishEndsAt" :disabled="busy" />
        </div>
        <div>
          <label class="check"><input v-model="form.pinned" type="checkbox" :disabled="busy" />{{ T.pinLabel }}</label>
          <p class="note">{{ T.pinHelp }}</p>
        </div>
      </form>
      <template v-if="item" #latest>
        <dl class="facts">
          <dt>{{ T.title }}</dt>
          <dd>{{ item.title }}</dd>
          <dt>{{ T.body }}</dt>
          <dd class="pre">{{ item.body }}</dd>
          <dt>{{ T.status }}</dt>
          <dd>{{ live ? T.published : T.draft }}{{ item.pinned ? ` · ${T.pinned}` : '' }}</dd>
          <dt>{{ T.period }}</dt>
          <dd class="num">{{ noticePeriod(item) }}</dd>
        </dl>
      </template>
      <template #actions>
        <div class="form">
          <p class="note">{{ live ? T.liveNote : T.draftNote }}</p>
          <EditActions>
            <template v-if="item" #status>
              <BaseButton variant="secondary" :disabled="blocked || dirty" :aria-describedby="dirty ? 'save-first' : undefined" @click="open(live ? 'unpublish' : 'publish')">{{ live ? T.unpublish : T.publish }}</BaseButton>
              <BaseButton variant="danger" :disabled="blocked || dirty" :aria-describedby="dirty ? 'save-first' : undefined" @click="open('remove')">{{ T.remove }}</BaseButton>
            </template>
            <RouterLink :to="LIST" class="go go--secondary">{{ T.toList }}</RouterLink>
            <BaseButton type="submit" form="notice-form" :loading="submitting" :disabled="blocked">{{ submitting ? T.saving : isNew ? T.noticeCreateAction : T.save }}</BaseButton>
          </EditActions>
          <p v-if="item && dirty" id="save-first" class="note">{{ T.saveFirst }}</p>
        </div>
      </template>
    </EditFrame>
    <div v-if="f.status.value === 'missing'"><RouterLink :to="LIST" class="go go--secondary">{{ T.toList }}</RouterLink></div>

    <ConfirmDialog v-if="dialog && item" :title="dialogText.title" :confirm-label="dialogText.action" :danger="dialog === 'remove'" :task="send" @close="onClose" @done="onDone">
      <dl class="facts">
        <dt>{{ T.title }}</dt>
        <dd>{{ item.title }}</dd>
        <template v-if="dialog === 'publish'">
          <dt>{{ T.period }}</dt>
          <dd class="num">{{ noticePeriod(item) }}</dd>
        </template>
      </dl>
      <p>{{ dialogText.detail }}</p>
    </ConfirmDialog>
  </div>
</template>

<style scoped src="./admin.css"></style>
