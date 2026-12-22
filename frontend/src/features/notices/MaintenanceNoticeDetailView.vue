<script setup lang="ts">
// 시스템 점검 안내 상세. 공개 API에 점검 안내 단건 조회가 없으므로 GET /maintenance의 current·upcoming에서 id로 찾는다.
// 목록에 없으면(끝났거나 취소됨) "찾을 수 없음"으로 구분한다.
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { fetchMaintenance } from '@/api/endpoints/notices'
import { isApiError } from '@/api/errors'
import type { MaintenanceWindowView } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { formatKstDateTime } from '@/utils/format'
import { classifyPublicError, type PublicErrorKind } from './publicErrors'
import NoticeStatusMark from './NoticeStatusMark.vue'

type Found = { window: MaintenanceWindowView; status: 'ongoing' | 'upcoming' }
type State = { kind: 'loading' } | ({ kind: 'ok' } & Found) | { kind: PublicErrorKind }

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const state = ref<State>({ kind: 'loading' })
const headingTag = computed(() => (auth.isAuthenticated ? 'h2' : 'h1'))

async function load(raw: unknown): Promise<void> {
  const id = typeof raw === 'string' && /^[1-9]\d{0,17}$/.test(raw) ? Number(raw) : NaN
  if (!Number.isSafeInteger(id)) {
    state.value = { kind: 'not-found' }
    return
  }
  state.value = { kind: 'loading' }
  try {
    const view = await fetchMaintenance()
    const cur = view.current.find((w) => w.id === id)
    const up = view.upcoming.find((w) => w.id === id)
    state.value = cur ? { kind: 'ok', window: cur, status: 'ongoing' } : up ? { kind: 'ok', window: up, status: 'upcoming' } : { kind: 'not-found' }
  } catch (e) {
    if (isApiError(e) && e.isIgnorable) return
    state.value = { kind: classifyPublicError(e) }
  }
}

watch(() => route.params.id, (id) => void load(id), { immediate: true })

function backToList(): void {
  const back = router.options.history.state.back
  if (typeof back === 'string' && back.startsWith('/notices') && !back.startsWith('/notices/')) router.back()
  else void router.push({ path: '/notices', query: { tab: 'maintenance' } })
}
</script>

<template>
  <div class="detail">
    <RouterLink v-if="!auth.isAuthenticated" :to="{ path: '/notices', query: { tab: 'maintenance' } }" class="detail__crumb"><span aria-hidden="true">‹ </span>시스템 점검</RouterLink>

    <p v-if="state.kind === 'loading'" class="detail__state" role="status">점검 안내를 불러오는 중입니다.</p>
    <article v-else-if="state.kind === 'ok'" class="detail__article" aria-labelledby="window-title">
      <p class="detail__tag"><NoticeStatusMark :status="state.status" /></p>
      <component :is="headingTag" id="window-title" class="detail__title">{{ state.window.title }}</component>
      <p class="detail__date num">
        점검 일정 <time :datetime="state.window.scheduledStartAt">{{ formatKstDateTime(state.window.scheduledStartAt) }}</time> ~
        <time :datetime="state.window.scheduledEndAt">{{ formatKstDateTime(state.window.scheduledEndAt) }}</time>
      </p>
      <div class="detail__body">{{ state.window.body }}</div>
    </article>
    <StatusMessage v-else-if="state.kind === 'not-found'" class="detail__state" title="점검 안내를 찾을 수 없습니다." detail="이미 끝났거나 취소된 점검일 수 있습니다." live="polite" />
    <StatusMessage v-else-if="state.kind === 'maintenance'" class="detail__state" title="서비스 점검 중입니다." detail="점검 안내에서 진행 상황을 확인해 주세요." live="polite">
      <RouterLink to="/maintenance" class="detail__inline-link">점검 안내 보기</RouterLink>
    </StatusMessage>
    <StatusMessage v-else class="detail__state" title="점검 안내를 불러오지 못했습니다." detail="네트워크 연결을 확인한 뒤 다시 시도해 주세요." live="polite">
      <BaseButton variant="secondary" @click="load(route.params.id)">다시 시도</BaseButton>
    </StatusMessage>

    <div class="detail__foot">
      <BaseButton variant="secondary" @click="backToList">목록으로</BaseButton>
    </div>
  </div>
</template>

<style scoped src="./detail.css"></style>
