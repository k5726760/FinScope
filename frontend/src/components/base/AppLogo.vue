<script setup lang="ts">
// 최종 확정 로고 SVG(원본 복사본, src/assets/brand/SOURCE.md). 색·모양을 바꾸지 않는다.
import logoUrl from '@/assets/brand/logo-primary.svg'

withDefaults(defineProps<{ width?: number }>(), { width: 182 })
</script>

<template>
  <img class="app-logo" :src="logoUrl" alt="FinScope" :width="width" :style="{ width: width + 'px' }" />
</template>

<style scoped>
.app-logo {
  display: block;
  height: auto;
}
</style>
