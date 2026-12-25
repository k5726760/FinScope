<script setup lang="ts">
// 완료 안내 대화상자(2026-12-24 승인). 공통 대화상자에 체크 표시·본문·[확인]만 담는다. 서버 성공 응답을 받은 화면만 쓴다.
// 여는 순간의 화면은 이미 바뀌어 돌아갈 요소가 없으므로 닫으면 본문(#main)으로 포커스를 보낸다.
import { useId } from 'vue'
import BaseButton from './BaseButton.vue'
import BaseDialog from './BaseDialog.vue'

defineProps<{ title: string; detail: string }>()
const emit = defineEmits<{ close: [] }>()
const detailId = `completion-${useId()}`
const main = () => document.getElementById('main')
</script>

<template>
  <BaseDialog :title="title" :describedby="detailId" :return-focus="main" @close="emit('close')">
    <div class="completion">
      <span class="completion__icon" aria-hidden="true">
        <svg viewBox="0 0 24 24" focusable="false"><path d="M6 12.5l4 4 8-9" /></svg>
      </span>
      <p :id="detailId" class="completion__detail">{{ detail }}</p>
    </div>
    <template #footer>
      <BaseButton @click="emit('close')">확인</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.completion {
  display: flex;
  align-items: center;
  gap: 14px;
}

.completion__icon {
  display: inline-flex;
  flex: none;
  align-items: center;
  justify-content: center;
  width: 44px;
  height: 44px;
  border-radius: 50%;
  background: var(--c-avatar-bg);
  color: var(--c-mint);
}

.completion__icon svg {
  width: 26px;
  height: 26px;
  fill: none;
  stroke: currentColor;
  stroke-width: 2.2;
  stroke-linecap: round;
  stroke-linejoin: round;
}

.completion__detail {
  min-width: 0;
  margin: 0;
  /* 좁은 화면에서도 단어 중간에서 끊지 않는다. */
  word-break: keep-all;
  overflow-wrap: break-word;
}
</style>
