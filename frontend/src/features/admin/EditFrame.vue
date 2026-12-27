<script setup lang="ts">
// 작성·수정 화면 틀: 불러오는 중·실패·없음, 저장 충돌 안내와 최신 내용, 저장 결과.
import { RouterLink } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import CardFailure from '@/features/home/CardFailure.vue'
import FormFeedback from '@/features/mypage/FormFeedback.vue'
import { ADMIN_TEXT as T } from './texts'
import type { useVersionedForm } from './useVersionedForm'

const props = defineProps<{
  f: Omit<ReturnType<typeof useVersionedForm<object, object>>, 'item' | 'form' | 'apply' | 'save'>
  failedText: string
  missingText?: string
  missingDetail?: string
  listPath?: string
  /** 취소된 일정처럼 고칠 수 없으면 [최신 내용으로 바꾸기]를 숨긴다. */
  readonly?: boolean
}>()
const { status, failure, notice, saved, wait, limit, formError, maintenance } = props.f
</script>

<template>
  <CardFailure v-if="status === 'error'" :title="failedText" :source="failure" @retry="f.load" />
  <StatusMessage v-else-if="status === 'missing'" :title="missingText ?? ''" :detail="missingDetail" live="polite" />
  <p v-else-if="status === 'loading'" class="state" role="status">{{ T.loading }}</p>
  <template v-else>
    <slot />
    <FormFeedback class="feedback" :wait="wait" :remaining="limit.remaining.value" :error="formError" :maintenance="maintenance" :notice="notice ? { ...notice, latest: false } : null" />
    <RouterLink v-if="notice?.title === T.unknownCreate && listPath" :to="listPath" class="link">{{ T.toList }}</RouterLink>
    <section v-if="notice?.latest" class="latest" :aria-label="T.latestTitle">
      <h2 class="latest__title">{{ T.latestTitle }}</h2>
      <slot name="latest" />
      <div v-if="!readonly"><BaseButton variant="secondary" @click="f.useLatest">{{ T.useLatest }}</BaseButton></div>
    </section>
    <p class="done" role="status">{{ saved }}</p>
    <slot name="actions" />
  </template>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.latest {
  display: grid;
  gap: 14px;
  max-width: 760px;
  padding: 18px 20px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
}

.feedback {
  max-width: 760px;
}

.latest__title {
  font-size: var(--fs-md);
}

.done:empty {
  display: none;
}
</style>
