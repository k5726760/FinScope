<script setup lang="ts">
// 라벨·도움말·오류를 입력란에 연결한다(aria-describedby, aria-invalid). 오류 문구는 서버 errors[] 또는 화면 검증에서 받는다.
import { computed, useId } from 'vue'

const props = withDefaults(
  defineProps<{
    label: string
    type?: 'text' | 'email' | 'password' | 'number' | 'date' | 'search'
    help?: string | null
    error?: string | null
    required?: boolean
    autocomplete?: string
    inputmode?: 'text' | 'numeric' | 'decimal' | 'email' | 'search'
  }>(),
  { type: 'text', help: null, error: null, required: false, autocomplete: 'off', inputmode: undefined },
)

const model = defineModel<string>({ default: '' })
const id = useId()
const helpId = `${id}-help`
const errorId = `${id}-error`
const describedBy = computed(() =>
  [props.help ? helpId : null, props.error ? errorId : null].filter(Boolean).join(' ') || undefined,
)
</script>

<template>
  <div class="text-field">
    <label class="text-field__label" :for="id">
      {{ label }}<span v-if="required" class="text-field__required" aria-hidden="true"> *</span>
    </label>
    <input
      :id="id"
      v-model="model"
      class="text-field__input"
      :class="{ 'text-field__input--error': !!error }"
      :type="type"
      :required="required"
      :autocomplete="autocomplete"
      :inputmode="inputmode"
      :aria-invalid="error ? 'true' : undefined"
      :aria-describedby="describedBy"
    />
    <p v-if="help" :id="helpId" class="text-field__help">{{ help }}</p>
    <p v-if="error" :id="errorId" class="text-field__error">{{ error }}</p>
  </div>
</template>

<style scoped>
.text-field {
  display: grid;
  gap: 6px;
  min-width: 0;
}

.text-field__label {
  color: var(--c-ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.text-field__required {
  color: var(--c-danger);
}

.text-field__input {
  width: 100%;
  min-height: var(--touch-min);
  padding: 10px 12px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-ink);
}

.text-field__input:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 1px;
}

.text-field__input--error {
  border-color: var(--c-danger);
}

.text-field__help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.text-field__error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
}
</style>
