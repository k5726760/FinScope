<script setup lang="ts">
// 429·503 대기 안내(업로드 화면 전용 조합). 공통 RetryAfterNotice에 무엇이 실패했는지와 이유를 나눠 넘기고,
// 남은 시간이 0이 되면 "잠시 후" 대신 지금 할 수 있는 일을 알린다. 요청은 보내지 않는다(누르는 것은 사용자).
import { computed } from 'vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { waitReason } from './texts'

const props = defineProps<{
  /** 서버 문구 */
  message: string
  remaining: number
  initialSeconds: number | null
  /** 무엇이 실패했는지. 바로 위 제목이 이미 말하고 있으면 넘기지 않는다 */
  subject?: string
  label?: string
  /** 대기가 끝난 뒤 문구. 없으면 끝난 뒤에는 아무것도 보이지 않는다(자동으로 다시 확인하거나 다른 문구가 대신할 때) */
  ready?: string
}>()

/** 서버가 시간을 주지 않았으면 끝나는 때도 알 수 없으므로 서버 문구를 그대로 둔다. */
const timed = computed(() => props.initialSeconds !== null && props.initialSeconds > 0)
const reason = computed(() => (timed.value ? waitReason(props.message) : props.message))
</script>

<template>
  <RetryAfterNotice
    v-if="!timed || remaining > 0"
    :title="subject ?? reason"
    :detail="subject ? reason : null"
    :remaining="remaining"
    :initial-seconds="initialSeconds"
    :label="label"
  />
  <StatusMessage v-else-if="ready" :title="subject ?? ready" :detail="subject ? ready : null" live="polite" />
</template>
