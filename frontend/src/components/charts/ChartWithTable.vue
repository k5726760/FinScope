<script setup lang="ts">
// 차트와 같은 값의 표를 한 자리에서 바꿔 보여 준다. 차트를 그릴 수 없으면 표만 보여 준다.
import { nextTick, ref } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import { CHART_TEXT as T } from './chartText'

export interface ChartTableRow {
  key: string
  name: string
  value: string
  negative?: boolean
  /** 열이 3개일 때 마지막 열 */
  second?: { value: string; negative?: boolean }
  /** 이름 아래에 붙이는 짧은 안내 */
  notes?: readonly string[]
}

withDefaults(
  defineProps<{
    /** 표 제목. 전환 버튼 이름 앞에도 화면 읽기 프로그램용으로 붙인다 */
    caption: string
    columns: readonly [string, string] | readonly [string, string, string]
    rows: readonly ChartTableRow[]
    /** 차트를 그릴 수 없음 */
    failed: boolean
    /** 행이 많은 표: 안쪽에서 스크롤하고 제목 행을 고정한다 */
    scroll?: boolean
  }>(),
  { scroll: false },
)

const table = ref(false)
const button = ref<InstanceType<typeof BaseButton> | null>(null)

async function toggle(): Promise<void> {
  table.value = !table.value
  await nextTick()
  // 표와 차트의 높이가 달라 누른 버튼이 하단 메뉴 뒤로 밀리지 않게 한다.
  const el = button.value?.$el as HTMLElement | undefined
  el?.scrollIntoView?.({ block: 'nearest' })
}
</script>

<template>
  <div class="chart-table">
    <div
      v-if="table || failed"
      class="chart-table__frame"
      :class="{ 'chart-table__frame--scroll': scroll }"
      :tabindex="scroll ? 0 : undefined"
      :role="scroll ? 'region' : undefined"
      :aria-label="scroll ? caption : undefined"
    >
      <table class="chart-table__table" :class="{ 'chart-table__table--wide': columns.length === 3 }">
        <caption class="visually-hidden">{{ caption }}</caption>
        <thead>
          <tr>
            <th v-for="c in columns" :key="c" scope="col">{{ c }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="r in rows" :key="r.key">
            <th scope="row">{{ r.name }}<span v-for="n in r.notes" :key="n" class="chart-table__note">{{ n }}</span></th>
            <td class="num" :class="{ 'chart-table__negative': r.negative }">{{ r.value }}</td>
            <td v-if="r.second" class="num" :class="{ 'chart-table__negative': r.second.negative }">{{ r.second.value }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else class="chart-table__chart"><slot /></div>
    <BaseButton v-if="!failed" ref="button" class="chart-table__toggle" variant="link" @click="toggle">
      <span class="visually-hidden">{{ caption }}&nbsp;</span>{{ table ? T.toChart : T.toTable }}
    </BaseButton>
  </div>
</template>

<style scoped>
.chart-table {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.chart-table__chart {
  min-width: 0;
  height: var(--chart-height, 240px);
}

.chart-table__frame {
  min-width: 0;
}

.chart-table__frame--scroll {
  max-height: 420px;
  overflow: auto;
  scroll-margin: 84px 0 100px;
}

/* 스크롤해도 어느 열인지 보이게 제목 행을 고정한다. */
.chart-table__frame--scroll thead th {
  position: sticky;
  top: 0;
  background: var(--c-surface);
}

.chart-table__frame--scroll td,
.chart-table__frame--scroll thead th:last-child {
  padding-right: 8px;
}

.chart-table__table--wide th:nth-child(n + 2) {
  text-align: right;
}

.chart-table__table--wide td + td {
  padding-left: 12px;
}

.chart-table__note {
  display: block;
  color: var(--c-danger);
  white-space: normal;
}

.chart-table__table {
  width: 100%;
  border-collapse: collapse;
  font-size: var(--fs-sm);
  line-height: 1.4;
}

.chart-table__table th,
.chart-table__table td {
  padding: 4.5px 0;
  border-bottom: 1px solid var(--c-line);
}

.chart-table__table th {
  padding-right: 12px;
  color: var(--c-muted);
  font-weight: var(--fw-regular);
  text-align: left;
  white-space: nowrap;
}

.chart-table__table tbody th {
  color: var(--c-body);
}

.chart-table__table td,
.chart-table__table thead th:last-child {
  padding-right: 0;
  text-align: right;
}

.chart-table__table td {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
}

.chart-table__table .chart-table__negative {
  color: var(--c-danger);
}

.chart-table__toggle {
  justify-self: end;
  scroll-margin: 84px 0 100px;
}

@media (max-width: 760px) {
  .chart-table__chart {
    height: var(--chart-height, 200px);
  }
}
</style>
