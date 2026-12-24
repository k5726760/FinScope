<script setup lang="ts">
// 홈 최근 거래 카드: 서버가 준 최신 5건. 부호·색·보조 표시는 거래 내역 화면과 같은 규칙을 쓴다.
import type { CategoryItem, TransactionItem } from '@/api/types'
import MoneyText from '@/components/base/MoneyText.vue'
import type { Outcome } from '@/composables/analysisOutcome'
import { amountTone, categoryLabel, rowDate, signedAmount } from '@/features/transactions/display'
import CardFailure from './CardFailure.vue'
import HomeCard from './HomeCard.vue'
import type { Failable } from './display'
import { HOME_TEXT as T } from './texts'

defineProps<{
  outcome: Outcome
  items: readonly TransactionItem[]
  categories: readonly CategoryItem[]
  /** 카테고리 이름을 아직 받는 중이면 코드를 먼저 보여 주지 않는다 */
  categoriesReady: boolean
  failure: Failable | null
}>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <HomeCard id="home-recent" :title="T.recent" :state="outcome" to="/transactions" :link-text="T.recentAll">
    <div v-if="outcome === 'ready'" class="recent">
      <p v-if="items.length === 0" class="home-card__message">{{ T.recentEmpty }}</p>
      <ul v-else class="recent__list">
        <li v-for="t in items" :key="t.id" class="recent__row">
          <span class="recent__date num">{{ rowDate(t.transactedOn) }}</span>
          <span class="recent__cat">{{ categoriesReady ? categoryLabel(t.category, categories) : '' }}</span>
          <span class="recent__name">{{ t.description }}<span v-if="t.entryKind === 'REFUND'" class="recent__tag">취소 거래</span></span>
          <span class="recent__amount"><MoneyText :amount="signedAmount(t).value" :tone="amountTone(t)" :show-plus="signedAmount(t).showPlus" /></span>
        </li>
      </ul>
    </div>
    <div v-else class="home-card__state">
      <CardFailure v-if="failure" :title="T.recentFailed" :source="failure" @retry="$emit('retry')" />
      <p v-else-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ T.loading }}</p>
      <p v-else class="home-card__message">{{ T.recentFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.recent {
  container: home-recent / inline-size;
}

/* 열 너비를 모든 행이 함께 쓴다(거래 내역 표와 같은 방식). */
.recent__list {
  display: grid;
  grid-template-columns: max-content fit-content(132px) minmax(0, 1fr) max-content;
  column-gap: clamp(16px, 3cqi, 28px);
  margin: -6px 0 0;
  padding: 0;
  list-style: none;
}

.recent__row {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: subgrid;
  align-items: center;
  padding: 14px 2px;
  border-bottom: 1px solid #edf0f4;
}

.recent__row:last-child {
  padding-bottom: 4px;
  border-bottom: 0;
}

.recent__date {
  color: var(--c-muted);
}

.recent__cat {
  color: var(--c-body);
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.recent__name {
  min-width: 0;
  color: var(--c-ink);
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.recent__tag {
  display: block;
  color: var(--c-muted);
  font-size: var(--fs-xs);
}

.recent__amount {
  font-weight: 650;
  text-align: right;
}

/* 네 열이 들어가지 않으면 모바일 시안처럼 두 줄로 쌓는다: 거래 내용 | 금액 / 거래일 | 카테고리. */
@container home-recent (max-width: 560px) {
  .recent__list {
    display: block;
  }

  .recent__row {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 2px 12px;
    padding: 12px 0;
  }

  .recent__name {
    grid-row: 1;
    grid-column: 1;
    font-weight: var(--fw-semibold);
  }

  .recent__amount {
    grid-row: 1;
    grid-column: 2;
    align-self: start;
    font-size: 15px;
  }

  .recent__date {
    grid-row: 2;
    grid-column: 1;
    font-size: 13px;
  }

  .recent__cat {
    grid-row: 2;
    grid-column: 2;
    color: var(--c-muted);
    font-size: 13px;
    text-align: right;
  }
}
</style>
