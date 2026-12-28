<script setup lang="ts">
// 처리가 끝난 업로드의 결과(API §4.3.1 ②~④). 수치는 서버 값 그대로이며 화면에서 더하거나 빼지 않는다. 제목은 부모가 보여 준다.
import { computed } from 'vue'
import type { ImportDetail } from '@/api/types'
import { formatKstDateTime, formatLocalDate } from '@/utils/format'
import { formatCount, formatRate } from './importForm'
import ImportRowTable from './ImportRowTable.vue'
import ImportText from './ImportText.vue'
import { IMPORT_TEXT as T, rowReasonText, sourceTypeLabel, warningText } from './texts'

const props = defineProps<{ detail: ImportDetail }>()

const failed = computed(() => props.detail.status === 'FAILED')

interface Count {
  label: string
  value: number
  unit: string
  main?: boolean
}

const counts = computed<Count[]>(() => {
  const d = props.detail
  const list: Count[] = []
  if (!failed.value) {
    list.push(
      { label: T.inserted, value: d.insertedCount, unit: '건', main: true },
      { label: T.skipped, value: d.skippedDuplicateCount, unit: '건' },
      { label: T.failedRows, value: d.failedCount, unit: '개' },
    )
  } else if (d.failedCount > 0) {
    list.push({ label: T.errorRows, value: d.failedCount, unit: '개' })
  }
  if (d.totalRows !== null && (!failed.value || d.totalRows > 0)) list.push({ label: T.total, value: d.totalRows, unit: '개' })
  return list
})

const info = computed(() => {
  const d = props.detail
  const from = formatLocalDate(d.periodStart)
  const to = formatLocalDate(d.periodEnd)
  const done = formatKstDateTime(d.completedAt)
  return [
    { label: T.infoFile, value: d.originalFilename },
    { label: T.infoType, value: sourceTypeLabel(d.sourceType) },
    ...(d.exchangeRate !== null ? [{ label: T.infoRate, value: T.infoRateValue(formatRate(d.exchangeRate)) }] : []),
    ...(from && to ? [{ label: T.infoPeriod, value: from === to ? from : `${from} ~ ${to}` }] : []),
    ...(done ? [{ label: T.infoCompleted, value: done }] : []),
  ]
})

const failedRows = computed(() => props.detail.failedRows.map((r) => ({ row: r.row, text: rowReasonText(r.reason) })))
const warnings = computed(() => props.detail.warnings.map((w) => ({ row: w.row, text: warningText(w) })))
const refundUnlinked = computed(() => props.detail.warnings.some((w) => w.type === 'REFUND_UNMATCHED'))
</script>

<template>
  <div class="result">
    <dl v-if="counts.length > 0" class="result__counts" :aria-label="T.countsLabel">
      <div v-for="c in counts" :key="c.label" class="result__count">
        <dt>{{ c.label }}</dt>
        <dd class="num" :class="{ 'result__value--main': c.main }">{{ formatCount(c.value) }}<span class="result__unit">{{ c.unit }}</span></dd>
      </div>
    </dl>

    <dl class="result__info">
      <div v-for="i in info" :key="i.label" class="result__row">
        <dt>{{ i.label }}</dt>
        <dd class="num">{{ i.value }}</dd>
      </div>
    </dl>

    <ImportRowTable
      v-if="detail.failedCount > 0"
      :title="failed ? T.failedRowsTitle(formatCount(detail.failedCount)) : T.partialTitle(formatCount(detail.failedCount))"
      :detail="failed ? null : T.partialDetail"
      :column="T.reasonHeader"
      :rows="failedRows"
      :total="detail.failedCount"
    />
    <ImportRowTable
      v-if="detail.warningCount > 0"
      :title="T.warningTitle(formatCount(detail.warningCount))"
      :detail="T.warningDetail"
      :column="T.warningHeader"
      :rows="warnings"
      :total="detail.warningCount"
    />
    <div v-if="refundUnlinked" class="result__help result__refund">
      <p class="result__help-title">{{ T.refundTitle }}</p>
      <p><ImportText :text="T.refundIntro" /></p>
      <ul>
        <li v-for="rule in T.refundRules" :key="rule">{{ rule }}</li>
      </ul>
      <p><ImportText :text="T.refundUnlinked" /></p>
    </div>
    <p v-if="failedRows.length > 0 || warnings.length > 0" class="result__help"><ImportText :text="T.rowHelp" /></p>
  </div>
</template>

<style scoped>
.result {
  display: grid;
  gap: 24px;
  min-width: 0;
}

.result__counts {
  display: grid;
  grid-auto-flow: column;
  grid-auto-columns: minmax(0, 1fr);
  margin: 0;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-control);
}

.result__count {
  display: grid;
  gap: 4px;
  min-width: 0;
  padding: 16px 14px;
}

.result__count + .result__count {
  border-left: 1px solid var(--c-line);
}

.result__count dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  white-space: nowrap;
}

.result__count dd {
  margin: 0;
  color: var(--c-ink);
  font-size: var(--fs-lg);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
}

.result__count dd.result__value--main {
  font-weight: var(--fw-bold);
}

.result__unit {
  margin-left: 1px;
  font-size: var(--fs-sm);
  font-weight: var(--fw-regular);
}

.result__info {
  display: grid;
  gap: 10px;
  margin: 0;
}

.result__row {
  display: grid;
  grid-template-columns: 104px minmax(0, 1fr);
  gap: 12px;
}

.result__row dt {
  color: var(--c-muted);
}

.result__row dd {
  margin: 0;
  color: var(--c-ink);
  overflow-wrap: anywhere;
}

.result__help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  word-break: keep-all;
}

.result__refund {
  display: grid;
  gap: 6px;
}

.result__refund ul {
  margin: 0;
  padding-left: 18px;
}

.result__help-title {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

@media (max-width: 760px) {
  .result__counts {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    grid-auto-flow: row;
  }

  .result__count {
    padding: 12px 14px;
  }

  .result__count + .result__count {
    border-left: 0;
  }

  .result__count:nth-child(even) {
    border-left: 1px solid var(--c-line);
  }

  .result__count:nth-child(n + 3) {
    border-top: 1px solid var(--c-line);
  }

  .result__row {
    grid-template-columns: 84px minmax(0, 1fr);
  }
}
</style>
