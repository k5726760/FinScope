<script setup lang="ts">
// 기본 프로필 이미지(최종 확정 default-avatar.svg 복사본). 사용자 사진 표시는 P7-9에서 이 컴포넌트에 src를 넘겨 쓴다.
import defaultAvatarUrl from '@/assets/brand/default-avatar.svg'

withDefaults(defineProps<{ src?: string | null; size?: number; alt?: string }>(), {
  src: null,
  size: 40,
  alt: '',
})
</script>

<template>
  <img
    class="user-avatar"
    :src="src ?? defaultAvatarUrl"
    :alt="alt"
    :width="size"
    :height="size"
  />
</template>

<style scoped>
.user-avatar {
  display: block;
  border-radius: 50%;
  object-fit: cover;
  background: var(--c-avatar-bg);
}
</style>
