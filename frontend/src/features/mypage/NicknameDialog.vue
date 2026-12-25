<script setup lang="ts">
// 닉네임 등록·변경·비우기(PATCH /me). 세부 규칙은 서버 오류를 입력란에 보여 준다. 취소하면 입력을 버린다.
import { computed, nextTick, onMounted, ref, useId, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import TextField from '@/components/base/TextField.vue'
import { updateNickname } from '@/api/endpoints/account'
import { useAuthStore } from '@/stores/auth'
import FormFeedback from './FormFeedback.vue'
import { MYPAGE_TEXT as T } from './texts'
import { useProfileSave } from './useProfileSave'

const emit = defineEmits<{ close: []; saved: [message: string]; busy: [value: boolean] }>()

const auth = useAuthStore()
const formId = `nickname-${useId()}`
const field = ref<InstanceType<typeof TextField> | null>(null)
const value = ref(auth.me?.nickname ?? '')
const current = computed(() => auth.me?.nickname ?? null)
/** 처음 연 때의 제목을 유지한다(저장 직후나 다시 읽은 뒤 제목이 바뀌지 않게). */
const registering = current.value === null
const { fields, formError, maintenance, wait, limit, notice, busy, blocked, save } = useProfileSave(['nickname'])

const normalized = computed(() => value.value.normalize('NFC').trim())
/** 닉네임이 없는데 비어 있으면 저장할 것이 없다. */
const nothing = computed(() => normalized.value === '' && current.value === null)

watch(busy, (v) => emit('busy', v))
onMounted(async () => {
  await nextTick()
  field.value?.focus()
})

async function submit(): Promise<void> {
  if (blocked.value || nothing.value) return
  if (normalized.value === (current.value ?? '') && !notice.value) {
    emit('close') // 바뀐 것이 없다.
    return
  }
  const next = normalized.value === '' ? null : value.value
  const ok = await save((etag) => updateNickname(next, etag))
  if (ok) {
    emit('saved', next === null ? T.nicknameDeleted : T.nicknameSaved)
    return
  }
  await nextTick()
  if (fields.value.nickname) field.value?.focus()
}
</script>

<template>
  <BaseDialog :title="registering ? T.nicknameRegisterTitle : T.nicknameChangeTitle" :busy="busy" @close="emit('close')">
    <form :id="formId" class="body" novalidate @submit.prevent="submit">
      <TextField ref="field" v-model="value" :label="T.nickname" name="nickname" autocomplete="nickname" :help="T.nicknameRule" :error="fields.nickname ?? null" :disabled="busy" />
      <p v-if="current !== null" class="hint">{{ T.nicknameClear }}</p>
      <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" :notice="notice">
        <p class="now">{{ T.nicknameCurrent }}: <strong>{{ current ?? T.nicknameEmpty }}</strong></p>
      </FormFeedback>
    </form>
    <template #footer>
      <BaseButton variant="secondary" :disabled="busy" @click="emit('close')">{{ T.cancel }}</BaseButton>
      <BaseButton type="submit" :form="formId" :loading="busy" :disabled="blocked || nothing">{{ busy ? T.saving : registering ? T.register : T.change }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.body {
  display: grid;
  gap: 12px;
}

.hint {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.now {
  overflow-wrap: anywhere;
}
</style>
