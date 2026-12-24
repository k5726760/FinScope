<script setup lang="ts">
// 메인 홈페이지 하단 공지 한 줄. 공개 공지 목록 첫 페이지의 맨 앞(고정 공지 우선, 없으면 최신 공지)을 보여 준다.
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import { fetchNoticePage } from '@/api/endpoints/notices'
import { isApiError } from '@/api/errors'
import type { NoticeView } from '@/api/types'

type State = { kind: 'loading' } | { kind: 'ok'; notice: NoticeView } | { kind: 'empty' } | { kind: 'error' }
const state = ref<State>({ kind: 'loading' })

let disposed = false

async function load(): Promise<void> {
  try {
    const page = await fetchNoticePage(null, 1)
    const first = page.pinned[0] ?? page.items[0]
    state.value = first ? { kind: 'ok', notice: first } : { kind: 'empty' }
  } catch (e) {
    // 세션이 끝나 취소된 요청이면(이 화면에는 그대로 머문다) 새 세션 상태로 다시 읽는다.
    if (isApiError(e) && e.isIgnorable) return disposed ? undefined : load()
    state.value = { kind: 'error' }
  }
}

onMounted(load)
onBeforeUnmount(() => {
  disposed = true
})
</script>

<template>
  <section class="latest" aria-labelledby="latest-title">
    <h2 id="latest-title" class="latest__label"><AppIcon name="notice" />공지사항</h2>
    <p class="latest__body">
      <RouterLink v-if="state.kind === 'ok'" :to="`/notices/${state.notice.id}`" class="latest__title">{{ state.notice.title }}</RouterLink>
      <span v-else-if="state.kind === 'empty'" class="latest__muted">등록된 공지사항이 없습니다.</span>
      <span v-else-if="state.kind === 'error'" class="latest__muted">공지사항을 불러오지 못했습니다.</span>
      <span v-else class="latest__muted" aria-busy="true">공지사항을 불러오는 중입니다.</span>
    </p>
    <RouterLink to="/notices" class="latest__more">전체 보기<span aria-hidden="true"> ›</span></RouterLink>
  </section>
</template>

<style scoped>
.latest {
  display: flex;
  align-items: center;
  gap: 20px;
  padding: 14px 24px;
  border-radius: 8px;
  background: #f3f6f9;
  font-size: 18px;
}

.latest__label {
  display: flex;
  flex-shrink: 0;
  align-items: center;
  gap: 10px;
  margin: 0;
  padding-right: 20px;
  border-right: 1px solid #d6dee7;
  font-size: inherit;
  font-weight: var(--fw-bold);
  white-space: nowrap;
}

.latest__body {
  min-width: 0;
  margin: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.latest__title {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  color: var(--c-body);
  text-decoration: none;
}

.latest__title:hover {
  text-decoration: underline;
}

.latest__muted {
  color: var(--c-muted);
}

.latest__more {
  display: inline-flex;
  flex-shrink: 0;
  align-items: center;
  min-height: var(--touch-min);
  margin-left: auto;
  color: var(--c-link);
  text-decoration: none;
  white-space: nowrap;
}

@media (max-width: 900px) {
  .latest {
    gap: 12px;
    padding: 10px 16px;
    font-size: 14px;
  }

  .latest__label {
    padding-right: 12px;
  }
}

@media (max-width: 420px) {
  .latest {
    flex-wrap: wrap;
    row-gap: 0;
  }

  .latest__body {
    flex: 1 1 100%;
    order: 3;
  }
}
</style>
