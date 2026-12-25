<script setup lang="ts">
// 프로필 버튼으로 여는 계정 메뉴: 마이페이지·로그아웃. 앱 셸과 로그인 상태의 공개 헤더가 함께 쓴다.
// 열고 닫는 버튼 + 일반 링크·버튼 구조라 Tab·Enter·Space는 브라우저 기본 동작을 쓰고, Escape와 바깥 클릭만 처리한다.
import { nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import UserAvatar from '@/components/base/UserAvatar.vue'
import { logout } from '@/app/logout'
import { useProfileImageStore } from '@/stores/profileImage'

const route = useRoute()
const router = useRouter()
const image = useProfileImageStore()
const panelId = `account-menu-${useId()}`
const open = ref(false)
const root = ref<HTMLElement | null>(null)
const trigger = ref<HTMLButtonElement | null>(null)

/** 메뉴를 닫는다. 포커스가 메뉴 안에 있었거나 사라졌으면 프로필 버튼으로 돌려놓고, 다른 요소로 옮긴 포커스는 그대로 둔다. */
function close(): void {
  if (!open.value) return
  open.value = false
  const active = document.activeElement
  if (active === null || active === document.body || root.value?.contains(active)) trigger.value?.focus({ preventScroll: true })
}

function onDocumentClick(e: MouseEvent): void {
  if (e.target instanceof Node && !root.value?.contains(e.target)) close()
}

/** Tab으로 메뉴를 벗어나면 닫는다. 창 전환(relatedTarget 없음)에는 닫지 않는다. */
function onFocusOut(e: FocusEvent): void {
  if (e.relatedTarget instanceof Node && !root.value?.contains(e.relatedTarget)) open.value = false
}

async function onLogout(): Promise<void> {
  close()
  await nextTick()
  await logout(router)
}

watch(() => route.fullPath, close)
onMounted(() => document.addEventListener('click', onDocumentClick))
onBeforeUnmount(() => document.removeEventListener('click', onDocumentClick))
</script>

<template>
  <div ref="root" class="account" @focusout="onFocusOut" @keydown.esc="close">
    <button ref="trigger" type="button" class="account__trigger" aria-label="계정 메뉴" :aria-expanded="open" :aria-controls="panelId" @click="open = !open">
      <UserAvatar :size="40" :src="image.url" />
    </button>
    <ul v-show="open" :id="panelId" class="account__panel">
      <li><RouterLink to="/mypage" class="account__item" @click="close">마이페이지</RouterLink></li>
      <li><button type="button" class="account__item" @click="onLogout">로그아웃</button></li>
    </ul>
  </div>
</template>

<style scoped>
.account {
  position: relative;
  flex: none;
}

.account__trigger {
  display: flex;
  align-items: center;
  justify-content: center;
  width: var(--touch-min);
  height: var(--touch-min);
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: none;
  cursor: pointer;
}

.account__trigger:hover,
.account__trigger[aria-expanded='true'] {
  background: var(--c-select-bg);
}

.account__panel {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  z-index: 20;
  width: 168px;
  margin: 0;
  padding: 6px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: var(--c-surface);
  list-style: none;
}

.account__item {
  display: flex;
  align-items: center;
  width: 100%;
  min-height: var(--touch-min);
  padding: 0 14px;
  border: 0;
  border-radius: 6px;
  background: none;
  color: var(--c-body);
  font-size: 15px;
  text-align: left;
  text-decoration: none;
  cursor: pointer;
}

.account__item:hover {
  background: var(--c-side);
  color: var(--c-ink);
}
</style>
