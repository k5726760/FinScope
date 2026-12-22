<script setup lang="ts">
// 공지 상세(확정 시안 12-notice-detail). 본문은 일반 텍스트로만 표시한다(HTML로 해석하지 않고 줄바꿈만 유지).
// 상태 구분: 없는 공지(404) / 서버·통신 실패 / 서비스 점검(503 SERVICE_MAINTENANCE·SERVICE_STATUS_UNAVAILABLE).
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { fetchNotice } from '@/api/endpoints/notices'
import { isApiError } from '@/api/errors'
import type { NoticeView } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { formatKstDate } from '@/utils/format'
import { classifyPublicError, type PublicErrorKind } from './publicErrors'

type State = { kind: 'loading' } | { kind: 'ok'; notice: NoticeView } | { kind: PublicErrorKind }

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const state = ref<State>({ kind: 'loading' })
let controller: AbortController | null = null

const showBackLink = computed(() => !auth.isAuthenticated)
// 로그인 상태에서는 앱 상단바의 "공지사항"이 페이지 제목(h1)이다.
const headingTag = computed(() => (auth.isAuthenticated ? 'h2' : 'h1'))

async function load(raw: unknown): Promise<void> {
  controller?.abort()
  const id = typeof raw === 'string' && /^[1-9]\d{0,17}$/.test(raw) ? Number(raw) : NaN
  if (!Number.isSafeInteger(id)) {
    // 숫자가 아닌 주소는 서버에 묻지 않고 "없는 공지"로 본다.
    state.value = { kind: 'not-found' }
    return
  }
  controller = new AbortController()
  state.value = { kind: 'loading' }
  try {
    state.value = { kind: 'ok', notice: await fetchNotice(id, controller.signal) }
  } catch (e) {
    if (isApiError(e) && e.isIgnorable) return
    state.value = { kind: classifyPublicError(e) }
  }
}

watch(() => route.params.id, (id) => void load(id), { immediate: true })
onBeforeUnmount(() => controller?.abort())

function backToList(): void {
  const back = router.options.history.state.back
  if (typeof back === 'string' && back.startsWith('/notices') && !back.startsWith('/notices/')) router.back()
  else void router.push('/notices')
}
</script>

<template>
  <div class="detail">
    <RouterLink v-if="showBackLink" to="/notices" class="detail__crumb"><span aria-hidden="true">‹ </span>공지사항</RouterLink>

    <p v-if="state.kind === 'loading'" class="detail__state" role="status">공지사항을 불러오는 중입니다.</p>

    <article v-else-if="state.kind === 'ok'" class="detail__article" aria-labelledby="notice-title">
      <component :is="headingTag" id="notice-title" class="detail__title">{{ state.notice.title }}</component>
      <p class="detail__date num"><time :datetime="state.notice.publishedAt">{{ formatKstDate(state.notice.publishedAt) }}</time></p>
      <div class="detail__body">{{ state.notice.body }}</div>
    </article>

    <StatusMessage v-else-if="state.kind === 'not-found'" class="detail__state" title="공지사항을 찾을 수 없습니다." detail="삭제되었거나 게시 기간이 끝난 공지일 수 있습니다." live="polite" />
    <StatusMessage v-else-if="state.kind === 'maintenance'" class="detail__state" title="서비스 점검 중입니다." detail="점검 안내에서 진행 상황을 확인해 주세요." live="polite">
      <RouterLink to="/maintenance" class="detail__inline-link">점검 안내 보기</RouterLink>
    </StatusMessage>
    <StatusMessage v-else class="detail__state" title="공지사항을 불러오지 못했습니다." detail="네트워크 연결을 확인한 뒤 다시 시도해 주세요." live="polite">
      <BaseButton variant="secondary" @click="load(route.params.id)">다시 시도</BaseButton>
    </StatusMessage>

    <div class="detail__foot">
      <BaseButton variant="secondary" @click="backToList">목록으로</BaseButton>
    </div>
  </div>
</template>

<style scoped src="./detail.css"></style>
