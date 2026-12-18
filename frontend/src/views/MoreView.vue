<script setup lang="ts">
// 모바일 더보기. 관리자 항목은 ROLE_ADMIN일 때만 DOM에 넣는다(화면 편의, 권한은 서버가 확인).
import { computed } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import { MORE_ITEMS } from '@/app/navigation'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const router = useRouter()
const items = computed(() => MORE_ITEMS.filter((i) => !i.adminOnly || auth.isAdmin))

function logout(): void {
  auth.endSession()
  void router.replace('/login')
}
</script>

<template>
  <section class="more" aria-label="더보기 메뉴">
    <ul class="more__list">
      <li v-for="item in items" :key="item.to">
        <RouterLink :to="item.to" class="more__item"><AppIcon :name="item.icon" />{{ item.label }}</RouterLink>
      </li>
    </ul>
    <button type="button" class="more__logout" @click="logout">로그아웃</button>
  </section>
</template>

<style scoped>
.more__list {
  margin: 0;
  padding: 0;
  list-style: none;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
}

.more__list li + li {
  border-top: 1px solid var(--c-line);
}

.more__item {
  display: flex;
  align-items: center;
  gap: 12px;
  min-height: 52px;
  padding: 0 16px;
  color: var(--c-body);
  text-decoration: none;
}

.more__logout {
  width: 100%;
  min-height: var(--touch-min);
  margin-top: 16px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-body);
  cursor: pointer;
}
</style>
