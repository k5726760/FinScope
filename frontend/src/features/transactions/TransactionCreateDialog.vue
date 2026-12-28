<script setup lang="ts">
// 거래 등록 대화상자(P7-5B, API §4.4 POST, 계획 §4·U5·U7).
// - Idempotency-Key: [등록]을 누를 때 만든다. 같은 본문을 다시 보낼 때만 같은 키(응답을 못 받은 재시도 포함), 본문이 바뀌면 새 키.
// - 저장 중에는 입력·버튼·닫기를 막아 중복 제출을 만들지 않는다. 쓰기 요청은 자동 재시도하지 않는다.
// - U5: 저장 전에 기존 목록 API(같은 날짜 + 거래 내용 검색)로 금액·유형이 같은 거래가 있으면 확인 단계를 보여 준다.
//   서버 중복 판정이 아니며 등록을 막지 않는다. 확인 조회가 실패해도(대기·점검 제외) 등록은 그대로 진행한다.
// - 저장 성공은 서버 201 응답으로만 판단한다. 값·키를 로그에 남기지 않는다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import MoneyText from '@/components/base/MoneyText.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { createTransaction, fetchTransactionPage, type CreatedTransaction } from '@/api/endpoints/transactions'
import { keyForSubmission, type KeyedSubmission } from '@/api/idempotency'
import type { CategoryItem, TransactionItem } from '@/api/types'
import { useRetryAfter } from '@/composables/useRetryAfter'
import TransactionFormFields from './TransactionFormFields.vue'
import { useLeaveGuard } from './useLeaveGuard'
import { amountTone, rowDate, signedAmount } from './display'
import { toEditFeedback } from './editFeedback'
import { TX_EDIT_TEXT as E } from './texts'
import {
  TX_FORM_FIELDS,
  bodyFingerprint,
  emptyTxForm,
  formDirty,
  similarTransactions,
  toCreateBody,
  validateTxForm,
  type TxFieldErrors,
  type TxFormField,
} from './transactionForm'

const props = defineProps<{
  categories: readonly CategoryItem[]
  categoriesFailed: boolean
  categoriesLoading?: boolean
  today: string
  returnFocus?: (() => HTMLElement | null | undefined) | null
}>()

const emit = defineEmits<{ close: []; created: [result: CreatedTransaction]; retryCategories: [] }>()

type Step = 'form' | 'similar' | 'discard'

interface FormError {
  title: string
  detail: string | null
  traceId: string | null
  maintenance: boolean
}

const formId = `tx-create-${useId()}`
const dialog = ref<InstanceType<typeof BaseDialog> | null>(null)
const fields = ref<InstanceType<typeof TransactionFormFields> | null>(null)
const feedbackBox = ref<HTMLElement | null>(null)
const submitButton = ref<InstanceType<typeof BaseButton> | null>(null)

const initial = emptyTxForm(props.today)
const form = ref({ ...initial })
const errors = ref<TxFieldErrors>({})
const step = ref<Step>('form')
const similar = ref<TransactionItem[]>([])
const checking = ref(false)
const saving = ref(false)
const formError = ref<FormError | null>(null)
const uncertain = ref(false)
const wait = ref<{ title: string; initialSeconds: number | null } | null>(null)
const limit = useRetryAfter()

let submission: KeyedSubmission | null = null
let checkedFingerprint: string | null = null
let controller: AbortController | null = null
let disposed = false

const busy = computed(() => checking.value || saving.value)
const codes = computed(() => props.categories.map((c) => c.code))
const SIMILAR_SHOWN = 3

useLeaveGuard(() => formDirty(form.value, initial))

function onEdited(field: TxFormField): void {
  if (errors.value[field]) errors.value = { ...errors.value, [field]: undefined }
}

function onAmountReject(reason: 'format' | 'range'): void {
  errors.value = { ...errors.value, amount: reason === 'format' ? E.errors.amountFormat : E.errors.amountRange }
}

function firstError(e: TxFieldErrors): TxFormField | null {
  return TX_FORM_FIELDS.find((f) => !!e[f]) ?? null
}

async function focusAfterFailure(): Promise<void> {
  await nextTick()
  if (disposed) return
  const field = firstError(errors.value)
  if (field) {
    fields.value?.focusField(field)
    return
  }
  // 대기 중이면 [등록]이 비활성이므로 안내 영역으로, 아니면 다시 누를 수 있는 [등록](또는 [다시 시도])으로.
  const button = submitButton.value?.$el as HTMLButtonElement | undefined
  if (button && !button.disabled) button.focus()
  else feedbackBox.value?.focus()
}

