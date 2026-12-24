<script setup lang="ts">
// 분석 품질 안내(P7_FINAL_UI_SPEC §11 #5·#6). 결과는 그대로 보여 주고, 알려야 할 것이 있을 때만 나타난다.
import AppIcon from '@/components/base/AppIcon.vue'
import type { QualityNotes } from './display'
import { HOME_TEXT as T } from './texts'

defineProps<{ notes: QualityNotes }>()
</script>

<template>
  <div v-if="notes.unresolved || notes.oldDate" class="quality">
    <p v-if="notes.unresolved" class="quality__warn"><AppIcon name="alert" class="quality__icon" />{{ T.unresolved }}</p>
    <p v-if="notes.oldDate" class="quality__old">
      <span>{{ T.oldResult }}</span> <span class="num">{{ T.oldResultDetail(notes.oldDate) }}</span>
    </p>
  </div>
</template>

<style scoped>
.quality {
  display: grid;
  gap: 6px;
  margin-top: 14px;
  font-size: var(--fs-sm);
  word-break: keep-all;
}

.quality__warn {
  display: flex;
  gap: 6px;
  align-items: flex-start;
  color: var(--c-warn);
  font-weight: var(--fw-semibold);
}

.quality__icon {
  width: 18px;
  height: 18px;
  margin-top: 2px;
}

.quality__old {
  color: var(--c-muted);
}

/* 두 문장을 문장 단위로 나눈다. */
.quality__old span {
  display: inline-block;
}
</style>
