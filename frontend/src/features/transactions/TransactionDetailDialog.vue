<script setup lang="ts">
// 거래 상세·수정·삭제·분류 확정 대화상자(P7-5B, API §4.4, 계획 §4·C8·C9).
// - 열면 GET {id}로 최신 값과 ETag를 받는다. 쓰기 요청은 받은 ETag를 If-Match로 그대로 보낸다(DELETE 포함, 계획 C8).
// - 수정·삭제 버튼은 서버 editable(수동 거래)일 때만 보인다. 파일 거래는 안내만 두고 지출 유형만 바꿀 수 있다(서버 409도 처리).
// - 409 CONCURRENT_MODIFICATION은 P7-4와 같은 흐름: [최신 내용 불러오기] → (입력이 있으면) 확인 → 다시 조회. 입력은 확인 전까지 지킨다.
// - 저장 성공은 서버 응답으로만 판단한다. 결과는 부모에 알려 목록·합계를 다시 받게 한다(changed). 값을 로그에 남기지 않는다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import BaseDialog from '@/components/base/BaseDialog.vue'
import MoneyText from '@/components/base/MoneyText.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { confirmExpenseType, deleteTransaction, fetchTransaction, updateTransaction } from '@/api/endpoints/transactions'
import type { CategoryItem, TransactionDetail } from '@/api/types'
import { useRetryAfter } from '@/composables/useRetryAfter'
import TransactionFormFields from './TransactionFormFields.vue'
import { useLeaveGuard } from './useLeaveGuard'
import { amountTone, categoryLabel, rowDate, signedAmount, typeLabel as rowTypeLabel } from './display'
import { toEditFeedback, type EditFeedback } from './editFeedback'
import { TX_EDIT_TEXT as E, TX_TEXT as T } from './texts'
import {
  TX_FORM_FIELDS,
  formDirty,
  formFromItem,
  isClassifiable,
  toPatch,
  validateTxForm,
  type TxFieldErrors,
  type TxForm,
  type DetailChange,
  type TxFormField,
} from './transactionForm'

const props = defineProps<{
  transactionId: number
  categories: readonly CategoryItem[]
  categoriesFailed: boolean
  categoriesLoading?: boolean
  today: string
  returnFocus?: (() => HTMLElement | null | undefined) | null
}>()

const emit = defineEmits<{ close: []; changed: [kind: DetailChange]; retryCategories: []; loaded: [] }>()

type Mode = 'loading' | 'loadError' | 'notFound' | 'view' | 'edit' | 'discard' | 'delete' | 'classify'
type Conflict = null | 'open' | 'confirm' | 'reloading'

interface Notice {
  title: string
  detail: string | null
}

interface FormError {
  title: string
  detail: string | null
  traceId: string | null
  maintenance: boolean
}

const uid = useId()
const formId = `tx-edit-${uid}`
const conflictDetailId = `${uid}-conflict`
const conflictErrorId = `${uid}-conflict-error`
const classifyErrorId = `${uid}-classify-error`

const dialog = ref<InstanceType<typeof BaseDialog> | null>(null)
const fields = ref<InstanceType<typeof TransactionFormFields> | null>(null)
const feedbackBox = ref<HTMLElement | null>(null)
const root = ref<HTMLElement | null>(null)

const mode = ref<Mode>('loading')
const detail = ref<TransactionDetail | null>(null)
const etag = ref<string | null>(null)
const notice = ref<Notice | null>(null)
const loadError = ref<FormError | null>(null)
const notFoundMessage = ref<string>(E.notFoundTitle)

const form = ref<TxForm | null>(null)
const initialForm = ref<TxForm | null>(null)
const errors = ref<TxFieldErrors>({})
const discardTarget = ref<'view' | 'close'>('view')

const choice = ref<'FIXED' | 'VARIABLE' | ''>('')
const applySimilar = ref(false)
// (B12) 바꿀 거래의 거래 내용: 두 줄을 넘는지(실제 화면 측정)와 펼침 상태.
const targetLong = ref(false)
const targetOpen = ref(false)
const accountEntered = computed(() => !!detail.value?.accountName && detail.value.accountName.trim() !== '')
const classifyError = ref<string | null>(null)

const saving = ref(false)
const conflict = ref<Conflict>(null)
const conflictError = ref<string | null>(null)
const formError = ref<FormError | null>(null)
const uncertain = ref(false)
/** 결과를 모르는 저장 뒤 [최신 내용 불러오기]로 읽은 서버 값. 입력은 바꾸지 않고 비교만 하게 한다. */
const latest = ref<TransactionDetail | null>(null)
const checkingLatest = ref(false)
const checkFailure = ref<FormError | null>(null)
const wait = ref<{ title: string; initialSeconds: number | null } | null>(null)
const limit = useRetryAfter()

let controller: AbortController | null = null
let disposed = false

// (B3) 모바일 하단 시트(≤760px, BaseDialog와 같은 기준)에서는 [닫기][수정] 다음 줄에 [거래 삭제]를 둔다.
// 보이는 순서와 Tab 순서를 맞추려고 CSS order가 아니라 DOM 순서를 바꾼다.
const NARROW_QUERY = '(max-width: 760px)'
const narrowList = typeof window !== 'undefined' && typeof window.matchMedia === 'function' ? window.matchMedia(NARROW_QUERY) : null
const narrow = ref(narrowList?.matches ?? false)
function onNarrowChange(e: MediaQueryListEvent): void {
  narrow.value = e.matches
}

const busy = computed(() => saving.value || checkingLatest.value || conflict.value === 'reloading' || mode.value === 'loading')
const editable = computed(() => detail.value?.editable === true)
const classifiable = computed(() => (detail.value ? isClassifiable(detail.value) : false))
const codes = computed(() => props.categories.map((c) => c.code))
const dirty = computed(() => !!form.value && !!initialForm.value && formDirty(form.value, initialForm.value))
const blocked = computed(() => busy.value || conflict.value !== null || limit.active.value)
const conflictDescribedBy = computed(() => (conflictError.value ? `${conflictDetailId} ${conflictErrorId}` : conflictDetailId))

const title = computed(() => {
  if (mode.value === 'edit' || mode.value === 'discard') return E.editTitle
  if (mode.value === 'delete') return E.deleteTitle
  if (mode.value === 'classify') return E.classifyTitle
  return E.detailTitle
})

