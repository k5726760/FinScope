<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterView, useRoute, useRouter } from 'vue-router'
import AppShell from '@/components/layout/AppShell.vue'
import PublicLayout from '@/components/layout/PublicLayout.vue'
import MeCheckFailed from '@/features/auth/MeCheckFailed.vue'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const auth = useAuthStore()
/** 첫 이동이 오류로 끝났다(화면 파일을 불러오지 못함 등). 갈 화면이 정해지지 않으므로 메뉴라도 보여 준다. */
const firstMoveFailed = ref(false)
useRouter().isReady().catch(() => {
  firstMoveFailed.value = true
})
/**
 * 첫 이동은 점검 상태·내 정보 응답을 기다리므로 마운트보다 늦게 끝난다. 그동안은 갈 화면이 정해지지 않아(일치한 라우트 없음)
 * 어떤 틀도 그리지 않는다. 기다림은 각 요청의 제한 시간으로 끝난다.
 */
const layout = computed(() => {
  if (route.matched.length === 0 && !firstMoveFailed.value) return null
  const kind = route.matched.length === 0 ? 'auto' : (route.meta.layout ?? 'app')
  return kind === 'auto' ? (auth.isAuthenticated ? 'app' : 'public') : kind
})
/**
 * 금융 화면(access: verified)은 서버의 내 정보로 이메일 인증을 확인한 뒤에만 만든다. 화면을 만들지 않으므로 금융 API 요청도 없다.
 * 세션이 끝난 뒤에는 이동이 끝날 때까지 기존 화면을 둔다(화면은 세션 종료 때 스스로 비운다).
 */
const emailUnconfirmed = computed(() => route.meta.access === 'verified' && auth.isAuthenticated && auth.emailVerified !== true)
</script>

<template>
  <AppShell v-if="layout === 'app'">
    <!-- 미인증(false)은 인증 안내로 이동하는 중이라 아무것도 보여 주지 않는다. -->
    <template v-if="emailUnconfirmed"><MeCheckFailed v-if="auth.emailVerified === null" /></template>
    <RouterView v-else />
  </AppShell>
  <PublicLayout v-else-if="layout === 'public'"><RouterView /></PublicLayout>
  <main v-else-if="layout" id="main" class="bare"><RouterView /></main>
</template>

<style scoped>
.bare {
  max-width: 720px;
  margin: 0 auto;
  padding: 48px 16px;
}
</style>
