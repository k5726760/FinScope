<script setup lang="ts">
// [이메일 인증하기]. 누르면 부모가 서버에서 인증 상태를 다시 확인한 뒤 이동 여부를 정한다.
// 새 탭으로 열기(Ctrl·Shift·휠 클릭)는 브라우저에 맡긴다. 새 탭은 열릴 때 내 정보를 새로 읽는다.
import { RouterLink, type RouteLocationRaw } from 'vue-router'
import { AUTH_TEXT } from './texts'

defineProps<{ to: RouteLocationRaw; label: string; checking: boolean }>()
const emit = defineEmits<{ open: [] }>()

function onClick(e: MouseEvent): void {
  if (e.button !== 0 || e.ctrlKey || e.metaKey || e.shiftKey || e.altKey) return
  e.preventDefault()
  emit('open')
}
</script>

<template>
  <RouterLink v-slot="{ href }" :to="to" custom>
    <a :href="href" :aria-disabled="checking ? 'true' : undefined" @click="onClick">{{ checking ? AUTH_TEXT.verifyRechecking : label }}</a>
  </RouterLink>
</template>
