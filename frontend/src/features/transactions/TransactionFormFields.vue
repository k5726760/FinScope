<script setup lang="ts">
// 거래 등록·수정 입력란(확정 시안 거래 등록 모달: 거래일·거래 내용·금액·카테고리 + 계획 C4 거래 유형(필수)·결제 수단(선택)).
// 라벨·도움말·오류를 aria-describedby·aria-invalid로 잇는다. 금액은 P7-4 MoneyInput을 그대로 쓴다(이동·수정하지 않음).
import { computed, nextTick, ref, useId, watch } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import type { CategoryItem } from '@/api/types'
import MoneyInput from '@/features/finance/MoneyInput.vue'
import { TX_EDIT_TEXT as E } from './texts'
import type { TxFieldErrors, TxForm, TxFormField } from './transactionForm'

const props = defineProps<{
  errors: TxFieldErrors
  categories: readonly CategoryItem[]
  categoriesFailed: boolean
  categoriesLoading?: boolean
  today: string
}>()

const emit = defineEmits<{ edited: [field: TxFormField]; amountReject: [reason: 'format' | 'range']; retryCategories: [] }>()
const form = defineModel<TxForm>({ required: true })

const uid = useId()
const ids = {
  date: `${uid}-date`,
  dateError: `${uid}-date-error`,
  type: `${uid}-type`,
  typeError: `${uid}-type-error`,
  description: `${uid}-desc`,
  descriptionHelp: `${uid}-desc-help`,
  descriptionError: `${uid}-desc-error`,
  category: `${uid}-cat`,
  categoryHelp: `${uid}-cat-help`,
  categoryError: `${uid}-cat-error`,
  account: `${uid}-account`,
  accountHelp: `${uid}-account-help`,
  accountError: `${uid}-account-error`,
}

const describe = (...parts: (string | false | null | undefined)[]) => parts.filter(Boolean).join(' ') || undefined

const dateInput = ref<HTMLInputElement | null>(null)
const typeFirst = ref<HTMLInputElement | null>(null)
const descriptionInput = ref<HTMLInputElement | null>(null)
const amountInput = ref<InstanceType<typeof MoneyInput> | null>(null)
const categorySelect = ref<HTMLSelectElement | null>(null)
const accountInput = ref<HTMLInputElement | null>(null)
const categoryFailed = ref<HTMLElement | null>(null)

// A1: 카테고리를 다시 받으면 [다시 시도]가 사라진다. 그 버튼에 포커스가 있었을 때만(그리기 전에 확인) 카테고리 선택으로 옮긴다.
watch(
  () => props.categoriesFailed,
  async (failed) => {
    if (failed || !categoryFailed.value?.contains(document.activeElement)) return
    await nextTick()
    const active = document.activeElement
    if (!active || active === document.body) categorySelect.value?.focus({ preventScroll: true })
  },
)

const categoryOptions = computed(() => props.categories.map((c) => ({ code: c.code, label: c.displayName || c.code })))
/** 서버 목록에 없는 기존 값(수정 시)도 그대로 보여 준다(다른 분류로 바꾸지 않음). */
const orphanCategory = computed(() => (form.value.category !== '' && !props.categories.some((c) => c.code === form.value.category) ? form.value.category : null))

/**
 * 같은 틱에 여러 입력란이 바뀌면(브라우저 자동 완성 등) 부모 값이 다시 내려오기 전이라 form.value가 이전 값이다.
 * 이번 틱에 만든 값을 이어 써서 앞의 변경을 덮어쓰지 않는다.
 */
let pending: TxForm | null = null
function set<K extends keyof TxForm>(key: K, value: TxForm[K]): void {
  if (pending === null) void nextTick(() => (pending = null))
  pending = { ...(pending ?? form.value), [key]: value }
  form.value = pending
  emit('edited', key)
}

/** 오류가 있는 첫 입력란으로 포커스(입력 순서대로). */
function focusField(field: TxFormField): void {
  const map: Record<TxFormField, () => void> = {
    transactedOn: () => dateInput.value?.focus(),
    txType: () => typeFirst.value?.focus(),
    description: () => descriptionInput.value?.focus(),
    amount: () => amountInput.value?.focus(),
    category: () => categorySelect.value?.focus(),
    accountName: () => accountInput.value?.focus(),
  }
  map[field]()
}

