<script setup lang="ts">
// 메인 홈페이지(확정 시안 00-landing, FinScope_PC_최종확정_자동전환.html, 반응형 시안의 공개 홈).
import { RouterLink } from 'vue-router'
import { onMounted, ref } from 'vue'
import CompletionDialog from '@/components/base/CompletionDialog.vue'
import { takeFlowNotice } from '@/features/auth/flowNotice'
import { AUTH_TEXT } from '@/features/auth/texts'
import LandingScenes from './LandingScenes.vue'
import LatestNotice from './LatestNotice.vue'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
/** 회원가입·회원 탈퇴를 마치고 온 경우 한 번만 보여 준다. 그 사이 다른 계정으로 로그인했으면 꺼내서 버린다. */
const done = ref<{ title: string; detail: string } | null>(null)
onMounted(() => {
  const withdrawn = takeFlowNotice('withdrawn')
  const signedUp = takeFlowNotice('signed-up')
  if (auth.isAuthenticated) return
  if (withdrawn) done.value = { title: AUTH_TEXT.withdrawn, detail: AUTH_TEXT.withdrawnDetail }
  else if (signedUp) done.value = { title: AUTH_TEXT.signedUp, detail: AUTH_TEXT.signedUpDetail }
})
</script>

<template>
  <div class="landing">
    <section id="service" class="hero" aria-labelledby="hero-title" tabindex="-1">
      <div class="hero__copy">
        <h1 id="hero-title" class="hero__title">나의 소비, 나의 미래</h1>
        <p class="hero__lead">거래 내역을 바탕으로 소비 패턴을 분석하고<br />미래의 재정 상태를 예측합니다.</p>
        <RouterLink v-if="auth.isAuthenticated" to="/home" class="hero__cta">홈으로 가기</RouterLink>
        <RouterLink v-else to="/signup" class="hero__cta">시작하기</RouterLink>
      </div>
      <LandingScenes class="hero__scenes" />
    </section>
    <LatestNotice class="landing__notice" />
    <CompletionDialog v-if="done" :title="done.title" :detail="done.detail" @close="done = null" />
  </div>
</template>

<style scoped>
.hero {
  display: grid;
  grid-template-columns: minmax(0, 0.75fr) minmax(0, 1.25fr);
  align-items: center;
  gap: 28px;
  padding: 48px 3% 24px;
  background: linear-gradient(180deg, #fff 62%, #eef7f9);
  scroll-margin-top: 0;
}

.hero:focus {
  outline: none;
}

.hero__title {
  margin: 0;
  font-size: clamp(28px, 3.3vw, 52px);
  line-height: 1.28;
  letter-spacing: -0.035em;
  word-break: keep-all;
}

.hero__lead {
  margin: 24px 0 30px;
  color: var(--c-body);
  font-size: clamp(16px, 1.6vw, 24px);
  line-height: 1.7;
  letter-spacing: -0.035em;
  word-break: keep-all;
}

.hero__cta {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: var(--touch-min);
  padding: 17px 44px;
  border-radius: 8px;
  background: var(--c-brand);
  color: #fff;
  font-size: 22px;
  font-weight: var(--fw-semibold);
  text-decoration: none;
}

.hero__cta:hover {
  background: #1d5aa1;
}

.landing__notice {
  margin: 24px 3%;
}

@media (max-width: 900px) {
  .hero {
    grid-template-columns: 1fr;
    padding: 32px 4% 24px;
  }
}

@media (max-width: 760px) {
  .hero {
    gap: 26px;
    padding: 20px 16px 8px;
    background: linear-gradient(180deg, #fff 55%, #eef7f9);
  }

  .hero__title {
    font-size: 32px;
  }

  .hero__lead {
    margin: 14px 0 18px;
    font-size: 16px;
  }

  .hero__cta {
    padding: 12px 25px;
    font-size: 16px;
  }

  .landing__notice {
    margin: 16px;
  }
}
</style>
