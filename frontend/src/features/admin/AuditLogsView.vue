<script setup lang="ts">
// 관리 기록(GET /admin/audit-logs, 최신순). 필터가 없는 API라 화면에도 두지 않는다.
import { fetchAuditLogs } from '@/api/endpoints/admin'
import { useCursorList } from '@/composables/useCursorList'
import { formatKstDateTime } from '@/utils/format'
import AdminTable from './AdminTable.vue'
import CursorListFrame from './CursorListFrame.vue'
import { actionLabel, actorLabel, changedLabel, targetLabel } from './audit'
import { ADMIN_TEXT as T } from './texts'

const list = useCursorList(fetchAuditLogs)
const { items } = list
void list.load()

const COLUMNS = [
  { key: 'action', label: T.auditDetail, main: true },
  { key: 'target', label: T.auditTarget, width: '19%' },
  { key: 'actor', label: T.auditActor, width: '19%' },
  { key: 'at', label: T.auditAt, width: '18%' },
] as const
</script>

<template>
  <div class="page">
    <CursorListFrame :list="list" :empty="items.length === 0" :failed-text="T.auditFailed" :empty-text="T.auditEmpty">
      <AdminTable label="관리 기록" :columns="COLUMNS" :items="items" :item-key="(a) => a.id">
        <template #action="{ item }">
          <p class="strong">{{ actionLabel(item) }}</p>
          <p v-if="changedLabel(item)" class="sub">{{ changedLabel(item) }}</p>
        </template>
        <template #target="{ item }"><span class="num">{{ targetLabel(item) }}</span></template>
        <template #actor="{ item }"><span class="num">{{ actorLabel(item) }}</span></template>
        <template #at="{ item }"><time class="num sub" :datetime="item.createdAt">{{ formatKstDateTime(item.createdAt) }}</time></template>
      </AdminTable>
    </CursorListFrame>
  </div>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.strong {
  font-weight: var(--fw-semibold);
}
</style>
