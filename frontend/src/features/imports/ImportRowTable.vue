<script setup lang="ts">
// 행별 사유·경고 표(API §4.3.1). 처음 10건만 보이고 나머지는 펼친다. 서버가 100건까지만 주므로 전체 수가 더 많으면 알린다.
import { computed, ref, useId } from 'vue'
import { formatCount } from './importForm'
import ImportText from './ImportText.vue'
import { IMPORT_TEXT as T } from './texts'

const FIRST = 10

const props = defineProps<{
  title: string
  detail: string | null
  /** 내용 열 제목 */
  column: string
  rows: { row: number; text: string }[]
  /** 서버가 센 전체 수(rows보다 클 수 있다) */
  total: number
}>()

const tableId = useId()
const titleId = useId()
const open = ref(false)
const shown = computed(() => (open.value ? props.rows : props.rows.slice(0, FIRST)))
const hidden = computed(() => props.rows.length - FIRST)
</script>

<template>
  <section class="rows" :aria-labelledby="titleId">
    <div class="rows__head">
      <h3 :id="titleId" class="rows__title">{{ title }}</h3>
      <p v-if="detail" class="rows__detail"><ImportText :text="detail" /></p>
    </div>
    <table v-if="rows.length > 0" :id="tableId" class="rows__table" :aria-labelledby="titleId">
      <thead>
        <tr>
          <th scope="col" class="rows__no">{{ T.rowHeader }}</th>
          <th scope="col">{{ column }}</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="(r, i) in shown" :key="i">
          <td class="rows__no num">{{ T.rowValue(formatCount(r.row)) }}</td>
          <td class="rows__text"><ImportText :text="r.text" /></td>
        </tr>
      </tbody>
    </table>
    <button v-if="hidden > 0" type="button" class="rows__toggle" :aria-expanded="open ? 'true' : 'false'" :aria-controls="tableId" @click="open = !open">
      {{ open ? T.showLess : T.showRest(formatCount(hidden)) }}
    </button>
    <p v-if="total > rows.length" class="rows__note"><ImportText :text="T.firstOnly(formatCount(rows.length), formatCount(total))" /></p>
  </section>
</template>

<style scoped>
.rows {
  display: grid;
  gap: 12px;
  min-width: 0;
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.rows__head {
  display: grid;
  gap: 4px;
}

.rows__title {
  color: var(--c-warn);
  font-size: var(--fs-md);
  font-weight: var(--fw-semibold);
}

.rows__detail,
.rows__note {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.rows__table {
  width: 100%;
  border-collapse: collapse;
}

.rows__table th {
  padding: 8px 10px;
  background: var(--c-side);
  color: var(--c-muted);
  font-size: 13px;
  font-weight: var(--fw-regular);
  text-align: left;
}

.rows__table td {
  padding: 11px 10px;
  border-bottom: 1px solid #edf0f4;
  vertical-align: top;
}

.rows__table .rows__no {
  width: 104px;
  white-space: nowrap;
}

.rows__table td.rows__no {
  color: var(--c-body);
  font-weight: var(--fw-semibold);
}

.rows__text {
  color: var(--c-ink);
}

.rows__toggle {
  justify-self: start;
  min-height: var(--touch-min);
  padding: 0 10px;
  border: 0;
  background: none;
  color: var(--c-link);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  cursor: pointer;
}

@media (max-width: 760px) {
  /* 좁은 화면에서는 번호 열을 줄여 사유가 덜 꺾이게 한다. 번호가 길면 열이 저절로 넓어진다. */
  .rows__table th,
  .rows__table td {
    padding-inline: 8px;
  }

  .rows__table .rows__no {
    width: 72px;
  }

  .rows__table td.rows__text {
    padding-right: 0;
  }
}
</style>
