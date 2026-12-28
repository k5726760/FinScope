<script setup lang="ts">
// 적용 환율 입력란(P7-11C2). 화면에는 천 단위 쉼표를 넣어 보여 주고, 부모에는 사용자가 쓴 글자를 그대로 넘긴다.
// 입력하는 동안에는 쉼표를 빼 두어 숫자만 고치면 되고, 입력을 마치면(포커스가 나가면) 쉼표를 넣는다.
// 올바르지 않은 값(쉼표 위치가 틀린 값 등)은 고치거나 잘라 내지 않고 그대로 두어 오류로 알린다.
import { ref } from 'vue'
import TextField from '@/components/base/TextField.vue'
import { formatRate, parseRate } from './importForm'

defineProps<{ label: string; help: string; error: string | null; disabled: boolean; required: boolean }>()
const emit = defineEmits<{ leave: [] }>()
const model = defineModel<string>({ default: '' })
const editing = ref(false)

function shown(): string {
  if (editing.value) return model.value
  const rate = parseRate(model.value)
  return rate === null ? model.value : formatRate(rate)
}

function onFocus(): void {
  editing.value = true
  const rate = parseRate(model.value)
  if (rate !== null) model.value = rate
}

function onBlur(): void {
  editing.value = false
  emit('leave')
}
</script>

<template>
  <div @focusin="onFocus" @focusout="onBlur">
    <TextField
      :model-value="shown()"
      :label="label"
      :help="help"
      :error="error"
      :disabled="disabled"
      :required="required"
      inputmode="decimal"
      name="exchangeRate"
      @update:model-value="model = $event ?? ''"
    />
    <slot />
  </div>
</template>
