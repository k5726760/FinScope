<script setup lang="ts">
// 공지 관리 목록(GET /admin/notices). 공개 기간이 지났는지는 브라우저 시계로 추정하지 않고 기간을 그대로 보여 준다.
import { RouterLink } from 'vue-router'
import { fetchAdminNotices } from '@/api/endpoints/admin'
import { useCursorList } from '@/composables/useCursorList'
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
        <template #title="{ item }"><RouterLink :to="`/admin/notices/${item.id}`" class="name">{{ item.title }}</RouterLink></template>
        <template #status="{ item }">{{ item.status === 'DRAFT' ? T.draft : T.published }}{{ item.pinned ? ` · ${T.pinned}` : '' }}</template>
        <template #period="{ item }"><span class="num sub">{{ noticePeriod(item) }}</span></template>
        <template #updatedAt="{ item }"><time class="num sub" :datetime="item.updatedAt">{{ formatKstDate(item.updatedAt) }}</time></template>
      </AdminTable>
    </CursorListFrame>
  </div>
</template>

<style scoped src="./admin.css"></style>
