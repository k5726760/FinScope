<script setup lang="ts">
// 최종 디자인 원본(FinScope_반응형웹_분석대기_보완시안.html)의 선 아이콘 경로를 그대로 옮긴 것이다. 장식용이라 항상 aria-hidden.
import { computed } from 'vue'
import { ICON_PATHS, type IconName } from './icons'

const props = defineProps<{ name: IconName }>()
const d = computed(() => ICON_PATHS[props.name])
</script>

<template>
  <svg class="app-icon" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
    <path :d="d" />
  </svg>
</template>

<style scoped>
.app-icon {
  width: 22px;
  height: 22px;
  flex: none;
  stroke: currentColor;
  fill: none;
  stroke-width: 1.65;
  stroke-linecap: round;
  stroke-linejoin: round;
}
</style>
