<script setup lang="ts">
// 작성·수정 화면의 버튼 배치. status 자리는 게시·삭제·일정 취소처럼 상태를 바꾸는 버튼, 기본 자리는 [목록으로]·[저장].
// 넓은 화면은 왼쪽에 상태 버튼, 오른쪽에 [목록으로]·[저장]. 모바일은 [목록으로]·[저장]이 먼저 온다.
// 보이는 순서와 Tab 순서가 같아야 하므로 CSS로 뒤집지 않고 문서 순서를 바꾼다. 순서가 바뀌며 초점을 잃으면 되돌린다.
import { nextTick, onBeforeUnmount, ref } from 'vue'

const query = typeof window.matchMedia === 'function' ? window.matchMedia('(max-width: 760px)') : null
const narrow = ref(query?.matches ?? false)

async function onChange(): Promise<void> {
  const focused = document.activeElement
  narrow.value = query?.matches ?? false
  await nextTick()
  if (focused instanceof HTMLElement && focused.isConnected && document.activeElement !== focused) focused.focus({ preventScroll: true })
}
query?.addEventListener('change', onChange)
onBeforeUnmount(() => query?.removeEventListener('change', onChange))
</script>

<template>
  <div class="edit-actions">
    <template v-for="part in narrow ? ['main', 'status'] : ['status', 'main']" :key="part">
      <div v-if="part === 'main'" class="edit-actions__group edit-actions__group--main"><slot /></div>
      <div v-else-if="$slots.status" class="edit-actions__group"><slot name="status" /></div>
    </template>
  </div>
</template>

<style scoped>
.edit-actions,
.edit-actions__group {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.edit-actions__group--main {
  margin-left: auto;
}

@media (max-width: 760px) {
  .edit-actions {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
  }

  .edit-actions__group--main {
    margin-left: 0;
  }

  /* 한 줄을 같은 너비로 나눈다. 글자가 길면 줄어들지 않고 다음 줄로 내려간다. */
  .edit-actions__group > :slotted(*) {
    flex: 1 1 auto;
    min-width: calc(50% - 5px);
  }
}
</style>