const typeLabel = computed(() => {
  const d = detail.value
  if (!d) return ''
  const base = d.txType === 'INCOME' ? E.typeIncome : d.txType === 'EXPENSE' ? E.typeExpense : d.txType
  return d.entryKind === 'REFUND' ? `${base} · ${E.refundKind}` : base
})

const expenseTypeLabel = computed(() => {
  const v = detail.value?.expenseType
  if (!v) return null
  const name = (T.expenseTypes as Record<string, string>)[v] ?? v
  return detail.value?.isUserOverridden ? `${name} · ${E.userConfirmed}` : name
})

const analysisLabels = computed(() => {
  const d = detail.value
  if (!d) return []
  const out: string[] = []
  if (d.isAnomaly) out.push(E.anomaly)
  if (d.isExcluded) {
    const reason = d.exclusionReason === 'CARD_PAYMENT' ? '카드 대금' : d.exclusionReason === 'REFUND_MATCHED' ? '취소된 거래' : null
    out.push(reason ? `${reason} · ${E.excluded}` : E.excluded)
  }
  return out
})

useLeaveGuard(() => (mode.value === 'edit' || mode.value === 'discard') && dirty.value)

function clearFeedback(): void {
  formError.value = null
  uncertain.value = false
  latest.value = null
  checkFailure.value = null
  wait.value = null
  limit.clear()
}

function q<T extends HTMLElement>(selector: string): T | null {
  return (root.value?.closest('.dialog')?.querySelector<T>(selector) ?? null) as T | null
}

/** 포커스를 옮긴다. 다시 그린 뒤 대상이 없거나 비활성이면 제목으로(포커스가 body로 빠지지 않게). */
async function focusTarget(selector: string | null): Promise<void> {
  await nextTick()
  if (disposed) return
  const el = selector ? q<HTMLElement>(selector) : null
  if (el && !(el as HTMLButtonElement).disabled) el.focus()
  else dialog.value?.focusHeading()
}

function applyDetail(item: TransactionDetail, tag: string): void {
  detail.value = item
  etag.value = tag
}

async function load(): Promise<void> {
  mode.value = 'loading'
  loadError.value = null
  controller?.abort()
  controller = new AbortController()
  try {
    const r = await fetchTransaction(props.transactionId, controller.signal)
    if (disposed) return
    applyDetail(r.item, r.etag)
    mode.value = 'view'
    emit('loaded')
    await nextTick()
    dialog.value?.focusInitial()
  } catch (e) {
    if (disposed) return
    const fb = toEditFeedback(e)
    if (fb.kind === 'ignore') return
    if (fb.kind === 'notFound') {
      showNotFound(fb.message)
      return
    }
    mode.value = 'loadError'
    loadError.value = failureOf(fb, E.loadFailed)
    if (fb.kind === 'wait') limit.start(fb.seconds)
    await focusTarget('.txv-retry')
  }
}

function failureOf(fb: EditFeedback, fallbackTitle: string): FormError {
  switch (fb.kind) {
    case 'maintenance':
      return { title: fb.message, detail: null, traceId: null, maintenance: true }
    case 'message':
    case 'keyReused':
      return { title: fallbackTitle, detail: fb.message, traceId: fb.traceId, maintenance: false }
    case 'wait':
      return { title: fb.message, detail: null, traceId: null, maintenance: false }
    case 'fields':
      return { title: fb.form ?? E.formInvalid, detail: null, traceId: fb.traceId, maintenance: false }
    case 'notEditable':
    case 'notFound':
      return { title: fb.message, detail: null, traceId: null, maintenance: false }
    default:
      return { title: fallbackTitle, detail: E.network, traceId: null, maintenance: false }
  }
}

function showNotFound(message: string): void {
  notFoundMessage.value = message
  mode.value = 'notFound'
  conflict.value = null
  emit('changed', 'missing')
  void focusTarget('.txv-close')
}

// ── 보기 ──
function startEdit(): void {
  if (!detail.value || !editable.value) return
  const f = formFromItem(detail.value)
  form.value = { ...f }
  initialForm.value = { ...f }
  errors.value = {}
  notice.value = null
  conflict.value = null
  conflictError.value = null
  clearFeedback()
  mode.value = 'edit'
  void nextTick(() => fields.value?.focusField('transactedOn'))
}

function startDelete(): void {
  if (!detail.value || !editable.value) return
  notice.value = null
  conflict.value = null
  clearFeedback()
  mode.value = 'delete'
  void focusTarget('.txv-delete-cancel')
}

function startClassify(): void {
  const d = detail.value
  if (!d || !classifiable.value) return
  choice.value = d.expenseType === 'FIXED' || d.expenseType === 'VARIABLE' ? d.expenseType : ''
  applySimilar.value = false
  classifyError.value = null
  notice.value = null
  conflict.value = null
  clearFeedback()
  targetOpen.value = false
  targetLong.value = false
  mode.value = 'classify'
  void nextTick(measureTarget)
  // 라디오 묶음은 선택된 항목으로 들어가야 화살표 키가 예상대로 움직인다.
  void nextTick(() => void focusTarget(q('.txv-seg__radio:checked') ? '.txv-seg__radio:checked' : '.txv-classify-first'))
}

async function backToView(focus: string): Promise<void> {
  mode.value = 'view'
  conflict.value = null
  conflictError.value = null
  clearFeedback()
  await focusTarget(focus)
}

// ── 수정 ──
function onEdited(field: TxFormField): void {
  if (errors.value[field]) errors.value = { ...errors.value, [field]: undefined }
}

function onAmountReject(reason: 'format' | 'range'): void {
  errors.value = { ...errors.value, amount: reason === 'format' ? E.errors.amountFormat : E.errors.amountRange }
}

function firstError(e: TxFieldErrors): TxFormField | null {
  return TX_FORM_FIELDS.find((f) => !!e[f]) ?? null
}

