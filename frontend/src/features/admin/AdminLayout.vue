<script setup lang="ts">
// 관리자 화면 틀: 보조 메뉴와 현재 점검 상태. 관리자에게만 그리지만 화면 편의일 뿐이며, 권한은 서버가 모든 요청에서 확인한다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute } from 'vue-router'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { ADMIN_NAV } from '@/app/navigation'
import { onSessionEnd } from '@/app/session'
import { useAuthStore } from '@/stores/auth'
import { useServiceStatusStore } from '@/stores/serviceStatus'
import { ageFlash, clearFlash, flashText } from './flash'
import { ADMIN_TEXT as T } from './texts'

const MODE_PATH = '/admin/service-mode'
const route = useRoute()
const auth = useAuthStore()
const service = useServiceStatusStore()
const nav = ref<HTMLElement | null>(null)
const mode = computed(() => service.status?.mode ?? null)

function isActive(to: string): boolean {
  return route.path === to || (to !== '/admin' && route.path.startsWith(to + '/'))
}

/** 모바일에서 가로로 넘친 메뉴 중 지금 화면의 항목이나 초점이 간 항목이 다 보이게 한다. */
function reveal(item: EventTarget | null | undefined): void {
  const bar = nav.value
  if (bar && item instanceof HTMLElement) bar.scrollLeft = item.offsetLeft - (bar.clientWidth - item.offsetWidth) / 2
}

async function revealCurrent(): Promise<void> {
  await nextTick()
  reveal(nav.value?.querySelector('[aria-current="page"]'))
}

watch(
  () => route.path,
  () => {
    ageFlash()
    void revealCurrent()
  },
)
// 창 폭, 세로 스크롤 막대, 글꼴 때문에 메뉴 너비가 바뀔 때만 다시 맞춘다(직접 넘긴 위치는 그대로 둔다).
let widths: ResizeObserver | null = null
onMounted(() => {
  void revealCurrent()
  if (nav.value && 'ResizeObserver' in window) {
    widths = new ResizeObserver(() => void revealCurrent())
    for (const el of [nav.value, ...nav.value.children]) widths.observe(el)
  }
  // 점검 상태를 모르면 안내만 숨긴다. 서버가 요청마다 다시 판정한다.
  service.refresh().catch(() => {})
})
const offSession = onSessionEnd(clearFlash)
onBeforeUnmount(() => {
  widths?.disconnect()
  offSession()
  clearFlash()
})
</script>

<template>
  <div v-if="auth.isAdmin" class="admin">
    <nav ref="nav" class="tabs" :aria-label="T.navLabel" @focusin="reveal($event.target)">
      <RouterLink v-for="n in ADMIN_NAV" :key="n.to" :to="n.to" class="tab" :class="{ 'is-active': isActive(n.to) }" :aria-current="isActive(n.to) ? 'page' : undefined">{{ n.label }}</RouterLink>
    </nav>
    <div v-if="mode === 'ON' || mode === 'UNKNOWN'" class="mode">
      <StatusMessage :title="mode === 'ON' ? T.modeOn : T.modeUnknown" tone="warning" live="polite" />
      <RouterLink v-if="route.path !== MODE_PATH" :to="MODE_PATH" class="mode__link">{{ mode === 'ON' ? T.modeOnLink : T.modeLink }}</RouterLink>
    </div>
    <p class="flash" :class="{ 'flash--on': flashText }" role="status">{{ flashText }}</p>
    <!-- 작성 화면에서 수정 화면으로 옮겨도 새로 만든다(이탈 확인이 화면마다 따로 등록되게). -->
    <RouterView :key="route.path" />
  </div>
</template>

<style scoped>
.admin {
  max-width: 1146px;
  margin: 0 auto;
}

/* 키보드로 옮긴 초점이 모바일 고정 헤더·하단 메뉴에 가리지 않게 한다. */
.admin :deep(:is(a, button, input, textarea)) {
  scroll-margin: 84px 0 100px;
}

.tabs {
  position: relative;
  display: flex;
  gap: 4px;
  margin-bottom: 24px;
  border-bottom: 1px solid var(--c-line);
  overflow-x: auto;
  scrollbar-width: none;
}

.tabs::-webkit-scrollbar {
  display: none;
}

.tab {
  display: inline-flex;
  flex: none;
  align-items: center;
  min-height: var(--touch-min);
  padding: 0 14px;
  border-bottom: 2px solid transparent;
  color: var(--c-muted);
  font-size: 17px;
  text-decoration: none;
  white-space: nowrap;
}

.tab:hover {
  color: var(--c-ink);
}

.tab:focus-visible {
  outline-offset: -2px;
}

.tab.is-active {
  border-bottom-color: var(--c-brand);
  color: var(--c-brand);
  font-weight: var(--fw-semibold);
}

.mode {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 4px 16px;
  margin-bottom: 20px;
  padding: 10px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.mode__link {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
}

.flash {
  color: var(--c-select);
  font-weight: var(--fw-semibold);
}

.flash--on {
  margin-bottom: 16px;
}

@media (max-width: 760px) {
  .tabs {
    margin-inline: -16px;
    padding-inline: 6px;
  }

  .tab {
    padding: 0 10px;
    font-size: 15px;
  }
}
</style>
