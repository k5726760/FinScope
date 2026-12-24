<script setup lang="ts">
// 카테고리별 지출: 서버가 준 모든 카테고리를 순서대로. 누르면 같은 기간·지출·카테고리의 거래 내역으로 간다(D1).
import { RouterLink } from 'vue-router'
import type { SpendingOverview } from '@/api/types'
import type { Outcome } from '@/composables/analysisOutcome'
import HomeCard from '@/features/home/HomeCard.vue'
import { HOME_TEXT as H } from '@/features/home/texts'
import { categorySpendingRoute } from '@/features/transactions/filters'
import { formatWon } from '@/utils/format'
import { barWidth, categoryName } from './display'
import { SPENDING_TEXT as T } from './texts'

defineProps<{ outcome: Outcome; spending: SpendingOverview | null }>()
</script>

<template>
  <HomeCard id="spending-categories" :title="T.categories" :state="outcome">
    <div v-if="outcome === 'ready' && spending" class="category">
      <p v-if="spending.categories.length === 0" class="category__empty">{{ T.empty }}</p>
      <ul v-else class="category__list">
        <li v-for="c in spending.categories" :key="c.category">
          <RouterLink :to="categorySpendingRoute(spending.period, c.category)" class="category__row">
            <span class="category__name">{{ categoryName(c) }}</span>
            <span class="category__track" aria-hidden="true"><span :style="{ width: barWidth(c.share) }"></span></span>
            <span class="category__share num">{{ c.share }}%</span>
            <span class="category__count num">{{ T.count(c.count) }}</span>
            <span class="category__amount num">{{ formatWon(c.amount) }}</span>
            <span class="visually-hidden">{{ T.toTransactions }}</span>
            <span class="category__go" aria-hidden="true">›</span>
          </RouterLink>
        </li>
      </ul>
    </div>
    <div v-else class="home-card__state" :class="{ category__loading: outcome === 'loading' || outcome === 'session' }">
      <p v-if="outcome === 'loading' || outcome === 'session'" class="home-card__loading">{{ H.loading }}</p>
      <p v-else class="home-card__message">{{ H.spendingFailed }}</p>
    </div>
  </HomeCard>
</template>

<style scoped>
.category {
  container: spending-category / inline-size;
  word-break: keep-all;
}

.category__empty {
  color: var(--c-muted);
}

.category__list {
  margin: 0 -8px;
  padding: 0;
  list-style: none;
}

.category__list li + li {
  border-top: 1px solid #edf0f4;
}

/* 넓은 칸: 이름 · 막대 · 비율 · 건수 · 금액 한 줄. */
.category__row {
  display: grid;
  grid-template-columns: minmax(84px, 1.1fr) minmax(48px, 1fr) 58px 52px minmax(116px, auto) 10px;
  gap: 4px 12px;
  align-items: center;
  min-height: 48px;
  padding: 8px;
  border-radius: 6px;
  color: var(--c-body);
  text-decoration: none;
  scroll-margin: 84px 0 100px;
}

.category__row:hover {
  background: var(--c-side);
}

.category__name {
  min-width: 0;
  color: var(--c-ink);
  font-weight: var(--fw-medium);
  overflow-wrap: anywhere;
}

.category__track {
  height: 10px;
  overflow: hidden;
  border-radius: 6px;
  background: #edf1f5;
}

.category__track span {
  display: block;
  height: 100%;
  border-radius: 6px;
  background: #5b91c7;
}

.category__share,
.category__count {
  font-size: var(--fs-sm);
  text-align: right;
}

.category__count {
  color: var(--c-muted);
}

.category__amount {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  text-align: right;
  white-space: nowrap;
}

.category__go {
  color: var(--c-muted);
}

/* 좁은 칸: 첫 줄 이름·금액, 둘째 줄 막대·비율·건수. */
@container spending-category (max-width: 520px) {
  .category__row {
    grid-template-columns: minmax(40px, 1fr) auto auto 10px;
    padding: 10px 8px;
  }

  .category__name {
    grid-area: 1 / 1 / 2 / 2;
  }

  .category__amount {
    grid-area: 1 / 2 / 2 / 4;
  }

  .category__go {
    grid-area: 1 / 4 / 3 / 5;
  }

  .category__track {
    grid-area: 2 / 1;
  }

  .category__share {
    grid-area: 2 / 2;
  }

  .category__count {
    grid-area: 2 / 3;
  }
}

.category__loading {
  min-height: 300px;
}
</style>
