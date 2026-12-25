<script setup lang="ts">
// 토큰을 무효로 만드는 요청의 결과를 알 수 없을 때(명세 §11 #10, D5·D8). 성공·실패를 단정하지 않고 다시 보내지 않는다.
// [확인]·[닫기]·Escape 어느 쪽으로 닫아도 이 탭의 세션을 끝내고 로그인 화면으로 간다.
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import { MYPAGE_TEXT as T } from './texts'

defineProps<{ title: string; detail: string }>()
const emit = defineEmits<{ confirm: [] }>()
</script>

<template>
  <BaseDialog :title="title" describedby="unknown-detail" @close="emit('confirm')">
    <p id="unknown-detail" class="detail">{{ detail }}</p>
    <template #footer>
      <BaseButton @click="emit('confirm')">{{ T.confirm }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.detail {
  white-space: pre-line;
}
</style>
