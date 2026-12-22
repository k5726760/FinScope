<script setup lang="ts">
// 금액 입력란: 화면에는 천 단위 쉼표(표시값), 부모에는 숫자만 남긴 문자열(보낼 값). 모바일 숫자 키패드(inputmode=numeric).
// 쉼표를 넣거나 지울 때 커서는 "커서 앞 숫자 개수"를 유지한다. 쉼표 바로 뒤에서 Backspace(앞에서 Delete)는 쉼표 너머의 숫자를 지운다.
// 소수점·음수·12자리 초과는 값을 바꾸지 않고 거부하고 reject로 알린다(자르거나 반올림하지 않는다).
import { computed, ref, useId } from 'vue'
import { caretAfterDigits, digitsBefore, groupDigits, parseMoneyInput } from './moneyInput'
import { FINANCE_TEXT } from './texts'

const props = withDefaults(
  defineProps<{
    label: string
    help?: string | null
    error?: string | null
    required?: boolean
    name?: string
  }>(),
  { help: null, error: null, required: false, name: undefined },
)

const emit = defineEmits<{ reject: [reason: 'format' | 'range'] }>()
const model = defineModel<string>({ default: '' })

const id = useId()
const helpId = `${id}-help`
const errorId = `${id}-error`
const describedBy = computed(() => [props.help ? helpId : null, props.error ? errorId : null].filter(Boolean).join(' ') || undefined)
const display = computed(() => groupDigits(model.value))
const input = ref<HTMLInputElement | null>(null)

function commit(el: HTMLInputElement, digits: string, digitCount: number): void {
  const formatted = groupDigits(digits)
  el.value = formatted
  const pos = caretAfterDigits(formatted, Math.max(0, Math.min(digitCount, digits.length)))
  if (document.activeElement === el) el.setSelectionRange(pos, pos)
  model.value = digits
}

function onInput(e: Event): void {
  const el = e.target as HTMLInputElement
  const raw = el.value
  const caret = el.selectionStart ?? raw.length
  const parsed = parseMoneyInput(raw)
  if (!parsed.ok) {
    // 거부: 이전 표시값으로 되돌리고 커서는 들어온 글자만큼 뒤로.
    const prev = display.value
    const back = Math.max(0, caret - Math.max(0, raw.length - prev.length))
    el.value = prev
    if (document.activeElement === el) el.setSelectionRange(back, back)
    emit('reject', parsed.reason)
    return
  }
  const cleaned = raw.replace(/[,\s원]/g, '')
  const droppedZeros = cleaned.length - parsed.digits.length
  commit(el, parsed.digits, digitsBefore(raw, caret) - droppedZeros)
}

function onKeydown(e: KeyboardEvent): void {
  const el = e.target as HTMLInputElement
  const start = el.selectionStart
  const end = el.selectionEnd
  if (start === null || end === null || start !== end) return
  const text = el.value
  if (e.key === 'Backspace' && start > 0 && text[start - 1] === ',') {
    e.preventDefault()
    const n = digitsBefore(text, start)
    if (n === 0) return
    const digits = model.value.slice(0, n - 1) + model.value.slice(n)
    const parsed = parseMoneyInput(digits)
    if (parsed.ok) commit(el, parsed.digits, n - 1 - (digits.length - parsed.digits.length))
  } else if (e.key === 'Delete' && start < text.length && text[start] === ',') {
    e.preventDefault()
    const n = digitsBefore(text, start)
    const digits = model.value.slice(0, n) + model.value.slice(n + 1)
    const parsed = parseMoneyInput(digits)
    if (parsed.ok) commit(el, parsed.digits, n - (digits.length - parsed.digits.length))
  }
}

function focus(): void {
  input.value?.focus()
}
defineExpose({ focus })
</script>

<template>
  <div class="money-field">
    <label class="money-field__label" :for="id">{{ label }}<span class="visually-hidden"> ({{ FINANCE_TEXT.won }})</span></label>
    <div class="money-field__control">
      <input
        :id="id"
        ref="input"
        class="money-field__input num"
        :class="{ 'money-field__input--error': !!error }"
        type="text"
        inputmode="numeric"
        autocomplete="off"
        spellcheck="false"
        :name="name"
        :value="display"
        :aria-required="required ? 'true' : undefined"
        :aria-invalid="error ? 'true' : undefined"
        :aria-describedby="describedBy"
        @input="onInput"
        @keydown="onKeydown"
      />
      <span class="money-field__unit" aria-hidden="true">{{ FINANCE_TEXT.won }}</span>
    </div>
    <p v-if="help" :id="helpId" class="money-field__help">{{ help }}</p>
    <p v-if="error" :id="errorId" class="money-field__error">{{ error }}</p>
  </div>
</template>

<style scoped>
.money-field {
  display: grid;
  gap: 6px;
  min-width: 0;
  align-content: start;
}

.money-field__label {
  color: var(--c-ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.money-field__control {
  position: relative;
  min-width: 0;
}

.money-field__input {
  width: 100%;
  min-height: var(--touch-min);
  padding: 10px 44px 10px 14px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-ink);
  font-size: var(--fs-md);
}

.money-field__input:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 1px;
}

.money-field__input--error {
  border-color: var(--c-danger);
}

.money-field__input:disabled {
  background: var(--c-side);
  color: var(--c-muted);
}

.money-field__unit {
  position: absolute;
  top: 50%;
  right: 16px;
  transform: translateY(-50%);
  color: var(--c-muted);
  font-size: var(--fs-sm);
  pointer-events: none;
}

.money-field__help,
.money-field__error {
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.money-field__help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.money-field__error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
}
</style>
