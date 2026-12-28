<script setup lang="ts">
// 공통 대화상자(P7-5B 신규, 2026-12-22 승인 U2·명세 §3·§9). 확정 시안 modal(550px·라운드 14px·하단 버튼 오른쪽)과 모바일(≤760) 하단 시트.
// - role=dialog·aria-modal·제목 연결. 열리면 [data-autofocus] 요소(없으면 제목)로 포커스, Tab·Shift+Tab은 안에서만 돈다.
// - Escape·배경 클릭·[닫기]는 close 이벤트만 보낸다(닫을지는 부모가 정한다). busy 동안에는 보내지 않는다.
// - busy가 켜지는 순간 포커스가 안의 버튼에 있으면 비활성되기 전에 제목으로 옮겨 body로 빠지지 않게 한다.
// - 열려 있는 동안 배경(#app)을 inert로 두고 문서 스크롤을 잠근다. 닫히면 되돌리고, returnFocus 대상(없으면 연 순간의 요소)으로 포커스를 돌려준다.
import { nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import AppIcon from './AppIcon.vue'

const props = withDefaults(
  defineProps<{
    title: string
    busy?: boolean
    closeLabel?: string
    /** 닫힐 때 포커스를 돌려줄 대상. 없거나 문서에 없으면 연 순간 포커스가 있던 요소 */
    returnFocus?: (() => HTMLElement | null | undefined) | null
    describedby?: string
  }>(),
  { busy: false, closeLabel: '닫기', returnFocus: null, describedby: undefined },
)

const emit = defineEmits<{ close: [] }>()

const titleId = `dialog-${useId()}-title`
const panel = ref<HTMLElement | null>(null)
const heading = ref<HTMLElement | null>(null)
const token = Symbol('dialog')
let opener: HTMLElement | null = null
let pressedOnBackdrop = false

const FOCUSABLE =
  'a[href],button:not([disabled]),input:not([disabled]):not([type="hidden"]),select:not([disabled]),textarea:not([disabled]),[tabindex]:not([tabindex="-1"])'

function isShown(el: HTMLElement): boolean {
  for (let n: HTMLElement | null = el; n && n !== panel.value; n = n.parentElement) {
    if (n.hidden || n.style.display === 'none' || n.hasAttribute('inert')) return false
  }
  return true
}

function focusables(): HTMLElement[] {
  const root = panel.value
  if (!root) return []
  return Array.from(root.querySelectorAll<HTMLElement>(FOCUSABLE)).filter(isShown)
}

function focusHeading(): void {
  heading.value?.focus()
}

/** 처음 포커스: [data-autofocus] 중 보이는 것, 없으면 제목. 부모가 단계가 바뀔 때도 부른다. */
function focusInitial(): void {
  const target = Array.from(panel.value?.querySelectorAll<HTMLElement>('[data-autofocus]') ?? []).find(isShown)
  if (target) target.focus()
  else focusHeading()
}

function isTop(): boolean {
  return dialogStack[dialogStack.length - 1] === token
}

function requestClose(): void {
  if (!props.busy) emit('close')
}

function onDocumentKeydown(e: KeyboardEvent): void {
  if (!isTop()) return
  if (e.key === 'Escape') {
    e.preventDefault()
    requestClose()
    return
  }
  if (e.key !== 'Tab') return
  const list = focusables()
  const active = document.activeElement as HTMLElement | null
  const inside = !!active && !!panel.value?.contains(active)
  if (list.length === 0) {
    e.preventDefault()
    focusHeading()
    return
  }
  const first = list[0]!
  const last = list[list.length - 1]!
  if (e.shiftKey) {
    if (!inside || active === first || active === heading.value) {
      e.preventDefault()
      last.focus()
    }
  } else if (!inside || active === last) {
    e.preventDefault()
    first.focus()
  }
}

/** 포커스가 대화상자 밖으로 나가면(배경 inert가 없는 환경 등) 다시 안으로 가져온다. */
function onDocumentFocusin(e: FocusEvent): void {
  if (!isTop()) return
  const t = e.target as Node | null
  if (t && panel.value && !panel.value.contains(t)) focusHeading()
}

function onBackdropDown(e: MouseEvent): void {
  pressedOnBackdrop = e.target === e.currentTarget
}

function onBackdropClick(e: MouseEvent): void {
  const ok = pressedOnBackdrop && e.target === e.currentTarget
  pressedOnBackdrop = false
  if (ok) requestClose()
}

// busy가 켜질 때 안의 버튼이 비활성되면 브라우저가 포커스를 body로 보낸다. 렌더 전에 제목으로 옮긴다.
watch(
  () => props.busy,
  (busy) => {
    if (!busy) return
    const active = document.activeElement as HTMLElement | null
    if (active && panel.value?.contains(active) && active !== heading.value) focusHeading()
  },
  { flush: 'pre' },
)

onMounted(() => {
  opener = document.activeElement instanceof HTMLElement && document.activeElement !== document.body ? document.activeElement : null
  dialogStack.push(token)
  lockBackground()
  document.addEventListener('keydown', onDocumentKeydown)
  document.addEventListener('focusin', onDocumentFocusin)
  void nextTick(focusInitial)
})

onBeforeUnmount(() => {
  document.removeEventListener('keydown', onDocumentKeydown)
  document.removeEventListener('focusin', onDocumentFocusin)
  const i = dialogStack.indexOf(token)
  if (i >= 0) dialogStack.splice(i, 1)
  unlockBackground()
  const preferred = props.returnFocus?.() ?? null
  const target = preferred && preferred.isConnected ? preferred : opener && opener.isConnected ? opener : null
  target?.focus()
})

defineExpose({ focusInitial, focusHeading })
</script>

<script lang="ts">
// 열린 대화상자 순서(맨 위만 키보드를 처리한다)와 배경 잠금 횟수. 배경은 #app(대화상자는 body로 옮겨 그린다).
const dialogStack: symbol[] = []
let lockCount = 0
let savedOverflow = ''

function lockBackground(): void {
  lockCount += 1
  if (lockCount > 1) return
  savedOverflow = document.body.style.overflow
  document.body.style.overflow = 'hidden'
  document.getElementById('app')?.setAttribute('inert', '')
}

function unlockBackground(): void {
  lockCount = Math.max(0, lockCount - 1)
  if (lockCount > 0) return
  document.body.style.overflow = savedOverflow
  document.getElementById('app')?.removeAttribute('inert')
}
</script>

<template>
  <Teleport to="body">
    <div class="dialog-backdrop" @mousedown="onBackdropDown" @click="onBackdropClick">
      <section ref="panel" class="dialog" role="dialog" aria-modal="true" :aria-labelledby="titleId" :aria-describedby="describedby">
        <header class="dialog__head">
          <h2 :id="titleId" ref="heading" class="dialog__title" tabindex="-1">{{ title }}</h2>
          <button type="button" class="dialog__close" :aria-label="closeLabel" :disabled="busy" @click="requestClose">
            <AppIcon name="close" />
          </button>
        </header>
        <div class="dialog__body"><slot /></div>
        <footer v-if="$slots.footer" class="dialog__foot"><slot name="footer" /></footer>
      </section>
    </div>
  </Teleport>
</template>

<style scoped>
.dialog-backdrop {
  position: fixed;
  inset: 0;
  z-index: 200;
  display: grid;
  place-items: center;
  padding: 16px;
  background: rgb(20 33 49 / 35%);
}

.dialog {
  display: flex;
  flex-direction: column;
  width: min(100%, 550px);
  max-height: 90dvh;
  border-radius: 14px;
  background: #fff;
  box-shadow: 0 10px 40px rgb(24 40 59 / 13%);
  overflow: hidden;
}

.dialog__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 22px 21px 0 25px;
}

