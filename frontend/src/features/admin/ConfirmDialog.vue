<script setup lang="ts">
// 되돌리기 어려운 관리 작업의 확인 창. 대상과 영향은 기본 슬롯에 적는다.
// 안내가 길면 pinned 슬롯에 꼭 봐야 할 내용을 적는다. 그 내용과 확인란은 스크롤해도 하단 버튼 바로 위에 남고, 내용이 더 있으면 알려 준다.
// 요청은 한 번만 보낸다. 다른 관리자가 먼저 바꿨거나(409·404) 대상의 상태가 달라졌거나(미인증) 결과를 알 수 없으면 다시 보낼 수 없게 하고, 닫을 때 부모가 현재 상태를 다시 읽는다.
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import { useAuthSubmit } from '@/features/auth/useAuthSubmit'
import FormFeedback from '@/features/mypage/FormFeedback.vue'
import { isUndetermined } from '@/features/mypage/outcome'
import { ADMIN_TEXT as T } from './texts'

const props = defineProps<{
  title: string
  confirmLabel: string
  danger?: boolean
  /** 있으면 이 문장에 체크해야 진행할 수 있다. */
  checkLabel?: string
  task: () => Promise<void>
}>()
const emit = defineEmits<{ close: [refresh: boolean]; done: []; busy: [value: boolean] }>()

const { submitting, formError, maintenance, wait, limit, clearMessages, run } = useAuthSubmit([])
const checked = ref(false)
const stop = ref<'none' | 'stale' | 'unknown'>('none')
const notice = computed(() => (stop.value === 'unknown' ? { title: T.unknownAction, detail: T.unknownActionDetail, latest: false } : null))
watch(submitting, (v) => emit('busy', v))

/** 스크롤 영역의 끝이 보이지 않으면 내용이 더 있다. 한 번이라도 넘쳤으면 키보드로 스크롤할 수 있게 초점을 받는다. */
const end = ref<HTMLElement | null>(null)
const more = ref(false)
const scrollable = ref(false)
let observer: IntersectionObserver | null = null
onMounted(() => {
  if (!end.value || !('IntersectionObserver' in window)) return
  observer = new IntersectionObserver((entries) => {
    more.value = entries[entries.length - 1]?.isIntersecting === false
    if (more.value) scrollable.value = true
  })
  observer.observe(end.value)
})
onBeforeUnmount(() => observer?.disconnect())

async function confirm(): Promise<void> {
  if (stop.value !== 'none' || (props.checkLabel && !checked.value)) return
  const ok = await run(props.task, (fb) => {
    if (isUndetermined(fb)) {
      clearMessages()
      stop.value = 'unknown'
    } else if (fb.code === 'CONCURRENT_MODIFICATION' || fb.code === 'TARGET_EMAIL_NOT_VERIFIED' || fb.status === 404 || fb.status === 403) stop.value = 'stale'
  })
  if (ok) emit('done')
}
</script>

<template>
  <BaseDialog :title="title" :busy="submitting" @close="emit('close', stop !== 'none')">
    <div class="dialog-body dialog-body--admin" :tabindex="scrollable ? 0 : undefined" :role="scrollable ? 'group' : undefined" :aria-label="scrollable ? title : undefined">
      <slot />
      <template v-if="!$slots.pinned">
        <label v-if="checkLabel && stop === 'none'" class="check"><input v-model="checked" type="checkbox" :disabled="submitting" />{{ checkLabel }}</label>
        <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" :notice="notice" />
      </template>
    </div>
    <template v-if="$slots.pinned">
      <div class="pinned" :class="{ 'pinned--last': stop !== 'none' }">
        <p v-if="more" class="cue" aria-hidden="true">{{ T.scrollCue }}</p>
        <slot v-if="stop === 'none'" name="pinned" />
        <FormFeedback :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" :notice="notice" />
      </div>
      <label v-if="checkLabel && stop === 'none'" class="check pinned-check"><input v-model="checked" type="checkbox" :disabled="submitting" />{{ checkLabel }}</label>
      <div ref="end" class="end" />
    </template>
    <template #footer>
      <BaseButton variant="secondary" :disabled="submitting" @click="emit('close', stop !== 'none')">{{ stop === 'none' ? T.cancel : T.close }}</BaseButton>
      <BaseButton
        v-if="stop === 'none'"
        :variant="danger ? 'danger' : 'primary'"
        :loading="submitting"
        :disabled="limit.active.value || (!!checkLabel && !checked)"
        @click="confirm"
        >{{ submitting ? T.processing : confirmLabel }}</BaseButton
      >
    </template>
  </BaseDialog>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.pinned,
.pinned-check {
  position: sticky;
  z-index: 1;
  background: #fff;
  word-break: keep-all;
}

.pinned {
  bottom: var(--touch-min);
  display: grid;
  gap: 12px;
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--c-line);
}

.pinned--last,
.pinned-check {
  bottom: 0;
  box-shadow: 0 5px 0 #fff; /* 스크롤 영역 아래 여백으로 지나가는 글자를 가린다 */
}

.dialog-body--admin:focus-visible {
  outline-offset: 4px;
}

.end {
  height: 1px;
}

/* 내용이 더 있을 때만 고정 영역 바로 위에 겹쳐 보인다. 자리를 차지하지 않아 내용이 움직이지 않는다. */
.cue {
  position: absolute;
  right: 0;
  bottom: calc(100% + 1px);
  left: 0;
  padding: 28px 0 8px;
  background: linear-gradient(rgb(255 255 255 / 0%), #fff 24px);
  color: var(--c-select);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  text-align: center;
  pointer-events: none;
}

/* 가로로 눕힌 휴대폰처럼 매우 낮은 창: 안내를 확인란 줄 오른쪽으로 옮겨 내용을 읽을 자리를 넓힌다. */
@media (max-height: 430px) and (min-width: 480px) {
  .pinned {
    z-index: 2;
  }

  .cue {
    bottom: calc(-1 * var(--touch-min));
    left: auto;
    padding: 0;
    background: none;
    line-height: var(--touch-min);
  }
}
</style>
<style>
/* 관리자 확인 창의 제목만 어절 단위로 줄을 바꾼다. 공통 대화상자는 바꾸지 않는다(P7-11 검토). */
.dialog:has(.dialog-body--admin) .dialog__title {
  word-break: keep-all;
}
</style>
