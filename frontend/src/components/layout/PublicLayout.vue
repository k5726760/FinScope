<script setup lang="ts">
// 공개 화면 셸(확정 시안 00-landing·11-notices, 반응형 시안의 public-header).
// 푸터는 로고·저작권만 둔다. 실제 내용이 없는 이용약관·개인정보처리방침·고객센터 링크는 두지 않는다(명세 §4.3).
import { RouterLink, useRoute } from 'vue-router'
import { computed } from 'vue'
import logoUrl from '@/assets/brand/logo-primary.svg'
import { useAuthStore } from '@/stores/auth'
import AccountMenu from './AccountMenu.vue'

const route = useRoute()
// 로그인 여부는 저장된 토큰으로 바로 알 수 있어 헤더를 위해 따로 요청하지 않는다. 만료된 토큰은 라우터가 화면을 그리기 전에 정리한다.
const auth = useAuthStore()
const year = new Date().getFullYear()
const onNotices = computed(() => route.path === '/notices' || route.path.startsWith('/notices/'))
// 로그인·회원가입 화면에서는 로그인 처리 중 토큰이 먼저 생겨도 이동이 끝날 때까지 헤더를 바꾸지 않는다(깜빡임 방지).
const signedIn = computed(() => auth.isAuthenticated && route.meta.access !== 'guest')
const onLogin = computed(() => route.path === '/login')
const onSignup = computed(() => route.path === '/signup')
</script>

<template>
  <div class="public">
    <a class="skip-link" href="#main">본문으로 건너뛰기</a>
    <header class="public__header">
      <RouterLink to="/" class="public__brand" aria-label="FinScope 처음 화면"><img :src="logoUrl" alt="FinScope" width="220" height="44" /></RouterLink>
      <nav class="public__nav" aria-label="공개 메뉴">
        <RouterLink to="/#service" class="public__link public__link--wide">서비스 소개</RouterLink>
        <RouterLink to="/notices" class="public__link public__link--wide" :class="{ 'is-current': onNotices }" :aria-current="onNotices ? 'page' : undefined">공지사항</RouterLink>
        <template v-if="signedIn">
          <RouterLink to="/home" class="public__signup public__home">홈으로 가기</RouterLink>
          <AccountMenu />
        </template>
        <template v-else>
          <RouterLink to="/login" class="public__link public__link--login" :class="{ 'is-current': onLogin }" :aria-current="onLogin ? 'page' : undefined">로그인</RouterLink>
          <RouterLink to="/signup" class="public__signup" :aria-current="onSignup ? 'page' : undefined">회원가입</RouterLink>
        </template>
      </nav>
    </header>
    <main id="main" class="public__main" tabindex="-1">
      <slot />
    </main>
    <footer class="public__footer">
      <img :src="logoUrl" alt="FinScope" width="148" height="29" class="public__footer-logo" />
      <p class="public__copy">© {{ year }} FinScope. All rights reserved.</p>
    </footer>
  </div>
</template>

<style scoped>
.public {
  display: flex;
  flex-direction: column;
  max-width: 1600px;
  min-height: 100vh;
  margin: 0 auto;
}

.skip-link {
  position: fixed;
  top: 8px;
  left: 8px;
  z-index: 100;
  padding: 10px 14px;
  border-radius: var(--radius-control);
  background: var(--c-ink);
  color: #fff;
  transform: translateY(-200%);
}

.skip-link:focus {
  transform: none;
}

.public__header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  padding: 23px 3%;
  border-bottom: 1px solid var(--c-line);
}

.public__brand {
  display: flex;
  flex-shrink: 0;
  align-items: center;
  min-height: var(--touch-min);
}

.public__brand img {
  display: block;
  width: clamp(140px, 15vw, 220px);
  height: auto;
}

.public__nav {
  display: flex;
  align-items: center;
  gap: clamp(10px, 2.2vw, 36px);
  font-size: 18px;
}

.public__link {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  border-bottom: 2px solid transparent;
  color: var(--c-body);
  text-decoration: none;
}

.public__link:hover {
  color: var(--c-ink);
}

.public__link.is-current {
  border-bottom-color: var(--c-brand);
  color: var(--c-brand);
  font-weight: var(--fw-semibold);
}

.public__link--login {
  justify-content: center;
  min-width: var(--touch-min);
  margin-left: clamp(0px, 1.5vw, 24px);
}

.public__signup {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  padding: 0 22px;
  border-radius: 8px;
  background: var(--c-brand);
  color: #fff;
  font-weight: var(--fw-semibold);
  text-decoration: none;
}

.public__signup:hover {
  background: #1d5aa1;
}

.public__main {
  flex: 1;
  width: 100%;
}

.public__main:focus {
  outline: none;
}

.public__home {
  margin-left: clamp(0px, 1.5vw, 24px);
  white-space: nowrap;
}

/* 다음 단계 자리 화면(로그인·회원가입 등, P7-3)에 공개 레이아웃 여백을 준다. */
.public__main :slotted(.pending) {
  max-width: 760px;
  margin: 48px auto;
}

.public__footer {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 24px;
  padding: 20px 3%;
  border-top: 1px solid var(--c-line);
  color: var(--c-muted);
  font-size: 14px;
}

.public__footer-logo {
  display: block;
  width: 148px;
  height: auto;
}

.public__copy {
  margin: 0 0 0 auto;
}

@media (max-width: 900px) {
  .public__nav {
    gap: 12px;
    font-size: 16px;
  }
}

@media (max-width: 760px) {
  /* 반응형 시안: 서비스 소개·공지사항은 감추고 로그인·회원가입만(공지는 본문의 "전체 보기"로 이동) */
  .public__header {
    height: 68px;
    gap: 8px;
    padding: 0 16px;
  }

  .public__brand img {
    width: 128px;
  }

  .public__link--wide {
    display: none;
  }

  .public__nav {
    gap: 4px;
    font-size: 14px;
  }

  .public__link--login {
    margin-left: 0;
    padding: 0 8px;
  }

  .public__signup {
    padding: 0 14px;
    font-size: 14px;
  }

  .public__footer {
    flex-direction: column;
    gap: 8px;
    padding: 20px 16px;
    text-align: center;
  }

  .public__copy {
    margin: 0;
  }
}
</style>
