<script setup lang="ts">
// 전망 요약(D1): 상태 문장, 월중·월말 차이 설명, 상태별 값, 장기 예상 월 지출, 품질 안내. 예상 증가액·증가율은 만들지 않는다(명세 §6.4).
import { computed } from 'vue'
import type { RunwayResponse } from '@/api/types'
import HomeCard from '@/features/home/HomeCard.vue'
import QualityNote from '@/features/home/QualityNote.vue'
import { NO_NOTES, qualityNotes } from '@/features/home/display'
import { HOME_TEXT as H, outlookSentence } from '@/features/home/texts'
import { formatWon } from '@/utils/format'
import OutlookFacts from './OutlookFacts.vue'
import { midMonthNote, outlookRows } from './outlook'
import { BALANCE_TEXT as T } from './texts'

const props = defineProps<{ runway: RunwayResponse | null }>()

const rows = computed(() => (props.runway ? [...outlookRows(props.runway), { label: T.longTermExpense, value: formatWon(props.runway.longTermMonthlyExpense) }] : []))
const notes = computed(() => (props.runway ? qualityNotes(props.runway.forecast) : NO_NOTES))
</script>

<template>
  <HomeCard id="balance-summary" :title="T.summary" :state="runway ? 'ready' : 'loading'">
    <template v-if="runway">
      <OutlookFacts :sentence="outlookSentence(runway)" :note="midMonthNote(runway)" :rows="rows" />
      <p class="summary__help">{{ H.longTermExpenseHelp }}</p>
      <QualityNote :notes="notes" />
    </template>
    <div v-else class="home-card__state summary__loading"><p class="home-card__loading">{{ H.loading }}</p></div>
  </HomeCard>
</template>

<style scoped>
.summary__help {
  margin-top: 10px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
  word-break: keep-all;
}

.summary__loading {
  min-height: 210px;
}
</style>