.dialog__title {
  min-width: 0;
  margin: 0;
  color: var(--c-ink);
  font-size: var(--fs-xl);
  font-weight: var(--fw-bold);
  letter-spacing: -0.4px;
  /* 한국어는 어절 단위로 줄을 바꾸고, 긴 영문·파일 이름은 넘치지 않게 끊는다. */
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.dialog__close {
  display: inline-flex;
  flex: none;
  align-items: center;
  justify-content: center;
  width: var(--touch-min);
  height: var(--touch-min);
  border: 0;
  border-radius: 50%;
  background: none;
  color: var(--c-body);
  cursor: pointer;
}

.dialog__close:hover:not(:disabled) {
  background: var(--c-side);
}

.dialog__close:disabled {
  color: #9aa6b4;
  cursor: not-allowed;
}

.dialog__body {
  flex: 1 1 auto;
  min-height: 0;
  padding: 16px 25px 4px;
  overflow: auto;
  overscroll-behavior: contain;
}

.dialog__foot {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 10px;
  padding: 21px 25px 25px;
}

@media (max-width: 760px) {
  .dialog-backdrop {
    place-items: end stretch;
    padding: 0;
  }

  .dialog {
    width: 100%;
    max-height: 88dvh;
    border-radius: 14px 14px 0 0;
  }

  .dialog__head {
    padding: 16px 12px 0 20px;
  }

  .dialog__title {
    font-size: 1.25rem;
  }

  .dialog__body {
    padding: 14px 20px 4px;
  }

  .dialog__foot {
    padding: 16px 20px calc(20px + env(safe-area-inset-bottom));
  }

  /* 시안 모바일: 하단 버튼 균등 폭. 글자가 길어 반 폭에 들어가지 않으면 한 줄 전체로 내린다. */
  .dialog__foot > :slotted(*) {
    flex: 1 1 auto;
    min-width: calc(50% - 5px);
  }
}
</style>
