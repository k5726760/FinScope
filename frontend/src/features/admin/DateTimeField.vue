<script setup lang="ts">
// 관리자 전용 날짜·시각 입력(한국 시간). 일부만 입력한 값은 브라우저가 빈 값으로 주므로 따로 알린다(비워 둔 것으로 저장하지 않게).
import { computed, ref, useId, watch } from 'vue'

const props = withDefaults(defineProps<{ label: string; help?: string | null; error?: string | null; required?: boolean; disabled?: boolean }>(), { help: null, error: null })
const model = defineModel<string>({ required: true })
const incomplete = defineModel<boolean>('incomplete', { required: true })
const id = useId()
const input = ref<HTMLInputElement | null>(null)
const describedBy = computed(() => [props.help ? `${id}-help` : null, props.error ? `${id}-error` : null].filter(Boolean).join(' ') || undefined)

function sync(): void {
  if (input.value) incomplete.value = input.value.validity.badInput
}

// 최신 내용으로 바꿀 때 일부만 입력한 값도 지운다.
watch(incomplete, (now) => {
  if (!now && input.value?.validity.badInput) input.value.value = model.value
})
</script>

<template>
  <div class="field">
    <label class="field__label" :for="id">{{ label }}<span v-if="required" class="field__required" aria-hidden="true"> *</span></label>
    <input
      :id="id"
      ref="input"
      v-model="model"
      class="field__input num"
      :class="{ 'field__input--error': !!error }"
      type="datetime-local"
      max="9999-12-31T23:59"
      :required="required"
      :disabled="disabled"
      :aria-invalid="error ? 'true' : undefined"
      :aria-describedby="describedBy"
      @input="sync"
      @blur="sync"
    />
    <p v-if="help" :id="`${id}-help`" class="field__help">{{ help }}</p>
    <p v-if="error" :id="`${id}-error`" class="field__error">{{ error }}</p>
  </div>
</template>

<style scoped src="./field.css"></style>
