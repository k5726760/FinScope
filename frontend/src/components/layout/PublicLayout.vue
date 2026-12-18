<script setup lang="ts">
// 공개 화면 셸. 실제 내용이 없는 이용약관·개인정보처리방침·고객센터 링크는 두지 않는다(D9).
import { RouterLink } from 'vue-router'
import AppLogo from '@/components/base/AppLogo.vue'

const year = new Date().getFullYear()
</script>

<template>
  <div class="public">
    <a class="skip-link" href="#main">본문으로 건너뛰기</a>
    <header class="public__header">
      <RouterLink to="/" aria-label="FinScope 처음 화면"><AppLogo :width="150" /></RouterLink>
      <nav class="public__nav" aria-label="공개 메뉴">
        <RouterLink to="/notices">공지사항</RouterLink>
        <RouterLink to="/login">로그인</RouterLink>
        <RouterLink to="/signup" class="public__signup">회원가입</RouterLink>
      </nav>
    </header>
    <main id="main" class="public__main" tabindex="-1">
      <slot />
    </main>
    <footer class="public__footer">
      <p>© {{ year }} FinScope</p>
    </footer>
  </div>
</template>

<style scoped>
.public {
  display: flex;
  flex-direction: column;
  min-height: 100vh;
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
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 18px clamp(16px, 4vw, 48px);
  border-bottom: 1px solid var(--c-line);
}

.public__nav {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 16px;
}

.public__nav a {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  color: var(--c-body);
  text-decoration: none;
}

.public__nav .public__signup {
  padding: 0 16px;
  border-radius: var(--radius-control);
  background: var(--c-brand);
  color: #fff;
  font-weight: var(--fw-semibold);
}

.public__main {
  flex: 1;
  width: 100%;
  max-width: 1200px;
  margin: 0 auto;
  padding: 32px clamp(16px, 4vw, 48px);
}

.public__main:focus {
  outline: none;
}

.public__footer {
  padding: 24px clamp(16px, 4vw, 48px);
  border-top: 1px solid var(--c-line);
  color: var(--c-muted);
  font-size: var(--fs-sm);
}
</style>