async function saveEdit(): Promise<void> {
  if (blocked.value || !form.value || !detail.value || !etag.value) return
  const found = validateTxForm(form.value, props.today, codes.value)
  errors.value = found
  const bad = firstError(found)
  if (bad) {
    fields.value?.focusField(bad)
    return
  }
  const patch = toPatch(form.value, detail.value)
  if (Object.keys(patch).length === 0) {
    notice.value = { title: E.noChange, detail: null }
    await backToView('.txv-edit')
    return
  }
  saving.value = true
  clearFeedback()
  try {
    const r = await updateTransaction(detail.value.id, patch, etag.value)
    if (disposed) return
    saving.value = false
    applyDetail(r.item, r.etag)
    notice.value = { title: E.updatedTitle, detail: E.updatedDetail }
    emit('changed', 'updated')
    await backToView('.txv-edit')
  } catch (e) {
    if (disposed) return
    saving.value = false
    await handleWriteFailure(toEditFeedback(e), 'edit')
  }
}

// ── 삭제 ──
async function confirmDelete(): Promise<void> {
  if (blocked.value || !detail.value || !etag.value) return
  saving.value = true
  clearFeedback()
  try {
    await deleteTransaction(detail.value.id, etag.value)
    if (disposed) return
    saving.value = false
    emit('changed', 'deleted')
  } catch (e) {
    if (disposed) return
    saving.value = false
    await handleWriteFailure(toEditFeedback(e), 'delete')
  }
}

// ── 분류 확정 ──
async function saveClassify(): Promise<void> {
  if (blocked.value || !detail.value || !etag.value) return
  if (choice.value !== 'FIXED' && choice.value !== 'VARIABLE') {
    classifyError.value = E.classifyRequired
    void focusTarget('.txv-classify-first')
    return
  }
  saving.value = true
  clearFeedback()
  const similar = applySimilar.value
  try {
    const r = await confirmExpenseType(detail.value.id, { expenseType: choice.value, applyToSimilar: similar }, etag.value)
    if (disposed) return
    saving.value = false
    applyDetail(r.item, r.etag)
    // (B2) 건수는 서버 응답 updatedCount만 쓴다. 함께 적용했을 때만 건수를 보여 준다.
    notice.value =
      r.updatedCount === 0
        ? { title: E.classifiedNone, detail: E.classifiedNoneDetail }
        : { title: E.classifiedTitle, detail: similar ? E.classifiedSimilar(r.updatedCount) : null }
    emit('changed', 'classified')
    await backToView('.txv-classify')
  } catch (e) {
    if (disposed) return
    saving.value = false
    await handleWriteFailure(toEditFeedback(e), 'classify')
  }
}

async function handleWriteFailure(fb: EditFeedback, from: 'edit' | 'delete' | 'classify'): Promise<void> {
  switch (fb.kind) {
    case 'ignore':
      return
    case 'conflict':
      conflict.value = 'open'
      conflictError.value = null
      await focusTarget('.txv-conflict-reload')
      return
    case 'notFound':
      showNotFound(fb.message)
      return
    case 'notEditable':
      // 서버가 수정할 수 없다고 하면 최신 값을 다시 받아 읽기 전용으로 보여 준다.
      notice.value = { title: fb.message, detail: null }
      await refreshInView()
      return
    case 'fields':
      if (from === 'edit') {
        errors.value = { ...fb.fields }
        if (fb.form) formError.value = { title: fb.form, detail: null, traceId: fb.traceId, maintenance: false }
        const bad = firstError(errors.value)
        if (bad) {
          await nextTick()
          fields.value?.focusField(bad)
          return
        }
      } else formError.value = failureOf(fb, E.formInvalid)
      break
    case 'wait':
      limit.start(fb.seconds)
      wait.value = { title: fb.message, initialSeconds: fb.seconds }
      break
    case 'uncertain':
      uncertain.value = true
      break
    default:
      formError.value = failureOf(fb, from === 'edit' ? E.editFailed : from === 'delete' ? E.deleteFailed : E.classifyFailed)
  }
  await focusAfterFailure(from)
}

async function focusAfterFailure(from: 'edit' | 'delete' | 'classify'): Promise<void> {
  // 결과를 모르면 다시 보내기보다 저장된 내용을 먼저 확인하도록 그 버튼으로 옮긴다.
  const primary = uncertain.value ? '.txv-recheck' : from === 'edit' ? '.txv-save' : from === 'delete' ? '.txv-delete-confirm' : '.txv-classify-save'
  await nextTick()
  if (disposed) return
  const button = q<HTMLButtonElement>(primary)
  if (button && !button.disabled) button.focus()
  else if (feedbackBox.value) feedbackBox.value.focus()
  else dialog.value?.focusHeading()
}

/** 수정 불가·삭제 충돌 뒤: 최신 값을 받아 보기로 돌아간다. */
async function refreshInView(): Promise<void> {
  if (!detail.value) return
  conflict.value = 'reloading'
  try {
    const r = await fetchTransaction(detail.value.id)
    if (disposed) return
    applyDetail(r.item, r.etag)
    conflict.value = null
    emit('changed', 'refreshed')
    await backToView(editable.value ? '.txv-edit' : '.txv-close')
  } catch (e) {
    if (disposed) return
    conflict.value = null
    const fb = toEditFeedback(e)
    if (fb.kind === 'notFound') showNotFound(fb.message)
    else if (fb.kind !== 'ignore') {
      mode.value = 'view'
      notice.value = { title: E.reloadFailed, detail: null }
      await focusTarget('.txv-close')
    }
  }
}

// ── 충돌(P7-4 충돌 확인 단계 포커스와 같은 순서) ──
async function openConflictConfirm(): Promise<void> {
  if (conflict.value !== 'open') return
  // 입력이 없는 삭제·분류 확정은 지울 입력이 없으므로 바로 다시 불러온다.
  if (mode.value !== 'edit') {
    await reloadLatest()
    return
  }
  conflict.value = 'confirm'
  await focusTarget('.txv-conflict-no')
}

async function cancelConflictConfirm(): Promise<void> {
  if (conflict.value !== 'confirm') return
  conflict.value = 'open'
  await focusTarget('.txv-conflict-reload')
}

