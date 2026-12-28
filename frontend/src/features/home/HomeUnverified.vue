<script setup lang="ts">
// 미인증 홈: 인증 안내, 가입한 이메일, 이동 버튼만 보여 준다. 메일 재발송은 기존 이메일 인증 안내 화면이 맡는다.
import { RouterLink, type RouteLocationRaw } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import VerifyCheckFailed from '@/features/auth/VerifyCheckFailed.vue'
import VerifyLink from '@/features/auth/VerifyLink.vue'
import type { useAuthSubmit } from '@/features/auth/useAuthSubmit'
import { useAuthStore } from '@/stores/auth'
import { HOME_TEXT } from './texts'
import '@/features/auth/auth.css'

defineProps<{ guide: ReturnType<typeof useAuthSubmit> }>()
defineEmits<{ openGuide: [to: RouteLocationRaw] }>()

const auth = useAuthStore()
const GUIDE = '/verify-required'
</script>

<template>
  <section class="auth auth--app" aria-labelledby="home-unverified">
    <div class="auth__state">
      <span class="auth__mail" aria-hidden="true"><AppIcon name="mail" /></span>
      <h2 id="home-unverified" class="auth__headline">{{ HOME_TEXT.unverifiedTitle }}</h2>
      <p class="home-notice">{{ HOME_TEXT.unverifiedDetail }}</p>
      <p v-if="auth.me" class="auth__email">{{ auth.me.email }}</p>
      <VerifyCheckFailed :state="guide" class="home-failed" />
      <div class="auth__actions home-actions">
        <VerifyLink :to="GUIDE" :label="HOME_TEXT.unverifiedAction" :checking="guide.submitting.value" class="auth__primary-link" @open="$emit('openGuide', GUIDE)" />
        <RouterLink to="/mypage" class="auth__primary-link home-actions__second">{{ HOME_TEXT.unverifiedMyPage }}</RouterLink>
      </div>
    </div>
  </section>
</template>

<style scoped>
.home-notice {
  text-wrap: balance;
}

/* 확인 실패 안내는 메일 주소와 버튼 사이에 둔다. */
.home-failed {
  justify-items: center;
  margin-top: 16px;
}

/* 두 버튼의 너비를 맞춘다. 좁은 화면에서도 넘치지 않는다. */
.home-actions {
  grid-template-columns: minmax(min(200px, 100%), max-content);
  justify-content: center;
}

.home-actions .auth__primary-link {
  justify-self: stretch;
  width: auto;
}

.home-actions .home-actions__second {
  border: 1px solid var(--c-input);
  background: #fff;
  color: var(--c-body);
}

/* 키보드로 옮겨 올 때 상단 막대와 하단 메뉴에 가리지 않게 한다(다른 홈 버튼과 같은 값). */
.auth__primary-link {
  scroll-margin: 84px 0 100px;
}
</style>
