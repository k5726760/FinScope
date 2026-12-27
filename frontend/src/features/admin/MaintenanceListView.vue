<script setup lang="ts">
// 점검 일정 목록(GET /admin/maintenance-windows). 안내용이며 실제 점검을 켜거나 끄지 않는다.
import { RouterLink } from 'vue-router'
import { fetchMaintenanceWindows } from '@/api/endpoints/admin'
import { useCursorList } from '@/composables/useCursorList'
import { formatKstDate } from '@/utils/format'
import AdminTable from './AdminTable.vue'
import CursorListFrame from './CursorListFrame.vue'
import { windowPeriod } from './input'
import { ADMIN_TEXT as T } from './texts'

const list = useCursorList(fetchMaintenanceWindows)
const { items } = list
void list.load()

const COLUMNS = [
  { key: 'title', label: T.title, main: true },
  { key: 'status', label: T.status, width: '12%' },
  { key: 'period', label: T.windowPeriod, width: '30%' },
  { key: 'updatedAt', label: T.updatedAt, width: '124px' },
] as const
</script>

<template>
  <div class="page">
    <div class="bar">
      <div>
        <p class="bar__text">{{ T.windowNote }}</p>
        <RouterLink to="/admin/service-mode" class="link">{{ T.modeLink }}</RouterLink>
      </div>
      <RouterLink to="/admin/maintenance/new" class="go">{{ T.windowCreate }}</RouterLink>
    </div>
    <CursorListFrame :list="list" :empty="items.length === 0" :failed-text="T.windowsFailed" :empty-text="T.windowsEmpty">
      <AdminTable label="점검 일정 목록" :columns="COLUMNS" :items="items" :item-key="(w) => w.id">
        <template #title="{ item }"><RouterLink :to="`/admin/maintenance/${item.id}`" class="name">{{ item.title }}</RouterLink></template>
        <template #status="{ item }"><span :class="{ sub: item.status === 'CANCELLED' }">{{ item.status === 'SCHEDULED' ? T.scheduled : T.cancelled }}</span></template>
        <template #period="{ item }"><span class="num">{{ windowPeriod(item) }}</span></template>
        <template #updatedAt="{ item }"><time class="num sub" :datetime="item.updatedAt">{{ formatKstDate(item.updatedAt) }}</time></template>
      </AdminTable>
    </CursorListFrame>
  </div>
</template>

<style scoped src="./admin.css"></style>