async function reloadLatest(): Promise<void> {
  if (!detail.value) return
  const from = mode.value
  conflict.value = 'reloading'
  conflictError.value = null
  try {
    const r = await fetchTransaction(detail.value.id)
    if (disposed) return
    applyDetail(r.item, r.etag)
    conflict.value = null
    clearFeedback()
    // 다른 곳에서 바뀐 값이므로 목록·합계도 다시 받게 한다.
    emit('changed', 'refreshed')
    if (from === 'edit') {
      if (!r.item.editable) {
        notice.value = { title: E.notEditableTitle, detail: null }
        await backToView('.txv-close')
        return
      }
      const f = formFromItem(r.item)
      form.value = { ...f }
      initialForm.value = { ...f }
      errors.value = {}
      formError.value = { title: E.reloadedTitle, detail: E.reloadedDetail, traceId: null, maintenance: false }
      await nextTick()
      fields.value?.focusField('transactedOn')
      return
    }
    if (from === 'classify' && isClassifiable(r.item)) {
      formError.value = { title: E.reloadedTitle, detail: E.reloadedViewDetail, traceId: null, maintenance: false }
      await focusTarget('.txv-classify-save')
      return
    }
    notice.value = { title: E.reloadedTitle, detail: E.reloadedViewDetail }
    await backToView(r.item.editable ? '.txv-edit' : '.txv-close')
  } catch (e) {
    if (disposed) return
    const fb = toEditFeedback(e)
    if (fb.kind === 'notFound') {
      showNotFound(fb.message)
      return
    }
    if (fb.kind === 'ignore') return
    conflict.value = from === 'edit' ? 'confirm' : 'open'
    conflictError.value = E.reloadFailed
    await focusTarget(from === 'edit' ? '.txv-conflict-yes' : '.txv-conflict-reload')
  }
}

// ── 결과를 모르는 저장(P7-11C2) ──
/**
 * 응답을 받지 못한 저장 뒤에 최신 내용만 다시 읽는다. 같은 요청을 다시 보내지 않고, 읽은 값으로 저장의 성공 여부를 단정하지 않는다.
 * 수정 중이면 입력을 그대로 두고 저장된 값을 함께 보여 준다. 다시 저장하거나 최신 내용으로 바꾸는 것은 사용자가 고른다.
 */
async function checkLatest(): Promise<void> {
  if (!detail.value || busy.value || limit.active.value) return
  const from = mode.value
  checkingLatest.value = true
  checkFailure.value = null
  wait.value = null
  try {
    const r = await fetchTransaction(detail.value.id)
    if (disposed) return
    checkingLatest.value = false
    applyDetail(r.item, r.etag)
    clearFeedback()
    // 앞선 저장이 반영됐을 수 있으므로 목록·합계도 다시 받게 한다.
    emit('changed', 'updated')
    if (from === 'edit') {
      initialForm.value = formFromItem(r.item)
      latest.value = r.item
      await nextTick()
      feedbackBox.value?.focus()
      return
    }
    if (from === 'classify' && isClassifiable(r.item)) {
      formError.value = { title: E.reloadedTitle, detail: E.reloadedViewDetail, traceId: null, maintenance: false }
      await focusTarget('.txv-classify-save')
      return
    }
    notice.value = { title: E.reloadedTitle, detail: E.reloadedViewDetail }
    await backToView(r.item.editable ? '.txv-edit' : '.txv-close')
  } catch (e) {
    if (disposed) return
    checkingLatest.value = false
    const fb = toEditFeedback(e)
    if (fb.kind === 'ignore') return
    if (fb.kind === 'notFound') {
      showNotFound(fb.message)
      return
    }
    if (fb.kind === 'wait') {
      limit.start(fb.seconds)
      wait.value = { title: fb.message, initialSeconds: fb.seconds }
    } else checkFailure.value = failureOf(fb, E.checkFailed)
    await nextTick()
    const button = q<HTMLButtonElement>('.txv-recheck')
    if (button && !button.disabled) button.focus()
    else feedbackBox.value?.focus()
  }
}

/** 입력을 버리고 저장된 값으로 바꾼다(사용자가 [최신 내용으로 바꾸기]를 눌렀을 때만). */
async function takeLatest(): Promise<void> {
  if (!latest.value || busy.value) return
  form.value = formFromItem(latest.value)
  initialForm.value = formFromItem(latest.value)
  errors.value = {}
  latest.value = null
  await nextTick()
  fields.value?.focusField('transactedOn')
}

const latestRows = computed(() => {
  const d = latest.value
  if (!d) return []
  return [
    { label: E.labelDate, value: rowDate(d.transactedOn) },
    { label: E.labelType, value: typeLabel.value },
    { label: E.labelDescription, value: d.description },
    { label: E.labelAmount, value: `${d.amount.toLocaleString('ko-KR')}원` },
    { label: E.labelCategory, value: categoryLabel(d.category, props.categories) },
    { label: E.labelAccount, value: accountEntered.value ? (d.accountName ?? '') : E.notEntered },
  ]
})

// ── 닫기·취소 ──
async function cancelEdit(): Promise<void> {
  if (busy.value) return
  if (dirty.value && conflict.value === null) {
    discardTarget.value = 'view'
    mode.value = 'discard'
    await focusTarget('.txv-discard-keep')
    return
  }
  await backToView('.txv-edit')
}

async function keepEditing(): Promise<void> {
  mode.value = 'edit'
  await nextTick()
  fields.value?.focusField('transactedOn')
}

async function discardEdit(): Promise<void> {
  if (discardTarget.value === 'close') {
    emit('close')
    return
  }
  await backToView('.txv-edit')
}

async function onClose(): Promise<void> {
  if (busy.value) return
  if (mode.value === 'discard') {
    await keepEditing()
    return
  }
  if (mode.value === 'edit' && dirty.value) {
    discardTarget.value = 'close'
    mode.value = 'discard'
    await focusTarget('.txv-discard-keep')
    return
  }
  emit('close')
}

// (B12) 접힌 상태에서 글자가 잘리는지 잰다. 펼친 뒤에는 [접기]가 남아야 하므로 다시 재지 않는다.
function measureTarget(): void {
  if (mode.value !== 'classify' || targetOpen.value) return
  const el = q('.txv-target__name')
  targetLong.value = el !== null && el.scrollHeight > el.clientHeight + 1
}

function onWindowResize(): void {
  measureTarget()
}

onMounted(() => {
  window.addEventListener('resize', onWindowResize)
  narrowList?.addEventListener?.('change', onNarrowChange)
  void load()
})

onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
  narrowList?.removeEventListener?.('change', onNarrowChange)
  window.removeEventListener('resize', onWindowResize)
})
</script>

<template>
  <BaseDialog ref="dialog" :title="title" :busy="busy" :close-label="E.close" :return-focus="returnFocus" @close="onClose">
    <div ref="root" class="txv">
      <p v-if="mode === 'loading'" class="txv-state" role="status">{{ E.loadingDetail }}</p>

      <div v-else-if="mode === 'loadError' && loadError" class="txv-state">
        <RetryAfterNotice v-if="limit.active.value" :title="loadError.title" :remaining="limit.remaining.value" :initial-seconds="limit.remaining.value" />
        <template v-else>
          <StatusMessage :title="loadError.title" :detail="loadError.detail" tone="danger" live="assertive" />
          <RouterLink v-if="loadError.maintenance" to="/maintenance" class="txv-link">{{ E.maintenanceLink }}</RouterLink>
          <p v-if="loadError.traceId" class="txv-trace num">{{ E.traceId(loadError.traceId) }}</p>
        </template>
      </div>

      <div v-else-if="mode === 'notFound'" class="txv-state">
        <StatusMessage :title="notFoundMessage" :detail="E.notFoundDetail" tone="danger" live="assertive" />
      </div>

      <div v-else-if="mode === 'discard'" class="txv-state">
        <StatusMessage :title="E.discardEditTitle" :detail="E.discardEditDetail" live="polite" />
      </div>

      <template v-else-if="detail">
        <!-- 공통: 실패·대기·충돌 안내 -->
        <div v-if="conflict" class="txv-conflict" role="group" :aria-labelledby="`${uid}-conflict-title`">
          <p :id="`${uid}-conflict-title`" class="txv-conflict__title" role="alert">{{ E.conflictTitle }}</p>
          <p v-if="conflict === 'open'" :id="conflictDetailId" class="txv-conflict__guide">{{ E.conflictGuide }}</p>
          <p v-else :id="conflictDetailId" class="txv-conflict__confirm">{{ mode === 'edit' ? E.conflictConfirm : E.conflictGuide }}</p>
          <p v-if="conflictError" :id="conflictErrorId" class="txv-conflict__error" role="alert">{{ conflictError }}</p>
          <div class="txv-conflict__actions">
            <BaseButton
              v-if="conflict === 'open'"
              class="txv-conflict-reload"
              variant="secondary"
              :aria-describedby="conflictDescribedBy"
              @click="openConflictConfirm"
            >
              {{ E.conflictReload }}
            </BaseButton>
            <template v-else>
              <BaseButton
                class="txv-conflict-no"
                variant="secondary"
                :disabled="conflict === 'reloading'"
                :aria-describedby="conflictDescribedBy"
                @click="cancelConflictConfirm"
              >
                {{ E.cancel }}
              </BaseButton>
              <BaseButton class="txv-conflict-yes" :loading="conflict === 'reloading'" :aria-describedby="conflictDescribedBy" @click="reloadLatest">
                {{ E.conflictConfirmYes }}
              </BaseButton>
            </template>
          </div>
        </div>

        <div v-if="mode !== 'view' && (wait || formError || uncertain || latest)" ref="feedbackBox" class="txv-feedback" tabindex="-1">
          <!-- 결과를 모르는 저장: 다시 보내기 전에 저장된 내용을 확인할 수 있게 한다. -->
          <template v-if="uncertain">
            <StatusMessage :title="E.uncertainTitle" :detail="E.uncertainUpdate" tone="danger" live="assertive" />
            <RetryAfterNotice v-if="wait" :title="E.checkFailed" :detail="wait.title" :remaining="limit.remaining.value" :initial-seconds="wait.initialSeconds" />
            <template v-else-if="checkFailure">
              <StatusMessage :title="checkFailure.title" :detail="checkFailure.detail" tone="danger" live="assertive" />
              <RouterLink v-if="checkFailure.maintenance" to="/maintenance" class="txv-link">{{ E.maintenanceLink }}</RouterLink>
              <p v-if="checkFailure.traceId" class="txv-trace num">{{ E.traceId(checkFailure.traceId) }}</p>
            </template>
            <div class="txv-latest__take">
              <BaseButton class="txv-recheck" variant="secondary" :loading="checkingLatest" :disabled="blocked" @click="checkLatest">{{ E.conflictReload }}</BaseButton>
            </div>
          </template>
          <RetryAfterNotice v-else-if="wait" :title="wait.title" :remaining="limit.remaining.value" :initial-seconds="wait.initialSeconds" />
          <template v-else-if="latest">
            <StatusMessage :title="E.reloadedTitle" :detail="dirty ? E.latestDiffers : E.latestSame" live="polite" />
            <dl class="txv-list" :aria-label="E.latestLabel">
              <div v-for="row in latestRows" :key="row.label" class="txv-list__row">
                <dt>{{ row.label }}</dt>
                <dd>{{ row.value }}</dd>
              </div>
            </dl>
            <div v-if="dirty" class="txv-latest__take">
              <p class="txv-help">{{ E.conflictConfirm }}</p>
              <BaseButton class="txv-take" variant="secondary" :disabled="blocked" @click="takeLatest">{{ E.conflictConfirmYes }}</BaseButton>
            </div>
          </template>
          <template v-else-if="formError">
            <StatusMessage
              :title="formError.title"
              :detail="formError.detail"
              :tone="formError.title === E.reloadedTitle ? 'neutral' : 'danger'"
              :live="formError.title === E.reloadedTitle ? 'polite' : 'assertive'"
            />
            <RouterLink v-if="formError.maintenance" to="/maintenance" class="txv-link">{{ E.maintenanceLink }}</RouterLink>
            <p v-if="formError.traceId" class="txv-trace num">{{ E.traceId(formError.traceId) }}</p>
          </template>
        </div>

        <!-- 보기 -->
        <template v-if="mode === 'view'">
          <div class="txv-notice" role="status">
            <template v-if="notice">
              <p class="txv-notice__title">{{ notice.title }}</p>
              <p v-if="notice.detail" class="txv-notice__detail">{{ notice.detail }}</p>
            </template>
          </div>
          <div class="txv-summary">
            <p class="txv-summary__name">{{ detail.description }}</p>
            <MoneyText class="txv-summary__amount" :amount="signedAmount(detail).value" :tone="amountTone(detail)" :show-plus="signedAmount(detail).showPlus" />
          </div>
          <dl class="txv-list">
            <div class="txv-list__row">
              <dt>{{ E.labelDate }}</dt>
              <dd class="num">{{ rowDate(detail.transactedOn) }}</dd>
            </div>
            <div class="txv-list__row">
              <dt>{{ E.labelType }}</dt>
              <dd>{{ typeLabel }}</dd>
            </div>
            <div class="txv-list__row">
              <dt>{{ E.labelCategory }}</dt>
              <dd>{{ categoryLabel(detail.category, categories) }}</dd>
            </div>
            <div class="txv-list__row">
              <dt>{{ E.labelAccount }}</dt>
              <dd :class="{ 'txv-muted': !accountEntered }">{{ accountEntered ? detail.accountName : E.notEntered }}</dd>
            </div>
            <div class="txv-list__row">
              <dt>{{ E.labelSource }}</dt>
              <dd>{{ detail.source === 'MANUAL' ? E.sourceManual : detail.source === 'CSV' ? E.sourceCsv : detail.source }}</dd>
            </div>
            <div v-if="expenseTypeLabel" class="txv-list__row" :class="{ 'txv-list__row--action': classifiable }">
              <dt>{{ E.labelExpenseType }}</dt>
              <dd class="txv-list__action">
                <span class="txv-list__value">{{ expenseTypeLabel }}</span>
                <!-- (B1) 값과 조작을 나눈다: 오른쪽 작은 보조 버튼. 보이는 글자는 [변경], 이름은 "지출 유형 변경". -->
                <button v-if="classifiable" type="button" class="txv-classify txv-change" :aria-label="E.classify" @click="startClassify">
                  {{ E.classifyShort }}
                </button>
              </dd>
            </div>
            <div v-if="analysisLabels.length > 0" class="txv-list__row">
              <dt>{{ E.labelAnalysis }}</dt>
              <dd>
                <span v-for="(a, i) in analysisLabels" :key="a" :class="{ 'txv-anomaly': a === E.anomaly }">{{ i > 0 ? ' · ' : '' }}{{ a }}</span>
              </dd>
            </div>
            <div v-if="detail.originalAmount && detail.originalCurrency" class="txv-list__row">
              <dt>{{ E.labelOriginal }}</dt>
              <dd class="num">{{ detail.originalAmount }} {{ detail.originalCurrency }}</dd>
            </div>
          </dl>
          <div v-if="!editable" class="txv-readonly">
            <p class="txv-readonly__title">{{ E.csvReadOnly }}</p>
            <p v-if="classifiable" class="txv-readonly__detail">{{ E.csvReadOnlyDetail }}</p>
          </div>
        </template>

        <!-- 수정 -->
        <form v-else-if="mode === 'edit' && form" :id="formId" class="txv-form" novalidate @submit.prevent="saveEdit">
          <fieldset class="txv-form__body" :disabled="busy || conflict !== null">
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

        <!-- 삭제 확인 -->
        <div v-else-if="mode === 'delete'" class="txv-state">
          <p class="txv-delete__detail">{{ E.deleteDetail }}</p>
          <div class="txv-similar">
            <span class="txv-similar__date num">{{ rowDate(detail.transactedOn) }}</span>
            <span class="txv-similar__name">{{ detail.description }}</span>
            <MoneyText class="txv-similar__amount" :amount="signedAmount(detail).value" :tone="amountTone(detail)" :show-plus="signedAmount(detail).showPlus" />
          </div>
        </div>

        <!-- 분류 확정 -->
        <form v-else-if="mode === 'classify'" :id="formId" class="txv-form" novalidate @submit.prevent="saveClassify">
          <!-- (B12) 바꿀 거래: 날짜·거래 유형(보조) → 거래 내용(전체 폭, 두 줄 넘으면 [전체 보기]) → 금액(한 줄, 자르지 않음). -->
          <div class="txv-target" role="group" :aria-label="E.classifyTarget">
            <span class="txv-target__info num">{{ rowDate(detail.transactedOn) }}<template v-if="rowTypeLabel(detail)"> · {{ rowTypeLabel(detail) }}</template></span>
            <p :id="`${uid}-target-name`" class="txv-target__name" :class="{ 'txv-target__name--clamped': !targetOpen }">{{ detail.description }}</p>
            <button
              v-if="targetLong"
              type="button"
              class="txv-target__more"
              :aria-expanded="targetOpen ? 'true' : 'false'"
              :aria-controls="`${uid}-target-name`"
              @click="targetOpen = !targetOpen"
            >
              {{ targetOpen ? E.classifyNameLess : E.classifyNameMore }}
            </button>
            <MoneyText class="txv-target__amount" :amount="signedAmount(detail).value" :tone="amountTone(detail)" :show-plus="signedAmount(detail).showPlus" />
          </div>
          <fieldset class="txv-classify-group" :disabled="busy || conflict !== null" :aria-describedby="classifyError ? `${uid}-classify-help ${classifyErrorId}` : `${uid}-classify-help`">
            <legend class="txv-label">{{ E.classifyLegend }}</legend>
            <p :id="`${uid}-classify-help`" class="txv-help">{{ E.classifyHelp }}</p>
            <div class="txv-seg">
              <label class="txv-seg__item" :class="{ 'txv-seg__item--on': choice === 'FIXED' }">
                <input v-model="choice" class="txv-seg__radio txv-classify-first" type="radio" :name="`${uid}-etype`" value="FIXED" @change="classifyError = null" />
                <span>{{ T.expenseTypes.FIXED }}</span>
              </label>
              <label class="txv-seg__item" :class="{ 'txv-seg__item--on': choice === 'VARIABLE' }">
                <input v-model="choice" class="txv-seg__radio" type="radio" :name="`${uid}-etype`" value="VARIABLE" @change="classifyError = null" />
                <span>{{ T.expenseTypes.VARIABLE }}</span>
              </label>
            </div>
            <p v-if="classifyError" :id="classifyErrorId" class="txv-error">{{ classifyError }}</p>
            <div class="txv-similar-opt">
              <label class="txv-check">
                <input v-model="applySimilar" type="checkbox" :aria-describedby="`${uid}-similar-help`" />
                <span>{{ E.classifySimilar }}</span>
              </label>
              <div :id="`${uid}-similar-help`" class="txv-similar-opt__help">
                <p class="txv-similar-opt__scope">{{ E.classifySimilarHelp }}</p>
                <p>{{ E.classifySimilarCount }}</p>
              </div>
            </div>
          </fieldset>
        </form>
      </template>
    </div>

    <template #footer>
      <template v-if="mode === 'loading'">
        <BaseButton variant="secondary" disabled>{{ E.close }}</BaseButton>
      </template>
      <template v-else-if="mode === 'loadError'">
        <BaseButton class="txv-close" variant="secondary" @click="emit('close')">{{ E.close }}</BaseButton>
        <BaseButton class="txv-retry" :disabled="limit.active.value" @click="load">{{ E.retry }}</BaseButton>
      </template>
      <template v-else-if="mode === 'notFound'">
        <BaseButton class="txv-close" variant="secondary" @click="emit('close')">{{ E.close }}</BaseButton>
      </template>
      <template v-else-if="mode === 'discard'">
        <BaseButton class="txv-discard-keep" variant="secondary" @click="keepEditing">{{ E.discardKeepEdit }}</BaseButton>
        <BaseButton variant="danger" @click="discardEdit">{{ discardTarget === 'close' ? E.discardYes : E.discardEditYes }}</BaseButton>
      </template>
      <template v-else-if="mode === 'edit'">
        <BaseButton variant="secondary" :disabled="busy" @click="cancelEdit">{{ E.cancel }}</BaseButton>
        <BaseButton class="txv-save" type="submit" :form="formId" :loading="saving" :disabled="blocked || !dirty">
          {{ saving ? E.saving : uncertain ? E.retry : E.saveEdit }}
        </BaseButton>
      </template>
      <template v-else-if="mode === 'delete'">
        <BaseButton class="txv-delete-cancel" variant="secondary" :disabled="busy" @click="backToView('.txv-delete')">{{ E.cancel }}</BaseButton>
        <BaseButton class="txv-delete-confirm" variant="danger" :loading="saving" :disabled="blocked" @click="confirmDelete">
          {{ saving ? E.saving : E.deleteConfirm }}
        </BaseButton>
      </template>
      <template v-else-if="mode === 'classify'">
        <BaseButton variant="secondary" :disabled="busy" @click="backToView('.txv-classify')">{{ E.cancel }}</BaseButton>
        <BaseButton class="txv-classify-save" type="submit" :form="formId" :loading="saving" :disabled="blocked">
          {{ saving ? E.saving : E.classifySave }}
        </BaseButton>
      </template>
      <template v-else-if="mode === 'view' && narrow">
        <BaseButton class="txv-close" variant="secondary" @click="emit('close')">{{ E.close }}</BaseButton>
        <BaseButton v-if="editable" class="txv-edit" @click="startEdit">{{ E.edit }}</BaseButton>
        <BaseButton v-if="editable" class="txv-delete txv-delete--sheet" variant="danger" @click="startDelete">{{ E.deleteMobile }}</BaseButton>
      </template>
      <template v-else-if="mode === 'view'">
        <BaseButton v-if="editable" class="txv-delete txv-foot-start" variant="danger" @click="startDelete">{{ E.delete }}</BaseButton>
        <BaseButton class="txv-close" variant="secondary" @click="emit('close')">{{ E.close }}</BaseButton>
        <BaseButton v-if="editable" class="txv-edit" @click="startEdit">{{ E.edit }}</BaseButton>
      </template>
    </template>
  </BaseDialog>
