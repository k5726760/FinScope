<script setup lang="ts">
// 프로필 사진 삭제 확인(DELETE /me/profile-image). 처음 포커스는 제목이다(위험 버튼에 두지 않음).
import { useId, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import UserAvatar from '@/components/base/UserAvatar.vue'
import { deleteProfileImage } from '@/api/endpoints/account'
import { useProfileImageStore } from '@/stores/profileImage'
import FormFeedback from './FormFeedback.vue'
import { MYPAGE_TEXT as T } from './texts'
import { useProfileSave } from './useProfileSave'

const emit = defineEmits<{ close: []; saved: [message: string]; busy: [value: boolean] }>()
const image = useProfileImageStore()
const detailId = `photo-delete-${useId()}`
const { formError, maintenance, wait, limit, notice, busy, blocked, save } = useProfileSave([])

watch(busy, (v) => emit('busy', v))

async function submit(): Promise<void> {
  if (await save(deleteProfileImage, image.markChanged)) emit('saved', T.photoDeleted)
}
</script>

<template>
  <BaseDialog :title="T.photoDeleteTitle" :busy="busy" :describedby="detailId" @close="emit('close')">
    <div class="body">
      <p :id="detailId">{{ T.photoDeleteDetail }}</p>
      <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" :notice="notice">
        <div class="now">
          <UserAvatar :src="image.url" :size="48" :alt="image.url ? T.myPhoto : T.defaultPhoto" />
          <span>{{ T.photoCurrent }}</span>
        </div>
      </FormFeedback>
    </div>
    <template #footer>
      <BaseButton variant="secondary" :disabled="busy" @click="emit('close')">{{ T.cancel }}</BaseButton>
      <BaseButton variant="danger" :loading="busy" :disabled="blocked" @click="submit">{{ busy ? T.withdrawing : T.delete }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.body {
  display: grid;
  gap: 12px;
}

.now {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 6px;
}
</style>
