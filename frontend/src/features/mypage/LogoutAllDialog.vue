<script setup lang="ts">
// 모든 기기에서 로그아웃(POST /me/logout-all). 204면 지금 토큰도 무효라 세션을 끝내고 로그인 화면으로 간다.
// 다른 기기의 화면은 바로 닫히지 않고, 그 기기가 다음 요청을 보낼 때 서버가 거부하면서 끝난다.
import { useId, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import { logoutAll } from '@/api/endpoints/account'
import FormFeedback from './FormFeedback.vue'
import UnknownResult from './UnknownResult.vue'
import { MYPAGE_TEXT as T } from './texts'
import { useTokenEnding } from './useTokenEnding'

const emit = defineEmits<{ close: []; busy: [value: boolean] }>()
const detailId = `logout-all-${useId()}`
const { submitting, formError, maintenance, wait, limit, unknown, send, leaveUnknown } = useTokenEnding([], { path: '/login', notice: { kind: 'logged-out-all' } })
watch(submitting, (v) => emit('busy', v))
</script>

<template>
  <UnknownResult v-if="unknown" :title="T.unknownTitle" :detail="T.unknownLoginDetail" @confirm="leaveUnknown" />
  <BaseDialog v-else :title="T.logoutAll" :busy="submitting" :describedby="detailId" @close="emit('close')">
    <div class="body">
      <p :id="detailId">{{ T.logoutAllDetail }}</p>
      <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" />
    </div>
    <template #footer>
      <BaseButton variant="secondary" :disabled="submitting" @click="emit('close')">{{ T.cancel }}</BaseButton>
      <BaseButton :loading="submitting" :disabled="limit.active.value" @click="send(logoutAll, () => {})">{{ submitting ? T.withdrawing : T.logoutAllAction }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.body {
  display: grid;
  gap: 12px;
}
</style>
