<script setup lang="ts">
// 로그인 후 공통 셸: PC 사이드바(264px) / 태블릿(200px) / 모바일 상단 68px + 하단 내비게이션 5개 (P7_FINAL_UI_SPEC §3).
import { computed, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import AppLogo from '@/components/base/AppLogo.vue'
import AccountMenu from './AccountMenu.vue'
import { pageTitle } from '@/app/pageTitle'
import { BOTTOM_NAV, SIDE_ADMIN, SIDE_MAIN, SIDE_NOTICE, SIDE_SETTINGS, bottomNavKey } from '@/app/navigation'
import { useAuthStore } from '@/stores/auth'
import { useServiceStatusStore } from '@/stores/serviceStatus'
import { useUnreadAlertsStore } from '@/stores/unreadAlerts'

const route = useRoute()
const auth = useAuthStore()
const service = useServiceStatusStore()
const alerts = useUnreadAlertsStore()
const title = computed(() => pageTitle.value ?? (typeof route.meta.title === 'string' ? route.meta.title : 'FinScope'))
const isHome = computed(() => route.path === '/home')
const activeBottom = computed(() => bottomNavKey(route.path))

function isActive(to: string): boolean {
  return route.path === to || route.path.startsWith(to + '/')
}

// 로그인 뒤 한 번만 확인한다. 점검 중에는 알림을 조회할 수 없으므로 점검이 끝난 것을 안 뒤로 미룬다.
watch([() => auth.emailVerified, () => service.status?.mode], () => void alerts.ensure(), { immediate: true })
</script>

<template>
  <div class="shell">
    <a class="skip-link" href="#main">본문으로 건너뛰기</a>

    <aside class="sidebar" aria-label="사이드 메뉴">
      <RouterLink to="/home" class="sidebar__brand" aria-label="FinScope 홈">
        <AppLogo :width="182" />
      </RouterLink>
      <nav class="sidebar__nav" aria-label="주 메뉴">
        <RouterLink
          :to="SIDE_NOTICE.to"
          class="nav-item nav-item--notice"
          :class="{ 'is-active': isActive(SIDE_NOTICE.to) }"
          :aria-current="isActive(SIDE_NOTICE.to) ? 'page' : undefined"
        >
          <AppIcon :name="SIDE_NOTICE.icon" />{{ SIDE_NOTICE.label }}
        </RouterLink>
        <RouterLink
          v-for="item in SIDE_MAIN"
          :key="item.to"
          :to="item.to"
          class="nav-item"
          :class="{ 'is-active': isActive(item.to) }"
          :aria-current="isActive(item.to) ? 'page' : undefined"
        >
          <AppIcon :name="item.icon" />{{ item.label }}
        </RouterLink>
      </nav>
      <RouterLink
        v-if="auth.isAdmin"
        :to="SIDE_ADMIN.to"
        class="nav-item nav-item--admin"
        :class="{ 'is-active': isActive(SIDE_ADMIN.to) }"
        :aria-current="isActive(SIDE_ADMIN.to) ? 'page' : undefined"
      >
        <AppIcon :name="SIDE_ADMIN.icon" />{{ SIDE_ADMIN.label }}
      </RouterLink>
      <RouterLink
        :to="SIDE_SETTINGS.to"
        class="nav-item nav-item--settings"
        :class="{ 'is-active': isActive(SIDE_SETTINGS.to) }"
        :aria-current="isActive(SIDE_SETTINGS.to) ? 'page' : undefined"
      >
        <AppIcon :name="SIDE_SETTINGS.icon" />{{ SIDE_SETTINGS.label }}
      </RouterLink>
    </aside>

    <div class="layout">
      <header class="topbar" :class="{ 'topbar--home': isHome }">
        <RouterLink v-if="isHome" to="/home" class="topbar__mobile-logo" aria-label="FinScope 홈">
          <AppLogo :width="135" />
        </RouterLink>
        <h1 class="topbar__title" :class="{ 'topbar__title--home': isHome }">{{ title }}</h1>
        <div class="topbar__actions">
          <RouterLink to="/alerts" class="icon-button" :aria-label="alerts.unread ? '알림, 읽지 않은 알림 있음' : '알림'">
            <AppIcon name="bell" />
            <span v-if="alerts.unread" class="icon-button__dot" aria-hidden="true" />
          </RouterLink>
          <AccountMenu />
        </div>
      </header>

      <main id="main" class="content" tabindex="-1">
        <slot />
      </main>
    </div>

    <nav class="bottom-nav" aria-label="하단 메뉴">
      <RouterLink
        v-for="item in BOTTOM_NAV"
        :key="item.to"
        :to="item.to"
        class="bottom-nav__item"
        :class="{ 'is-active': activeBottom === item.to }"
        :aria-current="activeBottom === item.to ? 'page' : undefined"
      >
        <AppIcon :name="item.icon" />
        <span>{{ item.label }}</span>
      </RouterLink>
    </nav>
  </div>
</template>

<style scoped>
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

.sidebar {
  position: fixed;
  inset: 0 auto 0 0;
  width: var(--sidebar-w);
  display: flex;
  flex-direction: column;
  padding: 29px 16px 20px;
  background: var(--c-side);
  border-right: 1px solid #edf0f4;
  overflow-y: auto;
}

.sidebar__brand {
  display: block;
  margin: 0 10px 27px;
  max-width: calc(100% - 20px);
}

.sidebar__nav {
  display: flex;
  flex-direction: column;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 13px;
  min-height: var(--touch-min);
  margin: 3px 0;
  padding: 13px 14px;
  border-radius: var(--radius-control);
  color: var(--c-body);
  font-size: 16px;
  text-decoration: none;
}

.nav-item:hover {
  background: #edf1f5;
}

.nav-item.is-active {
  background: var(--c-select-bg);
  color: var(--c-select);
  font-weight: 650;
}

.nav-item--notice {
  margin-bottom: 14px;
  padding-bottom: 20px;
  border-bottom: 1px solid var(--c-line);
  border-radius: 0;
}

.nav-item--settings {
  margin-top: auto;
  border-top: 1px solid var(--c-line);
  border-radius: 0;
}

.nav-item--admin {
  margin-top: auto;
}

.nav-item--admin + .nav-item--settings {
  margin-top: 3px;
}

.layout {
  margin-left: var(--sidebar-w);
  min-width: 0;
}

.topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  height: var(--topbar-h);
  padding: 0 34px;
  border-bottom: 1px solid var(--c-line);
}

