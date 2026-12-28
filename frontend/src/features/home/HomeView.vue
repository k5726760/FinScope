<script setup lang="ts">
// H01 홈(P7_FINAL_UI_SPEC §8.1.0). 서버의 내 정보로 이메일 인증을 확인한 뒤에만 금융 화면을 만든다.
// 미인증이거나 확인하지 못한 상태에서는 금융 화면 컴포넌트를 만들지 않으므로 금융 API 요청이 없다.
import { computed } from 'vue'
import { focusMainIfLost } from '@/app/logout'
import { useAuthStore } from '@/stores/auth'
import MeCheckFailed from '@/features/auth/MeCheckFailed.vue'
import { useVerificationRefresh } from '@/features/auth/useVerificationRefresh'
import HomeDashboard from './HomeDashboard.vue'
import HomeUnverified from './HomeUnverified.vue'

const auth = useAuthStore()
/** 세션이 끝난 뒤 로그인 화면으로 바뀌기 전까지는 아무것도 보여 주지 않는다. */
const state = computed(() => {
  if (!auth.isAuthenticated) return 'none'
  if (auth.emailVerified === null) return 'unknown'
  return auth.emailVerified ? 'verified' : 'unverified'
})

// 다른 탭·창에서 인증을 마치고 돌아오거나 [이메일 인증하기]를 누르면 내 정보를 다시 읽는다. 조회에 실패하면 지금 화면(인증 안내)을 그대로 둔다.
const { guide, openGuide } = useVerificationRefresh({
  paused: () => state.value !== 'unverified',
  onVerified: async (hadFocus) => {
    if (hadFocus) await focusMainIfLost()
  },
})
</script>

<template>
  <HomeDashboard v-if="state === 'verified'" />
  <HomeUnverified v-else-if="state === 'unverified'" :guide="guide" @open-guide="openGuide" />
  <MeCheckFailed v-else-if="state === 'unknown'" />
</template>
