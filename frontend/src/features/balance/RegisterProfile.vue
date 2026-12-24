<script setup lang="ts">
// 재무정보 미등록 안내(P7_FINAL_UI_SPEC §11 #1). 홈과 같은 문구와 모양이다.
import { RouterLink } from 'vue-router'
import { HOME_TEXT as H } from '@/features/home/texts'
</script>

<template>
  <div class="register">
    <p class="register__text">{{ H.profileRequired }}</p>
    <RouterLink to="/finance" class="register__link">{{ H.registerProfile }}</RouterLink>
  </div>
</template>

<style scoped>
.register {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 14px 24px;
  padding: 22px 24px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  background: #fff;
  word-break: keep-all;
}

.register__text {
  flex: 1 1 260px;
  color: var(--c-ink);
  font-size: 17px;
  font-weight: var(--fw-semibold);
  text-wrap: balance;
}

.register__link {
  scroll-margin: 84px 0 100px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: var(--touch-min);
  padding: 12px 19px;
  border-radius: var(--radius-control);
  background: var(--c-brand);
  color: #fff;
  font-weight: var(--fw-semibold);
  text-decoration: none;
  white-space: nowrap;
}

@media (max-width: 760px) {
  .register {
    padding: 18px 16px;
  }

  .register__text {
    font-size: 16px;
  }

  .register__link {
    flex: 1 1 auto;
  }
}
</style>
