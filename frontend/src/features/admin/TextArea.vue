<script setup lang="ts">
// 관리자 전용 여러 줄 입력. 글자 수는 서버와 같은 기준(코드 포인트)으로 센다.
import { computed, useId } from 'vue'
import { charCount } from './input'
import { ADMIN_TEXT as T } from './texts'

const props = withDefaults(defineProps<{ label: string; max: number; rows?: number; help?: string | null; error?: string | null; required?: boolean; disabled?: boolean }>(), {
  rows: 10,
  help: null,
  error: null,
})
const model = defineModel<string>({ required: true })
const id = useId()
const describedBy = computed(() => [props.help ? `${id}-help` : null, `${id}-count`, props.error ? `${id}-error` : null].filter(Boolean).join(' '))
/** Tab으로 들어오면 브라우저는 글자 커서가 있는 줄까지만 스크롤한다. 낮은 창에서 입력란 아래쪽이 창 밖이나 하단 메뉴 뒤에 남지 않게 전체를 보인다. */
function reveal(e: KeyboardEvent): void {
  if (e.target instanceof HTMLElement) e.target.scrollIntoView({ block: 'nearest' })
}

const count = computed(() => charCount(model.value))
</script>

<template>
  <div class="field">
    <label class="field__label" :for="id">{{ label }}<span v-if="required" class="field__required" aria-hidden="true"> *</span></label>
    <textarea :id="id" v-model="model" class="field__input" :class="{ 'field__input--error': !!error }" :rows="rows" :required="required" :disabled="disabled" :aria-invalid="error ? 'true' : undefined" :aria-describedby="describedBy" @keyup.tab="reveal" />
    <div class="field__foot">
      <p v-if="help" :id="`${id}-help`" class="field__help">{{ help }}</p>
      <p :id="`${id}-count`" class="field__help field__count num" :class="{ 'field__count--over': count > max }">{{ T.count(count, max) }}</p>
    </div>
    <p v-if="error" :id="`${id}-error`" class="field__error">{{ error }}</p>
  </div>
</template>

<style scoped src="./field.css"></style>
