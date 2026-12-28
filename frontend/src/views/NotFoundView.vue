<script setup lang="ts">
// 잘못된 프론트엔드 주소(라우트 없음). 없는 공지·통신 실패·점검은 각 화면이 따로 구분해 보여 준다.
// 로그인한 화면은 상단 막대가 이미 제목(페이지 없음)을 보여 주므로 본문 제목을 되풀이하지 않는다.
import { RouterLink } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
</script>

<template>
  <section class="not-found" aria-label="페이지 없음">
    <h1 v-if="!auth.isAuthenticated" class="not-found__title">페이지를 찾을 수 없습니다.</h1>
    <p class="not-found__text">주소가 바뀌었거나 없는 페이지입니다. 입력한 주소를 확인해 주세요.</p>
    <div class="not-found__actions">
      <RouterLink to="/" class="not-found__primary">처음 화면으로</RouterLink>
      <RouterLink to="/notices" class="not-found__link">공지사항 보기</RouterLink>
    </div>
  </section>
</template>

<style scoped>
.not-found {
  width: 100%;
  max-width: 760px;
  margin: 0 auto;
  padding: 72px 24px 80px;
}

.not-found__title {
  margin: 0 0 14px;
  font-size: 30px;
  letter-spacing: -0.03em;
}

.not-found__text {
  margin: 0;
  color: var(--c-muted);
  word-break: keep-all;
}

.not-found__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 16px;
  margin-top: 28px;
}

.not-found__primary {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  padding: 0 22px;
  border-radius: var(--radius-control);
  background: var(--c-brand);
  color: #fff;
  font-weight: var(--fw-semibold);
  text-decoration: none;
}

.not-found__link {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  color: var(--c-link);
}

@media (max-width: 760px) {
  .not-found {
    padding: 32px 16px 48px;
  }

  .not-found__title {
    font-size: 23px;
  }
}
</style>