</template>

<style scoped>
.txv {
  display: grid;
  gap: 16px;
  min-width: 0;
  /* B1: 어절 단위로 줄을 바꾸고, 칸보다 긴 글자만 나눈다. */
  word-break: keep-all;
  overflow-wrap: break-word;
}

.txv-state {
  display: grid;
  gap: 12px;
  padding-bottom: 4px;
}

/* 점검 안내 링크: 글자 모양은 그대로 두고 누르는 높이만 44px로 넓힌다. */
.txv-link {
  display: flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-block: -4px;
  color: var(--c-link);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.txv-trace {
  color: var(--c-muted);
  font-size: var(--fs-xs);
}

.txv-notice:empty {
  display: none;
}

.txv-notice {
  display: grid;
  gap: 4px;
  padding: 12px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.txv-notice__title {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.txv-notice__detail {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

/* 거래 요약: 거래 내용(굵게)과 금액(가장 크게)을 맨 위에 두어 시선이 먼저 닿게 한다. */
.txv-summary {
  display: grid;
  gap: 4px;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--c-line);
}

.txv-summary__name {
  color: var(--c-ink);
  font-size: var(--fs-md);
  font-weight: var(--fw-semibold);
  /* (B7) 어절 단위로 줄바꿈하고, 띄어쓰기 없이 긴 글자만 칸 끝에서 나눈다. */
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.txv-summary__amount {
  font-size: 1.625rem;
  font-weight: var(--fw-bold);
  letter-spacing: -0.5px;
}

.txv-list {
  display: grid;
  margin: 0;
}

.txv-list__row {
  display: grid;
  grid-template-columns: 96px minmax(0, 1fr);
  gap: 12px;
  align-items: baseline;
  padding: 9px 0;
}

.txv-list__row dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.txv-list__row dd {
  min-width: 0;
  margin: 0;
  color: var(--c-ink);
  overflow-wrap: anywhere;
}

.txv-list__row--action {
  align-items: center;
  padding: 5px 0;
}

.txv-list__row--action dt {
  align-self: center;
}

/* (B1) 값은 왼쪽, [변경]은 오른쪽 끝. 값이 길어지면 값만 줄바꿈하고 버튼은 한 줄을 지킨다. */
.txv-list__action {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.txv-list__value {
  min-width: 0;
  overflow-wrap: anywhere;
  word-break: keep-all;
}

/* 누르는 높이 44px(글자 크기는 그대로). 하단 [수정]보다 약하게: 흰 바탕·회색 테두리. */
.txv-change {
  flex: none;
  min-height: var(--touch-min);
  padding: 0 14px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-body);
  font: inherit;
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
  cursor: pointer;
}

.txv-change:hover {
  background: var(--c-side);
}

.txv-change:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
}

.txv-muted {
  color: var(--c-muted) !important;
}

.txv-anomaly {
  color: var(--c-excess);
  font-weight: var(--fw-semibold);
}

.txv-readonly {
  display: grid;
  gap: 2px;
  padding: 12px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.txv-readonly__title {
  color: var(--c-body);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.txv-readonly__detail {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.txv-feedback {
  display: grid;
  gap: 6px;
  padding: 14px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.txv-feedback:has(> .retry-notice:first-child) {
  padding: 0;
  background: none;
}

/* 결과를 모르는 저장 뒤의 확인·바꾸기 버튼 자리 */
.txv-latest__take {
  display: grid;
  justify-items: start;
  gap: 8px;
  margin-top: 6px;
}

.txv-conflict {
  display: grid;
  gap: 4px;
  padding: 14px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.txv-conflict__title {
  color: var(--c-warn);
  font-weight: var(--fw-semibold);
}

.txv-conflict__guide {
  color: var(--c-body);
  font-size: var(--fs-sm);
}

.txv-conflict__confirm {
  color: var(--c-ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.txv-conflict__error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
}

.txv-conflict__actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
}

.txv-form {
  display: grid;
  gap: 16px;
}

.txv-form__body,
.txv-classify-group {
  display: grid;
  gap: 12px;
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 0;
}

.txv-label {
  padding: 0;
  color: var(--c-ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.txv-help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  word-break: keep-all;
  text-wrap: pretty;
}

.txv-error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
}

.txv-seg {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
}

.txv-seg__item {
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

.txv-seg__item--on {
  border-color: #d5e4f2;
  background: var(--c-select-bg);
  color: var(--c-select);
  font-weight: var(--fw-semibold);
}

.txv-seg__radio {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
  cursor: pointer;
}

.txv-seg__item:has(.txv-seg__radio:focus-visible) {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
}

.txv-check {
  display: flex;
  align-items: center;
  gap: 9px;
  min-height: var(--touch-min);
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  cursor: pointer;
}

/* (B2) 함께 적용 범위: 체크 항목 바로 아래 보조 설명(체크 상자 글자 시작선에 맞춤). */
.txv-similar-opt__help {
  display: grid;
  gap: 4px;
  padding-left: 27px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
  word-break: keep-all;
  text-wrap: pretty;
}

/* (B12) 중요한 변경 범위(파일 거래·직접 정한 거래도 바뀜)는 본문 색으로, 건수 안내는 흐린 보조 글자로 나눈다. */
.txv-similar-opt__scope {
  color: var(--c-body);
}

.txv-check input {
  width: 18px;
  height: 18px;
  margin: 0;
}

.txv-delete__detail {
  color: var(--c-body);
}

.txv-similar {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  gap: 4px 12px;
  align-items: baseline;
  padding: 12px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.txv-similar__date {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.txv-similar__name {
  min-width: 0;
  overflow-wrap: anywhere;
  word-break: keep-all;
}

/*
 * (B12) 바꿀 거래: 세로 한 줄씩. 거래 내용이 상자 전체 폭을 쓰고 금액과 다투지 않는다.
 * 배경·여백은 기존 요약 상자(txv-similar)와 같은 값(새 색·장식 없음).
 */
.txv-target {
  display: grid;
  justify-items: start;
  gap: 2px;
  padding: 12px 16px;
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
}

.txv-target__info {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.txv-target__name {
  justify-self: stretch;
  min-width: 0;
  margin: 2px 0 0;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
  word-break: keep-all;
  overflow-wrap: anywhere;
}

/* 두 줄까지만 보이고(전체 글자는 DOM·화면 낭독기에 그대로), [거래 내용 전체 보기]로 펼친다. */
.txv-target__name--clamped {
  display: -webkit-box;
  overflow: hidden;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

/* 글자 버튼(밑줄). 보이는 크기는 글자 줄이지만 누르는 영역은 위아래로 넓혀 44px 이상. */
.txv-target__more {
  position: relative;
  padding: 2px 0;
  border: 0;
  background: none;
  color: var(--c-brand);
  font: inherit;
  font-size: var(--fs-sm);
  text-decoration: underline;
  text-underline-offset: 3px;
  cursor: pointer;
}

.txv-target__more::before {
  position: absolute;
  inset: -11px -8px;
  content: '';
}

.txv-target__more:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
  border-radius: 2px;
}

.txv-target__amount {
  margin-top: 4px;
  font-weight: var(--fw-semibold);
  white-space: nowrap;
}

.txv-similar__amount {
  font-weight: var(--fw-semibold);
}

/* 보기: [삭제]는 왼쪽, [닫기]·[수정]은 오른쪽(파괴 버튼을 주 동작과 떨어뜨린다). */
.txv-foot-start {
  margin-right: auto;
}

@media (max-width: 760px) {
  .txv-foot-start {
    margin-right: 0;
  }

  /* (B5) 하단 시트에서는 정보 행 위아래 여백만 9px → 7px(행 40px → 36px). 라벨·값 정렬과 글자 크기는 그대로. */
  .txv-list__row {
    grid-template-columns: 84px minmax(0, 1fr);
    padding: 7px 0;
  }

  .txv-list__row--action {
    padding: 4px 0;
  }

  .txv-summary {
    padding-bottom: 12px;
  }

  /* 좁은 화면: 날짜·금액을 한 줄, 거래 내용을 다음 줄 전체 폭으로(금액이 거래 내용 폭을 빼앗지 않게). */
  .txv-similar {
    grid-template-columns: minmax(0, 1fr) auto;
    grid-template-areas:
      'date amount'
      'name name';
  }

  .txv-similar__date {
    grid-area: date;
  }

  .txv-similar__name {
    grid-area: name;
  }

  .txv-similar__amount {
    grid-area: amount;
  }

  /* (B3) [거래 삭제]는 [닫기][수정] 아래 한 줄 전체. 테두리 없는 붉은 글자로 위험 동작임만 드러내고 주 동작보다 약하게. */
  .dialog__foot > .txv-delete--sheet {
    flex: 1 0 100%;
    border-color: transparent;
  }

  .txv-summary__amount {
    font-size: 1.5rem;
  }
}
</style>
