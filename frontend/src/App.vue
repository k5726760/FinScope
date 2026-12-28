<script setup lang="ts">
import { computed, onScopeDispose, ref } from 'vue'
import { RouterView, useRoute, useRouter } from 'vue-router'
import AppShell from '@/components/layout/AppShell.vue'
import PublicLayout from '@/components/layout/PublicLayout.vue'
import ScreenLoadFailed from '@/components/layout/ScreenLoadFailed.vue'
import MeCheckFailed from '@/features/auth/MeCheckFailed.vue'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const auth = useAuthStore()
/** 첫 이동이 오류로 끝났다(화면 파일을 불러오지 못함 등). 갈 화면이 정해지지 않으므로 메뉴라도 보여 준다. */
const firstMoveFailed = ref(false)
useRouter().isReady().catch(() => {
  firstMoveFailed.value = true
})
/** 첫 화면을 기다리는 시간 안내(P7-11C2). 1초 안에 열리면 아무것도 보여 주지 않는다. 안내만 하고 다시 요청하거나 새로고침하지 않는다. */
const waiting = ref<'none' | 'loading' | 'slow'>('none')
const timers = [setTimeout(() => (waiting.value = 'loading'), 1_000), setTimeout(() => (waiting.value = 'slow'), 10_000)]
onScopeDispose(() => timers.forEach(clearTimeout))
/**
 * 첫 이동은 점검 상태·내 정보 응답을 기다리므로 마운트보다 늦게 끝난다. 그동안은 갈 화면이 정해지지 않아(일치한 라우트 없음)
 * 어떤 틀도 그리지 않고, 오래 걸리면 위 안내만 보여 준다. 기다림은 각 요청의 제한 시간으로 끝난다.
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
    <ScreenLoadFailed />
    <!-- 미인증(false)은 인증 안내로 이동하는 중이라 아무것도 보여 주지 않는다. -->
    <template v-if="emailUnconfirmed"><MeCheckFailed v-if="auth.emailVerified === null" /></template>
    <RouterView v-else />
  </AppShell>
  <PublicLayout v-else-if="layout === 'public'"><ScreenLoadFailed class="public-failed" :class="{ 'public-failed--landing': route.path === '/' }" /><RouterView /></PublicLayout>
  <main v-else-if="layout" id="main" class="bare"><RouterView /></main>
  <div v-else class="first-wait" role="status">
    <template v-if="waiting !== 'none'">
      <span class="first-wait__spinner" aria-hidden="true" />
      <p class="first-wait__title">{{ waiting === 'loading' ? '화면을 불러오고 있습니다.' : '화면을 불러오는 데 시간이 걸리고 있습니다.' }}</p>
      <p v-if="waiting === 'slow'">잠시만 더 기다려 주세요.</p>
    </template>
  </div>
</template>

<style scoped>
/* 공개 화면은 본문이 좌우 여백을 갖고 있어 안내도 같은 여백을 둔다. */
.public-failed {
  width: min(100% - 32px, 1098px);
  margin-top: 20px;
}

/* 메인 홈페이지는 본문이 더 넓다. 바로 아래 공지 줄과 양쪽 끝을 맞춘다. */
.public-failed--landing {
  width: min(94%, 1504px);
  max-width: none;
}

@media (max-width: 760px) {
  .public-failed--landing {
    width: calc(100% - 32px);
  }
}

.first-wait {
  display: grid;
  justify-items: center;
  align-content: center;
  gap: 8px;
  min-height: 60vh;
  padding: 24px 16px;
  color: var(--c-muted);
  text-align: center;
  word-break: keep-all;
}

.first-wait__spinner {
  width: 24px;
  height: 24px;
  margin-bottom: 8px;
  border: 3px solid var(--c-line);
  border-top-color: var(--c-brand);
  border-radius: 50%;
  animation: first-wait 0.9s linear infinite;
}

.first-wait__title {
  color: var(--c-ink);
  font-size: var(--fs-md);
  font-weight: var(--fw-semibold);
}

@keyframes first-wait {
  to {
    transform: rotate(360deg);
  }
}

.bare {
  max-width: 720px;
  margin: 0 auto;
  padding: 48px 16px;
}
</style>