.topbar__title {
  min-width: 0;
  overflow: hidden;
  font-size: 30px;
  letter-spacing: -0.7px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.topbar__mobile-logo {
  display: none;
}

.topbar__actions {
  display: flex;
  flex: none;
  align-items: center;
  gap: 17px;
}

.icon-button {
  position: relative;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: var(--touch-min);
  height: var(--touch-min);
  border-radius: 50%;
  color: var(--c-body);
}

.icon-button__dot {
  position: absolute;
  top: 9px;
  right: 9px;
  width: 9px;
  height: 9px;
  border: 1.5px solid #fff;
  border-radius: 50%;
  background: var(--c-brand);
}

.icon-button:hover {
  background: var(--c-side);
}

.content {
  max-width: 1480px;
  margin: auto;
  padding: 28px 34px 40px;
}

.content:focus {
  outline: none;
}

.bottom-nav {
  display: none;
}

@media (max-width: 1150px) {
  .sidebar__brand {
    width: 160px;
  }

  .topbar {
    padding: 0 22px;
  }

  .content {
    padding: 22px;
  }
}

@media (max-width: 760px) {
  .sidebar {
    display: none;
  }

  .layout {
    margin: 0;
  }

  .topbar {
    position: sticky;
    top: 0;
    z-index: 5;
    height: var(--mobile-topbar-h);
    padding: 0 18px;
    background: #fff;
  }

  .topbar__title {
    font-size: 23px;
  }

  .topbar__title--home {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip: rect(0 0 0 0);
  }

  .topbar--home .topbar__mobile-logo {
    display: block;
  }

  .topbar__actions {
    gap: 6px;
  }

  .content {
    padding: 18px 16px calc(100px + env(safe-area-inset-bottom));
  }

  .bottom-nav {
    position: fixed;
    right: 0;
    bottom: 0;
    left: 0;
    z-index: 8;
    display: flex;
    align-items: center;
    justify-content: space-around;
    height: calc(68px + env(safe-area-inset-bottom));
    padding-bottom: env(safe-area-inset-bottom);
    background: #fff;
    border-top: 1px solid var(--c-line);
  }

  .bottom-nav__item {
    display: grid;
    flex: 1;
    place-items: center;
    gap: 3px;
    min-width: 0;
    min-height: 52px;
    padding: 3px 0;
    color: var(--c-muted);
    font-size: 11px;
    text-decoration: none;
  }

  .bottom-nav__item.is-active {
    color: var(--c-brand);
    font-weight: 650;
  }

  .bottom-nav__item :deep(.app-icon) {
    width: 23px;
    height: 23px;
  }
}
</style>
