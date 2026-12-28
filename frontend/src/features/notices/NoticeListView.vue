<script setup lang="ts">
// 공지사항 목록(확정 시안 11-notices + 명세 D16 탭). 시안의 "번호" 열은 API가 번호를 주지 않아 두지 않는다(임의 번호 생성 금지).
import { computed, onBeforeUnmount, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import StatusMessage from '@/components/base/StatusMessage.vue'
import BaseButton from '@/components/base/BaseButton.vue'
import NoticeStatusMark from './NoticeStatusMark.vue'
import { useAuthStore } from '@/stores/auth'
import { NOTICE_TABS, parseNoticeTab, useNoticeFeed } from './useNoticeFeed'

const route = useRoute()
const auth = useAuthStore()
const feed = useNoticeFeed()
const { status, moreStatus, rows, hasNext } = feed

const activeTab = computed(() => parseNoticeTab(route.query.tab))
// 로그인 상태에서는 앱 상단바가 이미 "공지사항" 제목을 보여 준다(제목 중복 방지).
const showHeading = computed(() => !auth.isAuthenticated)
const dateHeader = computed(() => (activeTab.value === 'notice' ? '등록일' : activeTab.value === 'maintenance' ? '점검 일정' : '날짜'))
const emptyText = computed(() => (activeTab.value === 'maintenance' ? '예정된 시스템 점검이 없습니다.' : '등록된 공지사항이 없습니다.'))

watch(activeTab, (t) => void feed.load(t), { immediate: true })
onBeforeUnmount(() => feed.dispose())

function tabLink(key: string) {
  return key === 'all' ? { path: '/notices' } : { path: '/notices', query: { tab: key } }
}
</script>

<template>
  <div class="notices">
    <h1 v-if="showHeading" class="notices__title">공지사항</h1>
    <nav class="notices__tabs" aria-label="공지 종류">
      <RouterLink
        v-for="t in NOTICE_TABS"
        :key="t.key"
        :to="tabLink(t.key)"
        class="notices__tab"
        :class="{ 'is-active': activeTab === t.key }"
        :aria-current="activeTab === t.key ? 'page' : undefined"
        >{{ t.label }}</RouterLink
      >
    </nav>

    <div class="notices__head" aria-hidden="true"><span>제목</span><span>{{ dateHeader }}</span></div>

    <p v-if="status === 'loading'" class="notices__state" role="status">공지사항을 불러오는 중입니다.</p>
    <StatusMessage v-else-if="status === 'error'" class="notices__state" title="공지사항을 불러오지 못했습니다." detail="네트워크 연결을 확인한 뒤 다시 시도해 주세요." live="polite">
      <BaseButton variant="secondary" @click="feed.load(activeTab)">다시 시도</BaseButton>
    </StatusMessage>
    <p v-else-if="status === 'ready' && rows.length === 0" class="notices__state">{{ emptyText }}</p>
    <ul v-else-if="status === 'ready'" class="notices__list">
      <li v-for="row in rows" :key="row.key" class="notices__row">
        <RouterLink :to="row.to" class="notices__link">
          <span class="notices__name" :class="{ 'notices__name--pinned': row.status === 'pinned', 'notices__name--maintenance': row.status === 'ongoing' || row.status === 'upcoming' }"
            ><span v-if="row.status" class="notices__mark"><NoticeStatusMark :status="row.status" /></span
            ><span class="notices__text">{{ row.title }}</span></span
          >
          <span class="notices__date num">{{ row.date }}</span>
        </RouterLink>
      </li>
    </ul>

    <div v-if="status === 'ready' && hasNext" class="notices__more">
      <p v-if="moreStatus === 'error'" class="notices__more-error" role="status">공지사항을 더 불러오지 못했습니다.</p>
      <BaseButton variant="secondary" :loading="moreStatus === 'loading'" @click="feed.loadMore()">{{ moreStatus === 'error' ? '다시 시도' : '더 보기' }}</BaseButton>
    </div>
  </div>
</template>

<style scoped>
.notices {
  width: 100%;
  max-width: 1146px;
  margin: 0 auto;
  padding: 72px 24px 80px;
}

.notices__title {
  margin: 0 0 28px;
  font-size: 36px;
  letter-spacing: -0.03em;
}

.notices__tabs {
  display: flex;
  gap: 4px;
  margin-bottom: 16px;
  border-bottom: 1px solid var(--c-line);
}

.notices__tab {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-bottom: -1px;
  padding: 0 14px;
  border-bottom: 2px solid transparent;
  color: var(--c-muted);
  font-size: 17px;
  text-decoration: none;
}

.notices__tab:hover {
  color: var(--c-ink);
}

.notices__tab.is-active {
  border-bottom-color: var(--c-brand);
  color: var(--c-brand);
  font-weight: var(--fw-semibold);
}

.notices__head {
  display: flex;
  justify-content: space-between;
  padding: 16px 34px 16px 36px;
  border-radius: 8px;
  background: #f1f5f8;
  color: var(--c-muted);
  font-size: 16px;
  font-weight: var(--fw-medium);
}

.notices__list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.notices__row {
  border-bottom: 1px solid var(--c-line);
}

.notices__link {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 24px;
  min-height: 80px;
  padding: 14px 34px 14px 36px;
  color: var(--c-ink);
  text-decoration: none;
}

.notices__link:hover .notices__name {
  text-decoration: underline;
}

.notices__name {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  min-width: 0;
  font-size: 20px;
  font-weight: var(--fw-semibold);
  line-height: 1.45;
}

.notices__name--pinned {
  gap: 8px;
}

/* 상태 표시를 제목 첫 줄 높이에 맞춰 세로 가운데 정렬(긴 제목이 여러 줄이어도 첫 줄 기준) */
.notices__mark {
  display: flex;
  flex-shrink: 0;
  align-items: center;
  height: 1.45em;
}

.notices__text {
  min-width: 0;
  overflow-wrap: anywhere;
  word-break: keep-all;
}

.notices__date {
  flex-shrink: 0;
  color: var(--c-muted);
  font-size: 18px;
  white-space: nowrap;
}

.notices__state {
  margin: 0;
  padding: 48px 36px;
  color: var(--c-muted);
}

.notices__more {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  margin-top: 24px;
}

.notices__more-error {
  margin: 0;
  color: var(--c-warn);
}

@media (max-width: 1150px) {
  .notices {
    padding: 40px 24px 64px;
  }
}

@media (max-width: 760px) {
  .notices {
    padding: 24px 16px 48px;
  }

  .notices__title {
    margin-bottom: 18px;
    font-size: 26px;
  }

  .notices__tab {
    padding: 0 10px;
    font-size: 15px;
  }

  .notices__head {
    display: none;
  }

  .notices__link {
    flex-direction: column;
    align-items: flex-start;
    gap: 4px;
    min-height: 0;
    padding: 16px 4px;
  }

  .notices__name {
    font-size: 16px;
  }

  /* 모바일: 점검 상태(아이콘+문구)는 제목 위 한 줄, 고정 압정은 제목 왼쪽 그대로 */
  .notices__name--maintenance {
    flex-direction: column;
    gap: 2px;
  }

  .notices__name--maintenance .notices__mark {
    height: auto;
  }

  .notices__date {
    font-size: 14px;
    white-space: normal;
  }

  .notices__state {
    padding: 32px 4px;
  }
}
</style>
