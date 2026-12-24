<script setup lang="ts">
// 전망 문장과 상태별 값. 잔액 전망의 요약 카드와 소득 변화 분석의 결과가 함께 쓴다.
import type { OutlookRow } from './outlook'

defineProps<{ sentence: string; note: string | null; rows: readonly OutlookRow[] }>()
</script>

<template>
  <div class="facts">
    <p class="facts__sentence">{{ sentence }}</p>
    <p v-if="note" class="facts__note">{{ note }}</p>
    <dl class="facts__rows">
      <div v-for="r in rows" :key="r.label" class="facts__row">
        <dt>{{ r.label }}</dt>
        <dd class="num" :class="{ 'facts__negative': r.negative }">{{ r.value }}</dd>
      </div>
    </dl>
  </div>
</template>

<style scoped>
.facts {
  display: grid;
  gap: 12px;
  min-width: 0;
  word-break: keep-all;
}

.facts__sentence {
  color: var(--c-ink);
  font-size: 16px;
  font-weight: var(--fw-medium);
  text-wrap: pretty;
}

.facts__note {
  padding: 12px 14px;
  border-radius: 8px;
  background: var(--c-side);
  color: var(--c-body);
  font-size: var(--fs-sm);
  text-wrap: pretty;
}

.facts__rows {
  margin: 0;
}

.facts__row {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 2px 16px;
  padding: 13px 0;
  border-bottom: 1px solid var(--c-line);
}

.facts__row dt {
  color: var(--c-muted);
  font-size: 15px;
}

.facts__row dd {
  min-width: 0;
  margin: 0 0 0 auto;
  color: var(--c-ink);
  font-size: 17px;
  font-weight: var(--fw-semibold);
  text-align: right;
  overflow-wrap: anywhere;
}

.facts__row .facts__negative {
  color: var(--c-danger);
}

@media (max-width: 760px) {
  .facts__sentence {
    font-size: 15px;
  }

  .facts__row {
    padding: 11px 0;
  }

  .facts__row dd {
    font-size: 16px;
  }
}
</style>
