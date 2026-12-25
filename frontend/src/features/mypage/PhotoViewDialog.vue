<script setup lang="ts">
// 등록한 사진 확대 보기(서버가 저장한 256×256).
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import { MYPAGE_TEXT as T } from './texts'

defineProps<{ src: string }>()
const emit = defineEmits<{ close: [] }>()
</script>

<template>
  <BaseDialog :title="T.photo" @close="emit('close')">
    <img class="photo" :src="src" :alt="T.myPhoto" width="256" height="256" />
    <template #footer>
      <BaseButton variant="secondary" @click="emit('close')">{{ T.close }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.photo {
  display: block;
  width: min(256px, 100%);
  height: auto;
  margin: 0 auto;
  border-radius: 50%;
}
</style>
