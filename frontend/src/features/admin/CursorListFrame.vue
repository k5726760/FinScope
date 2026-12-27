<script setup lang="ts">
// 관리자 커서 목록의 공통 틀: 불러오는 중·실패·빈 목록·새로 읽기 실패·더 보기.
import BaseButton from '@/components/base/BaseButton.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import type { useCursorList } from '@/composables/useCursorList'
import CardFailure from '@/features/home/CardFailure.vue'
import { ADMIN_TEXT as T } from './texts'

const props = defineProps<{
  // 항목 모양은 부모의 표만 알면 된다.
  list: Pick<ReturnType<typeof useCursorList<{ id: number }>>, 'status' | 'failure' | 'hasNext' | 'more' | 'staleList' | 'load' | 'loadMore'>
  empty: boolean
  failedText: string
  emptyText: string
}>()
const { status, hasNext, more, staleList, failure } = props.list
</script>

<template>
  <p v-if="status === 'loading'" class="state" role="status">{{ T.loading }}</p>
  <div v-else-if="status === 'error'" class="state"><CardFailure :title="failedText" :source="failure" @retry="list.load()" /></div>
  <template v-else>
    <StatusMessage v-if="staleList" :title="T.staleList" tone="warning" live="polite">
      <BaseButton variant="secondary" @click="list.load(true)">{{ T.retry }}</BaseButton>
    </StatusMessage>
    <p v-if="empty" class="state">{{ emptyText }}</p>
    <slot v-else />
    <div v-if="hasNext" class="more">
      <p v-if="more === 'error'" class="more__error" role="status">{{ T.moreFailed }}</p>
      <BaseButton variant="secondary" :loading="more === 'loading'" @click="list.loadMore()">{{ more === 'loading' ? T.moreLoading : more === 'error' ? T.retry : T.more }}</BaseButton>
    </div>
  </template>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.more {
  display: grid;
  justify-items: center;
  gap: 8px;
}

.more__error {
  color: var(--c-warn);
}
</style>