defineExpose({ focusField })
</script>

<template>
  <div class="txf">
    <div class="txf__field">
      <label class="txf__label" :for="ids.date">{{ E.fieldDate }}</label>
      <input
        :id="ids.date"
        ref="dateInput"
        class="txf__input num"
        :class="{ 'txf__input--error': !!errors.transactedOn }"
        type="date"
        :max="today"
        required
        :value="form.transactedOn"
        :aria-invalid="errors.transactedOn ? 'true' : undefined"
        :aria-describedby="describe(errors.transactedOn && ids.dateError)"
        @input="set('transactedOn', ($event.target as HTMLInputElement).value)"
      />
      <p v-if="errors.transactedOn" :id="ids.dateError" class="txf__error">{{ errors.transactedOn }}</p>
    </div>

    <fieldset class="txf__field txf__type" :aria-describedby="describe(errors.txType && ids.typeError)">
      <legend class="txf__label">{{ E.fieldType }}</legend>
      <div class="txf__seg">
        <label class="txf__seg-item" :class="{ 'txf__seg-item--on': form.txType === 'EXPENSE' }">
          <input
            ref="typeFirst"
            class="txf__seg-radio"
            type="radio"
            :name="ids.type"
            value="EXPENSE"
            :checked="form.txType === 'EXPENSE'"
            @change="set('txType', 'EXPENSE')"
          />
          <span>{{ E.typeExpense }}</span>
        </label>
        <label class="txf__seg-item" :class="{ 'txf__seg-item--on': form.txType === 'INCOME' }">
          <input class="txf__seg-radio" type="radio" :name="ids.type" value="INCOME" :checked="form.txType === 'INCOME'" @change="set('txType', 'INCOME')" />
          <span>{{ E.typeIncome }}</span>
        </label>
      </div>
      <p v-if="errors.txType" :id="ids.typeError" class="txf__error">{{ errors.txType }}</p>
    </fieldset>

    <div class="txf__field txf__wide">
      <label class="txf__label" :for="ids.description">{{ E.fieldDescription }}</label>
      <input
        :id="ids.description"
        ref="descriptionInput"
        class="txf__input"
        :class="{ 'txf__input--error': !!errors.description }"
        type="text"
        required
        autocomplete="off"
        :value="form.description"
        :aria-invalid="errors.description ? 'true' : undefined"
        :aria-describedby="describe(ids.descriptionHelp, errors.description && ids.descriptionError)"
        @input="set('description', ($event.target as HTMLInputElement).value)"
      />
      <p :id="ids.descriptionHelp" class="txf__help">{{ E.fieldDescriptionHelp }}</p>
      <p v-if="errors.description" :id="ids.descriptionError" class="txf__error">{{ errors.description }}</p>
    </div>

    <MoneyInput
      ref="amountInput"
      :model-value="form.amount"
      :label="E.fieldAmount"
      :error="errors.amount ?? null"
      required
      @update:model-value="set('amount', $event)"
      @reject="emit('amountReject', $event)"
    />

    <div class="txf__field">
      <label class="txf__label" :for="ids.category">{{ E.fieldCategory }}</label>
      <select
        :id="ids.category"
        ref="categorySelect"
        class="txf__input txf__select"
        :class="{ 'txf__input--error': !!errors.category }"
        required
        :value="form.category"
        :aria-invalid="errors.category ? 'true' : undefined"
        :aria-describedby="describe(categoriesFailed && ids.categoryHelp, errors.category && ids.categoryError)"
        @change="set('category', ($event.target as HTMLSelectElement).value)"
      >
        <option value="" disabled>{{ E.categoryPlaceholder }}</option>
        <option v-if="orphanCategory" :value="orphanCategory">{{ orphanCategory }}</option>
        <option v-for="c in categoryOptions" :key="c.code" :value="c.code">{{ c.label }}</option>
      </select>
      <div v-if="categoriesFailed" ref="categoryFailed" class="txf__failed">
        <p :id="ids.categoryHelp" class="txf__help">{{ E.categoriesUnavailable }}</p>
        <BaseButton variant="link" :aria-disabled="categoriesLoading ? 'true' : undefined" @click="emit('retryCategories')">
          {{ categoriesLoading ? E.categoriesLoading : E.retry }}
        </BaseButton>
      </div>
      <p v-if="errors.category" :id="ids.categoryError" class="txf__error">{{ errors.category }}</p>
    </div>

    <div class="txf__field txf__wide">
      <label class="txf__label" :for="ids.account">{{ E.fieldAccount }}</label>
      <input
        :id="ids.account"
        ref="accountInput"
        class="txf__input"
        :class="{ 'txf__input--error': !!errors.accountName }"
        type="text"
        autocomplete="off"
        :value="form.accountName"
        :aria-invalid="errors.accountName ? 'true' : undefined"
        :aria-describedby="describe(ids.accountHelp, errors.accountName && ids.accountError)"
        @input="set('accountName', ($event.target as HTMLInputElement).value)"
      />
      <p :id="ids.accountHelp" class="txf__help">{{ E.fieldAccountHelp }}</p>
      <p v-if="errors.accountName" :id="ids.accountError" class="txf__error">{{ errors.accountName }}</p>
    </div>
  </div>
