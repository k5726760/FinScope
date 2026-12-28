<script setup lang="ts">
// 라벨·도움말·오류를 입력란에 연결한다(aria-describedby, aria-invalid). 오류 문구는 서버 errors[] 또는 화면 검증에서 받는다.
// revealable(비밀번호 전용): 입력란 안 오른쪽에 [보기]/[숨기기] 버튼. 접근 가능한 이름은 "비밀번호 보기"처럼 보이는 글자를 포함한다.
import { computed, ref, useId } from 'vue'

const props = withDefaults(
  defineProps<{
    label: string
    type?: 'text' | 'email' | 'password' | 'number' | 'date' | 'search'
    help?: string | null
    error?: string | null
    required?: boolean
    autocomplete?: string
    inputmode?: 'text' | 'numeric' | 'decimal' | 'email' | 'search'
    revealable?: boolean
    revealText?: string
    concealText?: string
    name?: string
    disabled?: boolean
  }>(),
  {
    type: 'text',
    help: null,
    error: null,
    required: false,
    autocomplete: 'off',
    inputmode: undefined,
    revealable: false,
    revealText: '보기',
    concealText: '숨기기',
    name: undefined,
    disabled: false,
  },
)

const model = defineModel<string>({ default: '' })
const id = useId()
const helpId = `${id}-help`
const errorId = `${id}-error`
const describedBy = computed(() =>
  [props.help ? helpId : null, props.error ? errorId : null].filter(Boolean).join(' ') || undefined,
)
const revealed = ref(false)
const canReveal = computed(() => props.revealable && props.type === 'password')
const inputType = computed(() => (canReveal.value && revealed.value ? 'text' : props.type))
const toggleName = computed(() => `${props.label.replace(/\s*\(.*\)$/, '')} ${revealed.value ? props.concealText : props.revealText}`)

const input = ref<HTMLInputElement | null>(null)
function focus(): void {
  input.value?.focus()
}
defineExpose({ focus })
</script>

<template>
  <div class="text-field">
    <label class="text-field__label" :for="id">
      {{ label }}<span v-if="required" class="text-field__required" aria-hidden="true"> *</span>
    </label>
    <div class="text-field__control" :class="{ 'text-field__control--reveal': canReveal }">
      <input
        :id="id"
        ref="input"
        v-model="model"
        class="text-field__input"
        :class="{ 'text-field__input--error': !!error }"
        :type="inputType"
        :name="name"
        :required="required"
        :disabled="disabled"
        :autocomplete="autocomplete"
        :inputmode="inputmode"
        :spellcheck="type === 'password' || type === 'email' ? false : undefined"
        :autocapitalize="type === 'password' || type === 'email' ? 'off' : undefined"
        :aria-invalid="error ? 'true' : undefined"
        :aria-describedby="describedBy"
      />
      <button
        v-if="canReveal"
        type="button"
        class="text-field__reveal"
        :aria-label="toggleName"
        :aria-controls="id"
        :disabled="disabled"
        @click="revealed = !revealed"
      >
        {{ revealed ? concealText : revealText }}
      </button>
    </div>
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

.text-field__control {
  position: relative;
  min-width: 0;
}

.text-field__input {
  width: 100%;
  min-height: var(--touch-min);
  padding: 10px 12px;
  border: 1px solid var(--c-field);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-ink);
}

.text-field__control--reveal .text-field__input {
  padding-right: 80px;
}

/* [보기] 버튼이 있으면 Edge가 자체로 그리는 비밀번호 보기 버튼을 숨긴다(같은 기능이 두 번 보이지 않게). */
.text-field__control--reveal .text-field__input::-ms-reveal {
  display: none;
}

.text-field__input:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 1px;
}

.text-field__input--error {
  border-color: var(--c-danger);
}

.text-field__input:disabled {
  background: var(--c-side);
  color: var(--c-muted);
}

.text-field__reveal {
  position: absolute;
  top: 0;
  right: 0;
  bottom: 0;
  min-width: var(--touch-min);
  padding: 0 14px;
  border: 0;
  border-radius: var(--radius-control);
  background: none;
  color: var(--c-muted);
  font-size: var(--fs-sm);
  cursor: pointer;
}

.text-field__reveal:hover {
  color: var(--c-ink);
}

.text-field__reveal:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 0;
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
