<script setup lang="ts" generic="T">
// 관리자 목록 표. 모바일(≤760px)에서는 줄마다 항목 이름과 값을 쌓는다. display를 바꿔도 표로 읽히도록 역할을 명시한다.
defineProps<{
  label: string
  /** main: 모바일에서 항목 이름 없이 맨 위에 크게 보이는 칸 */
  columns: readonly { key: string; label: string; width?: string; main?: boolean }[]
  items: readonly T[]
  itemKey: (item: T) => string | number
}>()
</script>

<template>
  <table class="table" role="table" :aria-label="label">
    <thead role="rowgroup">
      <tr role="row">
        <th v-for="c in columns" :key="c.key" role="columnheader" scope="col" :style="c.width ? { width: c.width } : undefined">{{ c.label }}</th>
      </tr>
    </thead>
    <tbody role="rowgroup">
      <tr v-for="item in items" :key="itemKey(item)" role="row">
        <td v-for="c in columns" :key="c.key" role="cell" :data-label="c.label" :class="{ main: c.main }">
          <div class="cell"><slot :name="c.key" :item="item" /></div>
        </td>
      </tr>
    </tbody>
  </table>
</template>

<style scoped>
.table {
  width: 100%;
  border-collapse: collapse;
  table-layout: fixed;
}

.table th {
  padding: 13px 14px;
  background: #f1f5f8;
  color: var(--c-muted);
  font-weight: var(--fw-medium);
  text-align: left;
}

.table th:first-child {
  border-radius: 8px 0 0 8px;
}

.table th:last-child {
  border-radius: 0 8px 8px 0;
}

.table td {
  padding: 14px;
  border-bottom: 1px solid var(--c-line);
  color: var(--c-ink);
  overflow-wrap: anywhere;
}

.cell {
  min-width: 0;
}

/* 사이드바가 있는 태블릿 폭에서는 칸이 좁아 날짜·상태가 글자 중간에서 나뉜다. 모바일처럼 목록으로 보인다. */
@media (max-width: 1023px) {
  .table,
  .table tbody,
  .table tr,
  .table td {
    display: block;
  }

  .table thead {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip: rect(0 0 0 0);
  }

  .table tr {
    padding: 12px 0;
    border-bottom: 1px solid var(--c-line);
  }

  .table td {
    display: grid;
    grid-template-columns: 92px minmax(0, 1fr);
    gap: 12px;
    align-items: baseline;
    padding: 4px;
    border: 0;
  }

  .table td::before {
    content: attr(data-label);
    color: var(--c-muted);
  }

  .table td.main {
    display: block;
    font-size: 1rem;
  }

  .table td.main::before {
    content: none;
  }
}
</style>
