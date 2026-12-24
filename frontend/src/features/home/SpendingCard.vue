<script setup lang="ts">
// 홈 소비 분석 카드: 이번 달 기간·총 지출과 서버 순서 상위 5개 카테고리(P7-6 계획 D6). 비율은 서버 문자열 그대로 보여 준다.
import { computed } from 'vue'
import type { SpendingOverview } from '@/api/types'
import type { Outcome } from '@/composables/analysisOutcome'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { rangeLabel } from '@/features/transactions/period'
import { formatWon } from '@/utils/format'
import CardFailure from './CardFailure.vue'
import HomeCard from './HomeCard.vue'
import QualityNote from './QualityNote.vue'
import { HOME_CATEGORY_COUNT, fitRatio, type Failable, type QualityNotes } from './display'
import { HOME_TEXT as T } from './texts'

const props = defineProps<{ outcome: Outcome; spending: SpendingOverview | null; provisional: boolean; notes: QualityNotes; failure: Failable | null }>()
defineEmits<{ retry: [] }>()

const top = computed(() => props.spending?.categories.slice(0, HOME_CATEGORY_COUNT) ?? [])
/** 막대 폭에만 쓴다. */
const barWidth = (share: string) => `${Math.min(100, Math.max(0, Number(share) || 0))}%`
</script>

<template>
  <HomeCard id="home-spending" :title="T.spending" :state="outcome" to="/spending" :link-text="T.detail">
    <div v-if="outcome === 'ready' && spending" class="spending">
      <p class="spending__range num">{{ rangeLabel(spending) }}</p>
      <p v-if="top.length === 0" class="home-card__message">{{ T.spendingEmpty }}</p>
      <template v-else>
        <dl class="spending__total">
          <dt>{{ T.spendingTotal }}</dt>
          <dd :style="{ '--fit': fitRatio([formatWon(spending.totalSpent)]) }"><KpiAmount :amount="spending.totalSpent" /></dd>
        </dl>
        <ul class="spending__list">
          <li v-for="c in top" :key="c.category" class="spending__row">
            <span class="spending__name">{{ c.displayName ?? c.category }}</span>
            <span class="spending__track" aria-hidden="true"><span class="spending__fill" :style="{ width: barWidth(c.share) }"></span></span>
            <span class="spending__share num">{{ c.share }}%</span>
          </li>
        </ul>
      </template>
      <p v-if="provisional" class="spending__pending">{{ T.spendingPending }}</p>
      <QualityNote :notes="notes" />
    </div>
    <div v-else class="home-card__state">
      <CardFailure v-if="failure" :title="T.spendingFailed" :source="failure" @retry="$emit('retry')" />
      <p v-else-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ T.loading }}</p>
      <p v-else class="home-card__message">{{ T.spendingFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.spending {
  container: home-spending / inline-size;
  word-break: keep-all;
}

.spending__range {
  margin: -6px 0 14px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.spending__total {
  margin: 0;
}

.spending__total dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.spending__total dd {
  margin: 0;
  font-size: clamp(19px, calc(100cqi / var(--fit)), 24px);
  font-weight: var(--fw-bold);
  line-height: 1.45;
}

/* 이름·막대·비율 열 너비를 모든 행이 함께 쓴다. 이름이 길면 이름 안에서 줄을 바꾼다. */
.spending__list {
  display: grid;
  grid-template-columns: fit-content(45%) minmax(40px, 1fr) max-content;
  gap: 14px 12px;
  margin: 16px 0 0;
  padding: 0;
  list-style: none;
}

.spending__row {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: subgrid;
  align-items: center;
}

.spending__name {
  min-width: 0;
  overflow-wrap: anywhere;
}

.spending__track {
  display: block;
  height: 10px;
  overflow: hidden;
  border-radius: 6px;
  background: #edf1f5;
}

.spending__fill {
  display: block;
  height: 100%;
  border-radius: 6px;
  background: #5b91c7;
}

.spending__share {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  text-align: right;
}

.spending__pending {
  margin-top: 14px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}
</style>