</template>

<style scoped>
/* 시안 .field: 라벨 600, 입력 높이 46px·테두리 #CBD6E2·라운드 7px. 2열(거래일·유형 / 금액·카테고리), 모바일 1열. */
.txf {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px 16px;
  align-items: start;
}

.txf__wide {
  grid-column: 1 / -1;
}

.txf__field {
  display: grid;
  gap: 6px;
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 0;
}

.txf__label {
  padding: 0;
  color: var(--c-ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.txf__input {
  width: 100%;
  min-width: 0;
  min-height: 46px;
  padding: 10px 12px;
  border: 1px solid var(--c-field);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-ink);
}

.txf__input:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 1px;
}

.txf__input--error {
  border-color: var(--c-danger);
}

/* 저장 중·충돌 확인 중(fieldset 비활성): 금액 입력란(MoneyInput)과 같은 비활성 모양으로 맞춘다. */
.txf__input:disabled,
.txf__seg-item:not(.txf__seg-item--on):has(.txf__seg-radio:disabled) {
  background: var(--c-side);
  color: var(--c-muted);
  cursor: not-allowed;
}

/* 선택된 유형은 비활성이어도 무엇을 골랐는지 보이게 색을 유지한다. */
.txf__seg-item--on:has(.txf__seg-radio:disabled) {
  cursor: not-allowed;
}

.txf__seg-radio:disabled {
  cursor: not-allowed;
}

.txf__select {
  cursor: pointer;
}

.txf__seg {
  /* 묶음 제목(legend)에는 gap이 적용되지 않아 옆 칸의 입력란과 높이가 어긋난다. */
  margin-top: 6px;
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
}

.txf__seg-item {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 46px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-body);
  cursor: pointer;
}

.txf__seg-item--on {
  border-color: #d5e4f2;
  background: var(--c-select-bg);
  color: var(--c-select);
  font-weight: var(--fw-semibold);
}

/* 라디오는 화면에서 숨기되 키보드·화면 낭독기로는 그대로 쓴다. 포커스 표시는 묶음 테두리로 보여 준다. */
.txf__seg-radio {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
  cursor: pointer;
}

.txf__seg-item:has(.txf__seg-radio:focus-visible) {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
}

.txf__help,
.txf__error {
  font-size: var(--fs-sm);
  word-break: keep-all;
  /* (B7) 마지막 어절 하나만 다음 줄에 남지 않게(지원하는 브라우저만, 줄 수는 늘리지 않음). */
  text-wrap: pretty;
  overflow-wrap: anywhere;
}

.txf__help {
  color: var(--c-muted);
}

.txf__error {
  color: var(--c-danger);
}

/* B3: 안내문과 [다시 시도]는 다른 줄에 둔다. */
.txf__failed {
  display: grid;
  gap: 4px;
  justify-items: start;
}

@media (max-width: 520px) {
  .txf {
    grid-template-columns: minmax(0, 1fr);
    gap: 14px;
  }
}
</style>
