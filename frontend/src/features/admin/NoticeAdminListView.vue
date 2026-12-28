<script setup lang="ts">
// 공지 관리 목록(GET /admin/notices). 공개 기간이 지났는지는 브라우저 시계로 추정하지 않고 기간을 그대로 보여 준다.
import { RouterLink } from 'vue-router'
import { fetchAdminNotices } from '@/api/endpoints/admin'
import { useCursorList } from '@/composables/useCursorList'
import NoticeStatusMark from '@/features/notices/NoticeStatusMark.vue'
import { formatKstDate } from '@/utils/format'
import AdminTable from './AdminTable.vue'
import CursorListFrame from './CursorListFrame.vue'
import { noticePeriod } from './input'
import { ADMIN_TEXT as T } from './texts'

const list = useCursorList(fetchAdminNotices)
const { items } = list
void list.load()

const COLUMNS = [
  { key: 'title', label: T.title, main: true },
  { key: 'status', label: T.status, width: '14%' },
  { key: 'period', label: T.period, width: '25%' },
  { key: 'updatedAt', label: T.updatedAt, width: '124px' },
] as const
</script>

<template>
  <div class="page">
    <div class="bar">
      <p class="bar__text">{{ T.pinHelp }}</p>
      <RouterLink to="/admin/notices/new" class="go">{{ T.noticeCreate }}</RouterLink>
    </div>
    <CursorListFrame :list="list" :empty="items.length === 0" :failed-text="T.noticesFailed" :empty-text="T.noticesEmpty">
      <AdminTable label="공지 목록" :columns="COLUMNS" :items="items" :item-key="(n) => n.id">
        <template #title="{ item }">
          <!-- 상태 열이 "고정"을 글자로 알리므로 아이콘은 스크린리더에서 숨긴다(같은 말을 두 번 읽지 않게). -->
          <span class="title" :class="{ 'title--pinned': item.pinned }"
            ><span v-if="item.pinned" class="title__pin" aria-hidden="true"><NoticeStatusMark status="pinned" /></span
            ><RouterLink :to="`/admin/notices/${item.id}`" class="name">{{ item.title }}</RouterLink></span
          >
        </template>
        <template #status="{ item }">{{ item.status === 'DRAFT' ? T.draft : T.published }}{{ item.pinned ? ` · ${T.pinned}` : '' }}</template>
        <template #period="{ item }"><span class="num sub">{{ noticePeriod(item) }}</span></template>
        <template #updatedAt="{ item }"><time class="num sub" :datetime="item.updatedAt">{{ formatKstDate(item.updatedAt) }}</time></template>
      </AdminTable>
    </CursorListFrame>
  </div>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.title--pinned {
  display: flex;
  align-items: baseline;
  gap: 8px;
}

/* 아이콘을 제목 첫 줄의 가운데에 맞춘다(제목이 여러 줄이어도 첫 줄 기준). 빈 글자가 제목과 같은 기준선을 만든다. */
.title__pin {
  display: inline-flex;
  flex: none;
  align-items: center;
}

.title__pin::before {
  content: '\200b';
}
</style>
