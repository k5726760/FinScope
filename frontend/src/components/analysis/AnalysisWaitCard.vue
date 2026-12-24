<script setup lang="ts">
// 카드 안 분석 대기 표시(P7_FINAL_UI_SPEC §7.1, 확정 시안 "분석대기 보완시안"). 요청과 시간은 화면의 대기 관리자가 맡는다.
// 화면 읽기 프로그램 알림은 여기서 하지 않는다. 대기 카드가 여러 개면 같은 문장이 겹쳐 읽히므로 화면이 한 번만 알린다.
import { computed, ref, watch } from 'vue'
import type { WaitPhase } from '@/composables/useAnalysisWaitCoordinator'
import { WAIT_TEXT, waitMessage } from './waitText'

const props = defineProps<{ phase: WaitPhase; requesting: boolean }>()
const emit = defineEmits<{ check: [] }>()

const message = computed(() => waitMessage(props.phase))
const pressed = ref(false)
watch(
  () => props.requesting,
  (on) => {
    if (!on) pressed.value = false
  },
)

/** 비활성으로 만들면 포커스를 잃으므로 aria-disabled로 막는다. 3초마다 하는 자동 확인에는 버튼 모양을 바꾸지 않는다. */
function check(): void {
  if (pressed.value) return
  pressed.value = true
  // 자동 확인이 진행 중이면 새 요청을 만들지 않고 그 결과를 기다린다.
  if (!props.requesting) emit('check')
}
</script>

<template>
  <div class="analysis-wait">
    <span class="analysis-wait__icon" aria-hidden="true">
      <svg v-if="phase === 'stopped'" class="analysis-wait__still" viewBox="0 0 24 24"><path d="M20 12a8 8 0 1 1-2.6-5.9M20 3v5h-5" /></svg>
      <span v-else class="analysis-wait__spinner"></span>
    </span>
    <p class="analysis-wait__title">{{ message.title }}</p>
    <p class="analysis-wait__detail">{{ message.detail }}</p>
    <button v-if="phase !== 'initial'" type="button" class="analysis-wait__button" :aria-disabled="pressed ? 'true' : undefined" @click="check">
      {{ WAIT_TEXT.recheck }}
    </button>
  </div>
</template>

<style scoped>
.analysis-wait {
  display: flex;
  flex: 1;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 9px;
  min-height: 222px;
  padding: 14px 8px;
  text-align: center;
  word-break: keep-all;
}

.analysis-wait__icon {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  margin-bottom: 7px;
  color: var(--c-brand);
}

.analysis-wait__spinner {
  width: 26px;
  height: 26px;
  border: 2.5px solid #dce7f2;
  border-top-color: var(--c-brand);
  border-right-color: var(--c-brand);
  border-radius: 50%;
  animation: analysis-spin 1s linear infinite;
}

.analysis-wait__still {
  width: 26px;
  height: 26px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.65;
  stroke-linecap: round;
  stroke-linejoin: round;
}

.analysis-wait__title {
  color: var(--c-ink);
  font-size: 16px;
  font-weight: 650;
}

.analysis-wait__detail {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  text-wrap: balance;
}

.analysis-wait__button {
  min-height: var(--touch-min);
  margin-top: 7px;
  padding: 8px 16px;
  border: 1px solid #9eb8d3;
  border-radius: 7px;
  background: #fff;
  color: var(--c-link);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  cursor: pointer;
  scroll-margin: 84px 0 100px;
}

.analysis-wait__button[aria-disabled='true'] {
  border-color: var(--c-line);
  background: var(--c-side);
  color: #5e6b7a;
  cursor: not-allowed;
}

@keyframes analysis-spin {
  to {
    transform: rotate(360deg);
  }
}

@media (max-width: 760px) {
  .analysis-wait {
    min-height: 208px;
  }

  .analysis-wait__title {
    font-size: 15px;
  }

  .analysis-wait__detail {
    font-size: 13px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .analysis-wait__spinner {
    animation: none;
  }
}
</style>