function clearFeedback(): void {
  formError.value = null
  uncertain.value = false
  wait.value = null
  limit.clear()
}

async function submit(): Promise<void> {
  if (busy.value || limit.active.value) return
  const found = validateTxForm(form.value, props.today, codes.value)
  errors.value = found
  const field = firstError(found)
  if (field) {
    fields.value?.focusField(field)
    return
  }
  const body = toCreateBody(form.value)
  const fingerprint = bodyFingerprint(body)
  if (checkedFingerprint !== fingerprint) {
    checking.value = true
    controller = new AbortController()
    let matches: TransactionItem[] = []
    try {
      const page = await fetchTransactionPage({ from: body.transactedOn, to: body.transactedOn, q: body.description }, null, controller.signal)
      matches = similarTransactions(page.items, body)
    } catch (e) {
      const fb = toEditFeedback(e)
      if (fb.kind === 'ignore' || disposed) {
        checking.value = false
        return
      }
      // 확인 조회는 안내용이다. 대기·점검이면 등록도 같은 응답을 받으므로 멈추고, 그 밖의 실패는 확인 없이 등록한다.
      if (fb.kind === 'wait' || fb.kind === 'maintenance') {
        checking.value = false
        showFailure(fb)
        void focusAfterFailure()
        return
      }
    }
    checking.value = false
    if (disposed) return
    checkedFingerprint = fingerprint
    if (matches.length > 0) {
      similar.value = matches
      step.value = 'similar'
      await nextTick()
      dialog.value?.focusInitial()
      return
    }
  }
  await post()
}

function showFailure(fb: ReturnType<typeof toEditFeedback>): void {
  clearFeedback()
  switch (fb.kind) {
    case 'fields':
      errors.value = { ...fb.fields }
      if (fb.form) formError.value = { title: fb.form, detail: null, traceId: fb.traceId, maintenance: false }
      break
    case 'keyReused':
      submission = null
      formError.value = { title: E.idemReusedTitle, detail: E.idemReusedDetail, traceId: fb.traceId, maintenance: false }
      break
    case 'wait':
      limit.start(fb.seconds)
      wait.value = { title: fb.message, initialSeconds: fb.seconds }
      break
    case 'maintenance':
      formError.value = { title: fb.message, detail: null, traceId: null, maintenance: true }
      break
    case 'uncertain':
      uncertain.value = true
      break
    case 'message':
      formError.value = { title: fb.message, detail: null, traceId: fb.traceId, maintenance: false }
      break
    case 'conflict':
    case 'notEditable':
    case 'notFound':
      formError.value = { title: fb.kind === 'conflict' ? E.serverError : fb.message, detail: null, traceId: null, maintenance: false }
      break
    case 'ignore':
      break
  }
}

async function post(): Promise<void> {
  const body = toCreateBody(form.value)
  submission = keyForSubmission(submission, bodyFingerprint(body))
  const key = submission.key
  saving.value = true
  clearFeedback()
  try {
    const result = await createTransaction(body, key)
    if (disposed) return
    saving.value = false
    emit('created', result)
  } catch (e) {
    if (disposed) return
    saving.value = false
    const fb = toEditFeedback(e)
    if (fb.kind === 'ignore') return
    showFailure(fb)
    step.value = 'form'
    void focusAfterFailure()
  }
}

async function backToForm(): Promise<void> {
  step.value = 'form'
  await nextTick()
  fields.value?.focusField('description')
}

async function onClose(): Promise<void> {
  if (busy.value) return
  if (step.value === 'discard') {
    await backToForm()
    return
  }
  if (formDirty(form.value, initial)) {
    step.value = 'discard'
    await nextTick()
    dialog.value?.focusInitial()
    return
  }
  emit('close')
}

// 첫 포커스는 첫 입력란(거래일). 대화상자 이름은 aria-labelledby로 함께 읽힌다.
onMounted(() => {
  void nextTick(() => {
    if (!disposed && step.value === 'form') fields.value?.focusField('transactedOn')
  })
})

onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
})
</script>

