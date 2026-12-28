<script setup lang="ts">
// 업로드 전 확인(P7-11C2). 여기에 보이는 값이 그대로 전송된다. 확인 버튼을 누르기 전에는 아무것도 보내지 않는다.
// 환율이 주의 기준을 벗어나면 [입력한 환율이 맞습니다]를 직접 선택해야 업로드할 수 있다(선택만으로는 전송하지 않는다).
import { computed, ref, useId } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import type { ImportSourceType } from '@/api/types'
import { convertExample, formatRate, rateRange } from './importForm'
import { IMPORT_TEXT as T, SOURCE_LABEL } from './texts'

const props = defineProps<{
  fileName: string
  sourceType: ImportSourceType
  /** 보낼 환율. 환율을 쓰지 않는 유형이면 null */
  rate: string | null
  returnFocus: () => HTMLElement | null | undefined
}>()
const emit = defineEmits<{ close: []; confirm: [] }>()

const uid = useId()
const range = computed(() => (props.rate === null ? 'usual' : rateRange(props.rate)))
const agreed = ref(false)
const missing = ref(false)
const check = ref<HTMLInputElement | null>(null)

function confirm(): void {
  if (range.value !== 'usual' && !agreed.value) {
    missing.value = true
    check.value?.focus()
    return
  }
  emit('confirm')
}
</script>

<template>
  <BaseDialog :title="T.confirmTitle" :return-focus="returnFocus" @close="emit('close')">
    <div class="confirm">
      <dl class="confirm__list">
        <div>
          <dt>{{ T.confirmFile }}</dt>
          <dd>{{ fileName }}</dd>
        </div>
        <div>
          <dt>{{ T.sectionType }}</dt>
          <dd>{{ SOURCE_LABEL[sourceType] }}</dd>
        </div>
        <template v-if="rate !== null">
          <div>
            <dt>{{ T.confirmRate }}</dt>
            <dd class="num">{{ T.rateValue(formatRate(rate)) }}</dd>
          </div>
          <div>
            <dt>{{ T.confirmExample }}</dt>
            <dd class="num">{{ T.exampleValue(convertExample(rate)) }}</dd>
          </div>
        </template>
      </dl>

      <div v-if="range !== 'usual'" class="confirm__warn">
        <p :id="`${uid}-warn`" class="confirm__warn-title">{{ range === 'low' ? T.rateLow : T.rateHigh }}</p>
        <label class="confirm__check">
          <input
            ref="check"
            v-model="agreed"
            type="checkbox"
            :aria-invalid="missing ? 'true' : undefined"
            :aria-describedby="missing ? `${uid}-warn ${uid}-missing` : `${uid}-warn`"
            @change="missing = false"
          />
          <span>{{ T.rateAgree }}</span>
        </label>
        <p v-if="missing" :id="`${uid}-missing`" class="confirm__missing" role="alert">{{ T.rateAgreeMissing }}</p>
      </div>

      <p class="confirm__note">{{ T.confirmLocked }}</p>
    </div>
    <template #footer>
      <BaseButton variant="secondary" @click="emit('close')">{{ T.cancel }}</BaseButton>
      <BaseButton class="confirm__submit" @click="confirm">{{ T.submit }}</BaseButton>
    </template>
  </BaseDialog>
</template>

<style scoped>
.confirm {
  display: grid;
  gap: 16px;
  min-width: 0;
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.confirm__list {
  margin: 0;
}

.confirm__list > div {
  display: grid;
  grid-template-columns: 96px minmax(0, 1fr);
  gap: 12px;
  align-items: baseline;
  padding: 9px 0;
}

.confirm__list dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.confirm__list dd {
  min-width: 0;
  margin: 0;
  color: var(--c-ink);
}

.confirm__warn {
  padding: 14px 16px 6px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.confirm__warn-title {
  color: var(--c-warn);
  font-weight: var(--fw-bold);
}

.confirm__check {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: var(--touch-min);
  color: var(--c-ink);
  cursor: pointer;
}

.confirm__check input {
  flex: none;
  width: 18px;
  height: 18px;
  margin: 0;
  accent-color: var(--c-brand);
}

.confirm__missing {
  padding-bottom: 8px;
  color: var(--c-danger);
  font-size: var(--fs-sm);
}

.confirm__note {
  color: var(--c-body);
  text-wrap: pretty;
}
</style>
