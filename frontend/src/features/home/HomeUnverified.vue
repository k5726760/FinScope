<script setup lang="ts">
// 미인증 홈: 인증 안내와 이동 버튼만 보여 준다. 메일 재발송은 기존 이메일 인증 안내 화면이 맡는다.
import { RouterLink } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import { HOME_TEXT } from './texts'
import '@/features/auth/auth.css'
</script>

<template>
  <section class="auth auth--app" aria-labelledby="home-unverified">
    <div class="auth__state">
      <span class="auth__mail" aria-hidden="true"><AppIcon name="mail" /></span>
      <h2 id="home-unverified" class="auth__headline">{{ HOME_TEXT.unverifiedTitle }}</h2>
      <p class="home-notice">{{ HOME_TEXT.unverifiedDetail }}</p>
      <div class="auth__actions">
        <RouterLink to="/verify-required" class="auth__primary-link">{{ HOME_TEXT.unverifiedAction }}</RouterLink>
      </div>
    </div>
  </section>
</template>

<style scoped>
.home-notice {
  text-wrap: balance;
}

/* 키보드로 옮겨 올 때 상단 막대와 하단 메뉴에 가리지 않게 한다(다른 홈 버튼과 같은 값). */
.auth__primary-link {
  scroll-margin: 84px 0 100px;
}
</style>
