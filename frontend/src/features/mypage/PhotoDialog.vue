<script setup lang="ts">
// 프로필 사진 등록·변경(PUT /me/profile-image). 요청 횟수 제한(1시간 10회)에는 실패도 들어가므로 먼저 화면에서 형식·용량·크기를 본다.
// 미리보기는 서버에 저장될 모습(회전 정보 미적용, 가운데 정사각형, 투명은 흰색)과 같게 그린다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import UserAvatar from '@/components/base/UserAvatar.vue'
import { uploadProfileImage } from '@/api/endpoints/account'
import { useAuthStore } from '@/stores/auth'
import { useProfileImageStore } from '@/stores/profileImage'
import FormFeedback from './FormFeedback.vue'
import { checkPhoto, drawStoredPreview } from './photoFile'
import { MYPAGE_TEXT as T } from './texts'
import { useProfileSave } from './useProfileSave'

const emit = defineEmits<{ close: []; saved: [message: string]; busy: [value: boolean] }>()

const auth = useAuthStore()
const image = useProfileImageStore()
const registering = !auth.me?.hasProfileImage
const input = ref<HTMLInputElement | null>(null)
const pick = ref<InstanceType<typeof BaseButton> | null>(null)
const canvas = ref<HTMLCanvasElement | null>(null)
const file = ref<File | null>(null)
const fileName = ref<string | null>(null)
const checking = ref(false)
const problem = ref<string | null>(null)
const errorId = `photo-error-${useId()}`
const rulesId = `photo-rules-${useId()}`
let seq = 0

// 413은 서버 공통 문구가 CSV 업로드용이 아니라 사진용으로 오므로 서버 문구를 그대로 쓴다.
const { fields, formError, maintenance, wait, limit, notice, busy, blocked, save, clearMessages } = useProfileSave(['file'], { FILE_TOO_LARGE: 'file' })
const error = computed(() => problem.value ?? fields.value.file ?? null)
const ready = computed(() => file.value !== null && !checking.value)

watch(busy, (v) => emit('busy', v))
function focusPick(): void {
  ;(pick.value?.$el as HTMLButtonElement | undefined)?.focus()
}
onMounted(async () => {
  await nextTick()
  focusPick()
})
onBeforeUnmount(() => {
  seq += 1
  file.value = null
})

async function onPicked(e: Event): Promise<void> {
  const el = e.target as HTMLInputElement
  const chosen = el.files?.[0] ?? null
  el.value = '' // 같은 파일을 다시 고를 수 있게
  if (!chosen || busy.value) return
  const mine = ++seq
  file.value = null
  fileName.value = chosen.name
  problem.value = null
  notice.value = null
  clearMessages()
  checking.value = true
  const result = await checkPhoto(chosen)
  if (mine !== seq) return
  let found = result.ok ? null : result.problem
  if (result.ok && canvas.value) {
    try {
      await drawStoredPreview(result.upright, canvas.value)
    } catch {
      found = 'unreadable'
    }
    if (mine !== seq) return
  }
  checking.value = false
  if (found) problem.value = T.photoErrors[found]
  else file.value = chosen
}

async function submit(): Promise<void> {
  const chosen = file.value
  if (!chosen || !ready.value || blocked.value) return
  const ok = await save((etag) => uploadProfileImage(chosen, etag), image.markChanged)
  if (ok) emit('saved', T.photoSaved)
  else if (fields.value.file) {
    await nextTick()
    focusPick()
  }
}
</script>

<template>
  <BaseDialog :title="registering ? T.photoRegisterTitle : T.photoChangeTitle" :busy="busy" @close="emit('close')">
    <div class="body">
      <p>{{ T.photoLead }}</p>
      <div class="picker">
        <p class="picker__name" :class="{ 'picker__name--none': !fileName }">{{ fileName ?? T.photoNone }}</p>
        <input ref="input" class="picker__input" type="file" accept=".jpg,.jpeg,.png,image/jpeg,image/png" tabindex="-1" aria-hidden="true" :disabled="busy" @change="onPicked" />
        <BaseButton ref="pick" variant="secondary" :disabled="busy" :aria-describedby="error ? `${errorId} ${rulesId}` : rulesId" @click="input?.click()">{{ T.photoPick }}</BaseButton>
      </div>
      <p v-if="error" :id="errorId" class="error" role="alert">{{ error }}</p>
      <p v-if="checking" class="muted" role="status">{{ T.photoChecking }}</p>
      <figure v-show="ready" class="preview">
        <canvas ref="canvas" class="preview__image" role="img" :aria-label="T.photoPreview" width="256" height="256" />
        <figcaption>{{ T.photoPreviewNote }}</figcaption>
      </figure>
      <div :id="rulesId" class="muted">
        <p>{{ T.photoFormats }}</p>
        <p>{{ T.photoSize }}</p>
      </div>
      <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" :notice="notice">
        <div class="now">
          <UserAvatar :src="image.url" :size="48" :alt="image.url ? T.myPhoto : T.defaultPhoto" />
          <span>{{ T.photoCurrent }}</span>
        </div>
      </FormFeedback>
    </div>
    <template #footer>
      <BaseButton variant="secondary" :disabled="busy" @click="emit('close')">{{ T.cancel }}</BaseButton>
      <BaseButton :loading="busy" :disabled="!ready || blocked" @click="submit">{{ busy ? T.saving : registering ? T.register : T.change }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.body {
  display: grid;
  gap: 12px;
}

.picker {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 20px 18px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: var(--c-side);
}

.picker__name {
  min-width: 0;
  overflow-wrap: anywhere;
}

.picker__name--none {
  color: var(--c-muted);
}

.picker__input {
  display: none;
}

.error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
  word-break: keep-all;
}

.muted {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.preview {
  display: flex;
  align-items: center;
  gap: 16px;
  margin: 0;
  color: var(--c-body);
  font-size: var(--fs-sm);
  word-break: keep-all;
}

.preview__image {
  flex: none;
  width: 104px;
  height: 104px;
  border: 1px solid var(--c-line);
  border-radius: 50%;
}

.now {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 6px;
}
</style>
