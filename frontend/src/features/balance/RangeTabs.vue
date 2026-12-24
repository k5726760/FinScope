<script setup lang="ts">
// 12개월·전체 5년 전환. 소비 분석의 기간 버튼과 같은 모양이다. 이미 받은 60개월 안에서 고르므로 다시 조회하지 않는다.
import { BALANCE_TEXT as T } from './texts'

defineProps<{ all: boolean }>()
defineEmits<{ change: [all: boolean] }>()
</script>

<template>
  <div class="range" role="group" :aria-label="T.rangeGroup">
    <button type="button" class="range__button" :class="{ 'range__button--on': !all }" :aria-pressed="!all" @click="$emit('change', false)">{{ T.range12 }}</button>
    <button type="button" class="range__button" :class="{ 'range__button--on': all }" :aria-pressed="all" @click="$emit('change', true)">{{ T.range60 }}</button>
  </div>
</template>

<style scoped>
.range {
  display: flex;
  gap: 6px;
}

.range__button {
  min-height: var(--touch-min);
  padding: 7px 15px;
  border: 1px solid var(--c-line);
  border-radius: 7px;
  background: #fff;
  color: var(--c-body);
  white-space: nowrap;
  cursor: pointer;
  scroll-margin: 84px 0 100px;
}

.range__button--on {
  border-color: #d5e4f2;
  background: var(--c-select-bg);
  color: var(--c-select);
  font-weight: var(--fw-semibold);
}
</style>
