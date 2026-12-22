<script setup lang="ts">
// 서비스 점검 안내(공개, GET /service-status + GET /maintenance). 서버가 주지 않은 종료 시각·복구 시각을 만들지 않는다.
// 상태 구분: 점검 중(ON) / 상태 확인 불가(UNKNOWN, 서버 판정) / 점검 아님(OFF) / 조회 자체 실패(통신 오류).
import { computed, onMounted, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import NoticeStatusMark from '@/features/notices/NoticeStatusMark.vue'
import { fetchMaintenance } from '@/api/endpoints/notices'
import { isApiError } from '@/api/errors'
import type { MaintenanceWindowView, ServiceStatusResponse } from '@/api/types'
import { safeRedirect } from '@/app/guards'
import { useServiceStatusStore } from '@/stores/serviceStatus'
import { formatKstDateTime } from '@/utils/format'

type State = { kind: 'loading' } | { kind: 'status'; status: ServiceStatusResponse } | { kind: 'failed' }

const route = useRoute()
const router = useRouter()
const service = useServiceStatusStore()
const state = ref<State>({ kind: 'loading' })
const checking = ref(false)
const windows = ref<{ current: MaintenanceWindowView[]; upcoming: MaintenanceWindowView[] } | null>(null)

const mode = computed(() => (state.value.kind === 'status' ? state.value.status.mode : null))
// 안전한 내부 경로일 때만 돌아간다(외부 주소·형식 오류면 null → 처음 화면).
const returnTo = computed(() => {
  const raw = route.query.redirect
  return typeof raw === 'string' && safeRedirect(raw, '') === raw ? raw : null
})

async function check(): Promise<void> {
  checking.value = true
  try {
    state.value = { kind: 'status', status: await service.refresh() }
  } catch (e) {
    if (isApiError(e) && e.isIgnorable) return
    state.value = { kind: 'failed' }
  } finally {
    checking.value = false
  }
  try {
    windows.value = await fetchMaintenance()
  } catch {
    // 점검 일정 목록은 보조 정보다. 불러오지 못하면 목록만 숨긴다.
    windows.value = null
  }
}

function leave(): void {
  void router.replace(returnTo.value ?? '/')
}

onMounted(check)
</script>

<template>
  <div class="mt">
    <p v-if="state.kind === 'loading'" class="mt__muted" role="status">서비스 상태를 확인하고 있습니다.</p>

    <section v-else class="mt__panel" aria-labelledby="mt-title" aria-live="polite">
      <template v-if="mode === 'ON' && state.kind === 'status'">
        <h1 id="mt-title" class="mt__title">서비스 점검 중입니다.</h1>
        <p v-if="state.status.message" class="mt__message">{{ state.status.message }}</p>
        <p v-if="formatKstDateTime(state.status.expectedEndAt)" class="mt__meta num">
          종료 예정 <time :datetime="state.status.expectedEndAt ?? undefined">{{ formatKstDateTime(state.status.expectedEndAt) }}</time>
        </p>
        <p class="mt__muted">점검이 끝나면 다시 이용할 수 있습니다. 공지사항은 점검 중에도 볼 수 있습니다.</p>
      </template>
      <template v-else-if="mode === 'UNKNOWN'">
        <h1 id="mt-title" class="mt__title">서비스 상태를 확인하고 있습니다.</h1>
        <p class="mt__muted">잠시 후 다시 확인해 주세요.</p>
      </template>
      <template v-else-if="mode === 'OFF'">
        <h1 id="mt-title" class="mt__title">현재 진행 중인 점검이 없습니다.</h1>
        <p class="mt__muted">서비스를 정상적으로 이용할 수 있습니다.</p>
      </template>
      <template v-else>
        <h1 id="mt-title" class="mt__title">서비스 상태를 확인할 수 없습니다.</h1>
        <p class="mt__muted">네트워크 연결을 확인한 뒤 다시 시도해 주세요.</p>
      </template>

      <div class="mt__actions">
        <BaseButton v-if="mode === 'OFF'" @click="leave">{{ returnTo ? '이전 화면으로' : '처음 화면으로' }}</BaseButton>
        <BaseButton v-else :loading="checking" @click="check">다시 확인</BaseButton>
        <RouterLink to="/notices" class="mt__link">공지사항 보기</RouterLink>
      </div>
    </section>

    <section v-if="windows && windows.current.length + windows.upcoming.length > 0" class="mt__schedule" aria-labelledby="mt-schedule">
      <h2 id="mt-schedule" class="mt__subtitle">점검 일정</h2>
      <ul class="mt__list">
        <li v-for="w in windows.current" :key="`c${w.id}`">
          <RouterLink :to="`/notices/maintenance/${w.id}`" class="mt__item"
            ><NoticeStatusMark status="ongoing" class="mt__tag" /><span class="mt__name">{{ w.title }}</span
            ><span class="mt__when num">{{ formatKstDateTime(w.scheduledStartAt) }} ~ {{ formatKstDateTime(w.scheduledEndAt) }}</span></RouterLink
          >
        </li>
        <li v-for="w in windows.upcoming" :key="`u${w.id}`">
          <RouterLink :to="`/notices/maintenance/${w.id}`" class="mt__item"
            ><NoticeStatusMark status="upcoming" class="mt__tag" /><span class="mt__name">{{ w.title }}</span
            ><span class="mt__when num">{{ formatKstDateTime(w.scheduledStartAt) }} ~ {{ formatKstDateTime(w.scheduledEndAt) }}</span></RouterLink
          >
        </li>
      </ul>
    </section>
  </div>
</template>

<style scoped>
.mt {
  width: 100%;
  max-width: 760px;
  margin: 0 auto;
  padding: 72px 24px 80px;
}

.mt__title {
  margin: 0 0 14px;
  font-size: 30px;
  line-height: 1.35;
  letter-spacing: -0.03em;
}

.mt__message {
  margin: 0 0 12px;
  color: var(--c-body);
  font-size: 18px;
  white-space: pre-line;
  overflow-wrap: anywhere;
  word-break: keep-all;
}

.mt__meta {
  margin: 0 0 12px;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.mt__muted {
  margin: 0;
  color: var(--c-muted);
}

.mt__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 16px;
  margin-top: 28px;
}

.mt__link {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  color: var(--c-link);
}

.mt__schedule {
  margin-top: 48px;
  padding-top: 28px;
  border-top: 1px solid var(--c-line);
}

.mt__subtitle {
  margin: 0 0 8px;
  font-size: 20px;
}

.mt__list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.mt__item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 10px;
  padding: 14px 0;
  border-bottom: 1px solid var(--c-line);
  color: var(--c-ink);
  text-decoration: none;
}

.mt__tag {
  --mark-icon: 16px;
  --mark-text: 14px;
}

.mt__name {
  font-weight: var(--fw-semibold);
}

.mt__when {
  margin-left: auto;
  color: var(--c-muted);
  font-size: 14px;
}

@media (max-width: 760px) {
  .mt {
    padding: 32px 16px 48px;
  }

  .mt__title {
    font-size: 23px;
  }

  .mt__message {
    font-size: 16px;
  }

  .mt__when {
    flex-basis: 100%;
    margin-left: 0;
  }
}
</style>