<template>
  <BaseDialog ref="dialog" :title="E.register" :busy="busy" :close-label="E.close" :return-focus="returnFocus" @close="onClose">
    <div v-if="step === 'discard'" class="txd-step">
      <StatusMessage :title="E.discardTitle" :detail="E.discardDetail" live="polite" />
    </div>

    <div v-else-if="step === 'similar'" class="txd-step">
      <StatusMessage :title="E.similarTitle" :detail="E.similarDetail" tone="warning" live="polite" />
      <ul class="txd-similar" :aria-label="E.similarListLabel">
        <li v-for="t in similar.slice(0, SIMILAR_SHOWN)" :key="t.id" class="txd-similar__item">
          <span class="txd-similar__date num">{{ rowDate(t.transactedOn) }}</span>
          <span class="txd-similar__name">{{ t.description }}</span>
          <MoneyText class="txd-similar__amount" :amount="signedAmount(t).value" :tone="amountTone(t)" :show-plus="signedAmount(t).showPlus" />
        </li>
      </ul>
      <p v-if="similar.length > SIMILAR_SHOWN" class="txd-similar__more">{{ E.similarMore(similar.length - SIMILAR_SHOWN) }}</p>
    </div>

    <form v-show="step === 'form'" :id="formId" class="txd-form" novalidate @submit.prevent="submit">
      <fieldset class="txd-form__body" :disabled="busy">
        <div v-if="wait || formError || uncertain" ref="feedbackBox" class="txd-feedback" tabindex="-1">
          <RetryAfterNotice v-if="wait" :title="wait.title" :remaining="limit.remaining.value" :initial-seconds="wait.initialSeconds" />
          <StatusMessage v-else-if="uncertain" :title="E.uncertainTitle" :detail="E.uncertainCreate" tone="danger" live="assertive" />
          <template v-else-if="formError">
            <StatusMessage :title="formError.title" :detail="formError.detail" tone="danger" live="assertive" />
            <RouterLink v-if="formError.maintenance" to="/maintenance" class="txd-link">{{ E.maintenanceLink }}</RouterLink>
            <p v-if="formError.traceId" class="txd-trace num">{{ E.traceId(formError.traceId) }}</p>
          </template>
        </div>
        <TransactionFormFields
          ref="fields"
          v-model="form"
          :errors="errors"
          :categories="categories"
          :categories-failed="categoriesFailed"
          :categories-loading="categoriesLoading"
          :today="today"
          @edited="onEdited"
          @amount-reject="onAmountReject"
          @retry-categories="emit('retryCategories')"
        />
      </fieldset>
    </form>

    <template #footer>
      <template v-if="step === 'discard'">
        <BaseButton variant="secondary" data-autofocus @click="backToForm">{{ E.discardKeep }}</BaseButton>
        <BaseButton variant="danger" @click="emit('close')">{{ E.discardYes }}</BaseButton>
      </template>
      <template v-else-if="step === 'similar'">
        <BaseButton variant="secondary" data-autofocus :disabled="busy" @click="backToForm">{{ E.similarBack }}</BaseButton>
        <BaseButton :loading="saving" @click="post">{{ saving ? E.saving : E.similarProceed }}</BaseButton>
      </template>
      <template v-else>
        <BaseButton variant="secondary" :disabled="busy" @click="onClose">{{ E.cancel }}</BaseButton>
        <BaseButton ref="submitButton" type="submit" :form="formId" :loading="busy" :disabled="limit.active.value">
          {{ busy ? E.saving : uncertain ? E.retry : E.submitCreate }}
        </BaseButton>
      </template>
    </template>
  </BaseDialog>
</template>

<style scoped>
.txd-form,
.txd-step {
  /* B1: 어절 단위로 줄을 바꾸고, 칸보다 긴 글자만 나눈다. */
  word-break: keep-all;
  overflow-wrap: break-word;
}

.txd-form__body {
  display: grid;
  gap: 16px;
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 0;
}

.txd-feedback {
  display: grid;
  gap: 6px;
  padding: 14px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.txd-feedback:has(.retry-notice) {
  padding: 0;
  background: none;
}

.txd-trace {
  color: var(--c-muted);
  font-size: var(--fs-xs);
}

/* 점검 안내 링크: 글자 모양은 그대로 두고 누르는 높이만 44px로 넓힌다. */
.txd-link {
  display: flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-block: -4px;
  color: var(--c-link);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.txd-step {
  display: grid;
  gap: 14px;
  padding-bottom: 4px;
}

.txd-similar {
  display: grid;
  margin: 0;
  padding: 4px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
  list-style: none;
}

.txd-similar__item {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  gap: 4px 12px;
  align-items: baseline;
  padding: 10px 0;
  border-bottom: 1px solid var(--c-line);
}

.txd-similar__item:last-child {
  border-bottom: 0;
}

.txd-similar__date {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.txd-similar__name {
  min-width: 0;
  overflow-wrap: anywhere;
}

.txd-similar__amount {
  font-weight: var(--fw-semibold);
}

.txd-similar__more {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}
</style>
