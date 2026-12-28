<script setup lang="ts">
// T02 CSV 업로드·이력(P7_FINAL_UI_SPEC §5·§15.4·§15.5, API §4.1~§4.3.1).
// - 단계를 섞지 않는다: ① 파일 전송(브라우저가 실제로 보낸 바이트만 진행률로) → ② 접수됨(PENDING) → ③ 서버 처리 중(PROCESSING, 진행률 없음) → 결과.
// - 멱등 키: 제출마다 새 키. 접수 여부를 알 수 없는 실패(응답 없음·5xx)를 같은 입력으로 다시 보낼 때만 같은 키.
// - 처리 상태 확인은 useImportPolling(2초·최대 5분, 5분이 지나도 실패로 보지 않음).
// - 다시 들어오거나 새로고침했을 때 이력에 처리 중인 업로드가 있으면 상태 확인만 이어 간다(조회만, 파일을 다시 보내지 않음).
// - 이력에서 연 업로드도 같은 상태·결과 화면과 같은 확인 관리자 하나를 쓴다. 작성하던 입력은 돌아올 때까지 그대로 둔다.
// - 세션이 바뀌면 입력·전송·확인을 모두 비운다. 파일 내용을 읽지 않고, 파일 이름·값을 콘솔에 남기지 않는다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { RouterLink, onBeforeRouteLeave } from 'vue-router'
import AppIcon from '@/components/base/AppIcon.vue'
import BaseButton from '@/components/base/BaseButton.vue'
import { uploadImport, type SentBytes } from '@/api/endpoints/imports'
import { keyForSubmission, type KeyedSubmission } from '@/api/idempotency'
import type { ImportSourceType, ImportSummary } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { useRetryAfter } from '@/composables/useRetryAfter'
import { useAuthStore } from '@/stores/auth'
import { toUploadFailure } from './feedback'
import {
  convertExample,
  emptyImportForm,
  fileError,
  formatBytes,
  formatCount,
  formatRate,
  importFingerprint,
  parseRate,
  rateError,
  rateRange,
  rateToSend,
  sentPercent,
  validateImport,
  type ImportErrors,
  type ImportField,
  type ImportForm,
} from './importForm'
import ImportConfirmDialog from './ImportConfirmDialog.vue'
import ImportHistory from './ImportHistory.vue'
import ImportResult from './ImportResult.vue'
import ImportText from './ImportText.vue'
import ImportWaitNotice from './ImportWaitNotice.vue'
import RateField from './RateField.vue'
import { IMPORT_TEXT as T, SOURCE_LABEL, batchErrorText } from './texts'
import { isFinished, useImportPolling } from './useImportPolling'

const SOURCE_TYPES: ImportSourceType[] = ['DOMESTIC_CARD', 'KAGGLE_SAMPLE']

const auth = useAuthStore()
const uid = useId()
const { mode, detail, problem, wait: pollWait, checking, remaining: pollRemaining, limited: pollLimited, start, load, check, reset } = useImportPolling()
const { remaining, active: waiting, start: startWait, clear: clearWait } = useRetryAfter()

/** form: 입력·전송 / track: 접수 뒤 처리 상태와 결과 */
const stage = ref<'form' | 'track'>('form')
const form = ref<ImportForm>(emptyImportForm())
const errors = ref<ImportErrors>({})
const sending = ref(false)
const sent = ref<SentBytes | null>(null)
const duplicate = ref(false)
/** 지금 상태·결과를 보는 업로드 */
const viewing = ref<{ id: number; name: string } | null>(null)
/** 이력에서 열었거나 다시 들어와 이어 보는 업로드(방금 올린 것이면 null) */
const opened = ref<ImportSummary | null>(null)
const dragging = ref(false)
/** 여러 파일을 놓아 선택이 비워진 상태. 다시 고를 때까지 그 이유를 보여 준다. */
const droppedMany = ref(false)

interface FormFailure {
  title: string
  details: string[]
  traceId: string | null
  maintenance: boolean
  /** 접수 여부를 알 수 없어 같은 요청으로 다시 보낼 수 있음 */
  retryable: boolean
  /** 먼저 올린 업로드가 처리 중이라 접수되지 않음 */
  inProgress?: boolean
}
const failure = ref<FormFailure | null>(null)

/** 업로드 전 확인 대화상자에 보여 준 내용. 확인하면 이 값을 그대로 보낸다. */
interface Upload {
  file: File
  sourceType: ImportSourceType
  exchangeRate: string | null
}
const confirming = ref<Upload | null>(null)
const wait = ref<{ title: string; initialSeconds: number | null } | null>(null)

const history = ref<InstanceType<typeof ImportHistory> | null>(null)
const root = ref<HTMLElement | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)
const progressBox = ref<HTMLElement | null>(null)
const feedbackBox = ref<HTMLElement | null>(null)
const heading = ref<HTMLElement | null>(null)

let submission: KeyedSubmission | null = null
let controller: AbortController | null = null
let seq = 0
let disposed = false

const percent = computed(() => (sent.value ? sentPercent(sent.value.loaded, sent.value.total) : null))
const allSent = computed(() => sent.value !== null && sent.value.total !== null && sent.value.loaded >= sent.value.total)
const isKaggle = computed(() => form.value.sourceType === 'KAGGLE_SAMPLE')
/** 입력란 아래에 보여 줄 환율. 올바른 값일 때만 있다. */
const rateNow = computed(() => (isKaggle.value ? parseRate(form.value.exchangeRate) : null))

interface TrackText {
  title: string
  details: string[]
  tone: 'plain' | 'warn' | 'danger'
}

/** 저장이 끝났지만 확인할 것이 있을 때 제목 바로 아래에 보이는 건수. 서버 값 그대로이며 오류와 경고를 더하지 않는다. */
const notices = computed<string[]>(() => {
  const d = detail.value
  if (mode.value !== 'done' || d?.status !== 'COMPLETED') return []
  return [
    ...(d.failedCount > 0 ? [T.failedNotice(formatCount(d.failedCount))] : []),
    ...(d.warningCount > 0 ? [T.warningNotice(formatCount(d.warningCount))] : []),
  ]
})

const inProgressText = computed<TrackText>(() =>
  (detail.value ?? opened.value)?.status === 'PROCESSING'
    ? { title: T.processingTitle, details: [T.processingDetail, T.leaveOk], tone: 'plain' }
    : { title: T.pendingTitle, details: [T.pendingDetail, T.leaveOk], tone: 'plain' },
)

/** 처리 상태·결과 화면의 제목과 설명. 서버 상태와 자동 확인 상태를 구분한다. */
const track = computed<TrackText>(() => {
  const d = detail.value
  const p = problem.value
  if (mode.value === 'done' && d) {
    if (d.status === 'FAILED') return { title: T.failedTitle, details: [batchErrorText(d.errorMessage)], tone: 'danger' }
    if (duplicate.value) return { title: T.duplicateTitle, details: [T.duplicateDetail], tone: 'plain' }
    if (d.insertedCount > 0) return { title: T.savedTitle(formatCount(d.insertedCount)), details: [], tone: 'plain' }
    return { title: T.nothingNewTitle, details: d.failedCount === 0 && d.skippedDuplicateCount > 0 ? [T.nothingNewDetail] : [], tone: 'plain' }
  }
  // 서버 대기 시간이 남아 있으면 다시 확인할 수 있는 때를 대기 안내가 알려 준다.
  if (mode.value === 'expired') {
    return { title: T.expiredTitle, details: [T.expiredDetail, T.expiredNotFailed, ...(pollLimited.value ? [] : [T.expiredAction])], tone: 'warn' }
  }
  if (mode.value === 'stopped') {
    if (p?.kind === 'notFound') return { title: T.notFoundTitle, details: [], tone: 'warn' }
    const reason = p?.message ? [p.message] : []
    if (opened.value && busy.value) return isFinished(opened.value) ? { title: T.resultLoading, details: [], tone: 'plain' } : inProgressText.value
    if (opened.value && isFinished(opened.value)) return { title: T.resultLoadFailed, details: reason, tone: 'warn' }
    if (duplicate.value) return { title: T.duplicateTitle, details: p || pollWait.value ? [T.resultFailedTitle, ...reason] : [], tone: 'plain' }
    return { title: T.stoppedTitle, details: [...reason, T.stoppedDetail], tone: 'warn' }
  }
  return inProgressText.value
})

const busy = computed(() => mode.value === 'auto' || (mode.value === 'stopped' && checking.value && !problem.value && !pollWait.value))
const recheckable = computed(() => (mode.value === 'expired' || mode.value === 'stopped') && problem.value?.kind !== 'notFound')
const succeeded = computed(() => mode.value === 'done' && detail.value?.status === 'COMPLETED')

/** 화면 낭독기용 상태(제목이 바뀔 때만 읽힌다). 전송 바이트는 넣지 않는다(계속 읽히지 않게). */
const announce = computed(() => {
  if (stage.value === 'track') return [track.value.title, ...notices.value].join(' ')
  if (!sending.value) return ''
  return allSent.value ? `${T.sentTitle} ${T.sentDetail}` : T.sendingTitle
})

function clearFeedback(): void {
  failure.value = null
  wait.value = null
  clearWait()
}

// 입력이 바뀌면 이전 제출의 실패 안내는 더 맞지 않는다. 대기 시간(Retry-After)은 그대로 지킨다.
function setType(v: ImportSourceType): void {
  form.value.sourceType = v
  delete errors.value.sourceType
  delete errors.value.exchangeRate
  failure.value = null
}

function setRate(v: string | undefined): void {
  // 쉼표만 넣거나 뺀 것은 바꾼 것이 아니다(업로드 결과 안내를 지우지 않는다).
  const before = parseRate(form.value.exchangeRate)
  form.value.exchangeRate = v ?? ''
  if (before !== null && before === parseRate(form.value.exchangeRate)) return
  delete errors.value.exchangeRate
  failure.value = null
}

/** 입력을 마치면 형식 오류를 바로 알린다(비어 있으면 제출할 때 알린다). */
function onRateLeave(): void {
  if (!isKaggle.value || form.value.exchangeRate.trim() === '') return
  const e = rateError(form.value.exchangeRate)
  if (e) errors.value.exchangeRate = e
}

function setFile(file: File): void {
  form.value.file = file
  droppedMany.value = false
  const e = fileError(file)
  if (e) errors.value.file = e
  else delete errors.value.file
  failure.value = null
}

function onPick(e: Event): void {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (file) setFile(file)
  // 같은 파일을 고쳐서 다시 골라도 change가 일어나게 비운다. 선택한 파일은 form에 있다.
  input.value = ''
}

function hasFiles(e: DragEvent): boolean {
  return Array.from(e.dataTransfer?.types ?? []).includes('Files')
}

function onDragOver(e: DragEvent): void {
  if (hasFiles(e) && !sending.value) dragging.value = true
}

function onDragLeave(e: DragEvent): void {
  const to = e.relatedTarget
  if (!(to instanceof Node) || !(e.currentTarget as HTMLElement).contains(to)) dragging.value = false
}

function onDrop(e: DragEvent): void {
  dragging.value = false
  if (sending.value || !hasFiles(e)) return
  const files = e.dataTransfer?.files
  if (!files || files.length === 0) return
  // 여러 개를 놓으면 먼저 고른 파일도 비운다. 남겨 두면 오류가 보이는데도 이전 파일이 전송될 수 있다.
  if (files.length > 1) {
    form.value.file = null
    droppedMany.value = true
    errors.value.file = T.oneFileOnly
    failure.value = null
    return
  }
  setFile(files[0]!)
}

/** 놓을 자리를 벗어나 놓아도 브라우저가 파일을 열며 화면을 떠나지 않게 한다. */
function blockFileOpen(e: DragEvent): void {
  if (hasFiles(e)) e.preventDefault()
}

async function focusField(field: ImportField): Promise<void> {
  await nextTick()
  if (field === 'file') fileInput.value?.focus()
  else root.value?.querySelector<HTMLInputElement>(`input[name="${field}"]`)?.focus()
}

async function submit(): Promise<void> {
  if (sending.value || waiting.value) return
  errors.value = validateImport(form.value)
  if (droppedMany.value) errors.value.file = T.oneFileOnly
  const bad = (['sourceType', 'exchangeRate', 'file'] as const).find((f) => errors.value[f])
  if (bad) {
    clearFeedback()
    return focusField(bad)
  }
  const { file, sourceType } = form.value
  if (!file || !sourceType) return
  const upload = { file, sourceType, exchangeRate: rateToSend(form.value) }
  // 결과를 알 수 없는 업로드를 [다시 시도]하면 이미 확인한 같은 내용이므로 다시 묻지 않는다.
  if (failure.value?.retryable) return send(upload)
  confirming.value = upload
}

/** 확인한 내용을 보낸다. 확인 대화상자의 [업로드]와, 결과를 알 수 없는 업로드의 [다시 시도]만 부른다. */
async function send({ file, sourceType, exchangeRate }: Upload): Promise<void> {
  if (sending.value || waiting.value) return
  confirming.value = null
  submission = keyForSubmission(submission, importFingerprint(file, sourceType, exchangeRate))
  const my = ++seq
  const ctl = new AbortController()
  controller = ctl
  clearFeedback()
  sent.value = null
  sending.value = true
  void nextTick(() => progressBox.value?.focus({ preventScroll: true }))
  try {
    const result = await uploadImport({ file, sourceType, exchangeRate }, submission.key, {
      signal: ctl.signal,
      onSent: (s) => {
        if (my === seq) sent.value = s
      },
    })
    if (disposed || my !== seq) return
    submission = null
    sending.value = false
    duplicate.value = result.kind === 'duplicate'
    // 접수가 끝난 파일은 비운다. 돌아왔을 때 같은 파일이 다시 전송되지 않게 한다.
    viewing.value = { id: result.importId, name: file.name }
    opened.value = null
    form.value = emptyImportForm()
    stage.value = 'track'
    if (result.kind === 'duplicate') void load(result.importId)
    else {
      start(result.importId)
      history.value?.expect(result.importId)
    }
    await nextTick()
    heading.value?.focus()
  } catch (e) {
    if (disposed || my !== seq) return
    sending.value = false
    await showFailure(e)
  }
}

async function showFailure(e: unknown): Promise<void> {
  const f = toUploadFailure(e)
  if (f.kind === 'ignore') return
  // 서버가 접수하지 않은 것이 분명한 실패에는 키가 남지 않는다. 다음 제출은 새 키로 한다.
  if (f.kind !== 'unknown') submission = null
  const plain = { traceId: null, maintenance: false, retryable: false }
  switch (f.kind) {
    case 'field':
      errors.value = { [f.field]: f.message }
      return focusField(f.field)
    case 'wait':
      startWait(f.seconds)
      wait.value = { title: f.message, initialSeconds: f.seconds }
      break
    case 'inProgress':
      failure.value = { ...plain, title: T.inProgressTitle, details: [T.inProgressDetail], inProgress: true }
      void history.value?.refresh()
      break
    case 'maintenance':
      failure.value = { ...plain, title: T.uploadFailedTitle, details: [f.message], maintenance: true }
      break
    case 'unknown':
      failure.value = { ...plain, title: T.unknownTitle, details: [...(f.message ? [f.message] : []), T.unknownDetail, T.unknownAction], traceId: f.traceId, retryable: true }
      break
    case 'keyReused':
      failure.value = { ...plain, title: T.uploadFailedTitle, details: [f.message] }
      break
    case 'message':
      failure.value = { ...plain, title: T.uploadFailedTitle, details: [f.message], traceId: f.traceId }
  }
  await nextTick()
  // 전송 안내에 있던 포커스가 사라졌을 때만 옮긴다.
  if (document.activeElement === document.body) feedbackBox.value?.focus({ preventScroll: true })
}

/** [다시 확인]이 사라지거나(자동 확인 재개·결과 도착) 대기 시간으로 비활성이 되어 포커스를 잃으면 제목으로 옮긴다. */
watch([mode, pollLimited, busy], async ([, limited], [before, wasLimited, wasBusy]) => {
  // 이력을 열자마자 온 첫 응답은 사용자가 누른 버튼이 없으므로 포커스를 가져오지 않는다.
  if (wasBusy && before === 'stopped') return
  if (before !== 'expired' && before !== 'stopped' && !(limited && !wasLimited)) return
  await nextTick()
  const active = document.activeElement
  if (disposed || stage.value !== 'track') return
  if (active === document.body || active?.matches('.imp__buttons button:disabled')) heading.value?.focus({ preventScroll: true })
})

async function showHeading(): Promise<void> {
  await nextTick()
  heading.value?.focus({ preventScroll: true })
  heading.value?.scrollIntoView?.({ block: 'nearest' })
}

/** 이력의 업로드를 연다. 조회만 한다. 이미 보고 있는 업로드면 다시 요청하지 않는다. */
function openImport(item: ImportSummary): void {
  if (sending.value) return
  if (stage.value === 'form' || viewing.value?.id !== item.importId) showImport(item)
  void showHeading()
}

function showImport(item: ImportSummary): void {
  duplicate.value = false
  opened.value = item
  viewing.value = { id: item.importId, name: item.originalFilename }
  stage.value = 'track'
  void load(item.importId)
}

/** 화면에 들어와 이력을 처음 받았을 때 처리 중인 업로드가 있으면 이어서 확인한다. 이미 입력을 시작했으면 화면을 바꾸지 않는다. */
async function resume(active: ImportSummary | null): Promise<void> {
  const f = form.value
  if (!active || stage.value !== 'form' || sending.value || submission || f.sourceType || f.file || droppedMany.value) return
  const inside = !!root.value?.querySelector('form')?.contains(document.activeElement)
  showImport(active)
  if (inside) await showHeading()
}

/** 이력에서 연 업로드를 닫고 작성하던 입력으로 돌아간다. 포커스는 열었던 이력 항목으로 돌려준다. */
async function back(): Promise<void> {
  const id = viewing.value?.id
  stage.value = 'form'
  opened.value = null
  viewing.value = null
  reset()
  await nextTick()
  if (id !== undefined) history.value?.focusItem(id)
}

function resetAll(): void {
  seq += 1
  controller?.abort()
  controller = null
  submission = null
  stage.value = 'form'
  form.value = emptyImportForm()
  errors.value = {}
  sending.value = false
  sent.value = null
  duplicate.value = false
  opened.value = null
  viewing.value = null
  dragging.value = false
  droppedMany.value = false
  confirming.value = null
  clearFeedback()
  reset()
}

async function another(): Promise<void> {
  resetAll()
  await focusField('sourceType')
}

function onBeforeUnload(e: BeforeUnloadEvent): void {
  if (sending.value) e.preventDefault()
}

const SYSTEM_PATHS = new Set(['/login', '/verify-required', '/maintenance'])
onBeforeRouteLeave((to) => {
  if (!sending.value || !auth.isAuthenticated || SYSTEM_PATHS.has(to.path)) return true
  return window.confirm(T.leaveConfirm)
})

const offSession = onSessionEnd(resetAll)

onMounted(() => {
  window.addEventListener('beforeunload', onBeforeUnload)
  window.addEventListener('dragover', blockFileOpen)
  window.addEventListener('drop', blockFileOpen)
})

onBeforeUnmount(() => {
  disposed = true
  seq += 1
  controller?.abort()
  offSession()
  window.removeEventListener('beforeunload', onBeforeUnload)
  window.removeEventListener('dragover', blockFileOpen)
  window.removeEventListener('drop', blockFileOpen)
})
</script>

<template>
  <div ref="root" class="imp">
    <p role="status" class="visually-hidden">{{ announce }}</p>

    <template v-if="stage === 'form'">
      <p class="imp__intro"><ImportText :text="T.intro" /></p>
      <form class="card imp__form" novalidate :aria-label="T.formLabel" @submit.prevent="submit">
        <fieldset class="imp__body" :disabled="sending">
          <section class="imp__section" :aria-labelledby="`${uid}-type`">
            <h2 :id="`${uid}-type`" class="imp__section-title">{{ T.sectionType }}</h2>
            <div class="imp__fields">
              <fieldset class="imp__choice">
                <legend class="visually-hidden">{{ T.typeLegend }}</legend>
                <div class="imp__options">
                  <label v-for="v in SOURCE_TYPES" :key="v" class="imp__option">
                    <input
                      type="radio"
                      name="sourceType"
                      :value="v"
                      :checked="form.sourceType === v"
                      :aria-invalid="errors.sourceType ? 'true' : undefined"
                      :aria-describedby="errors.sourceType ? `${uid}-type-error` : form.sourceType === v ? `${uid}-type-help` : undefined"
                      @change="setType(v)"
                    />
                    <span>{{ SOURCE_LABEL[v] }}</span>
                  </label>
                </div>
                <p v-if="errors.sourceType" :id="`${uid}-type-error`" class="imp__error">{{ errors.sourceType }}</p>
                <div v-if="form.sourceType" :id="`${uid}-type-help`" class="imp__spec">
                  <p class="imp__spec-title">{{ T.columnsTitle }}</p>
                  <p><ImportText :text="`${T.columnsOrder} ${T.columnsOnly}`" /></p>
                  <ol class="imp__columns">
                    <li v-for="(c, i) in T.columns[form.sourceType]" :key="c">
                      <span class="imp__column-no num" aria-hidden="true">{{ i + 1 }}</span>{{ c }}
                    </li>
                  </ol>
                </div>
              </fieldset>
              <RateField
                class="imp__rate"
                :model-value="isKaggle ? form.exchangeRate : ''"
                :label="T.rate"
                :help="isKaggle ? T.rateHelp : T.rateDisabledHelp"
                :error="errors.exchangeRate ?? null"
                :disabled="!isKaggle"
                :required="isKaggle"
                @update:model-value="setRate"
                @leave="onRateLeave"
              >
                <div v-if="rateNow" class="imp__rate-now">
                  <p class="num">{{ T.rateNow(formatRate(rateNow)) }}</p>
                  <p class="num">{{ T.exampleNow(convertExample(rateNow)) }}</p>
                  <p v-if="rateRange(rateNow) !== 'usual'" class="imp__rate-warn" role="status">{{ rateRange(rateNow) === 'low' ? T.rateLow : T.rateHigh }}</p>
                </div>
              </RateField>
            </div>
          </section>

          <section class="imp__section" :aria-labelledby="`${uid}-file`">
            <h2 :id="`${uid}-file`" class="imp__section-title">{{ T.sectionFile }}</h2>
            <div class="imp__file">
              <div
                class="imp__drop"
                :class="{ 'imp__drop--filled': !!form.file, 'imp__drop--over': dragging, 'imp__drop--error': !!errors.file }"
                @dragover="onDragOver"
                @dragleave="onDragLeave"
                @drop="onDrop"
              >
                <AppIcon name="ledger" class="imp__file-icon" />
                <p class="imp__picked">
                  <template v-if="form.file">
                    <span class="imp__name">{{ form.file.name }}</span>
                    <span class="imp__size num">{{ T.fileSize(formatBytes(form.file.size)) }}</span>
                  </template>
                  <template v-else>
                    <span class="imp__none">{{ T.noFile }}</span>
                    <span class="imp__drag-hint">{{ T.dragHint }}</span>
                  </template>
                </p>
                <span class="imp__pick">
                  <input
                    :id="`${uid}-input`"
                    ref="fileInput"
                    class="imp__input"
                    type="file"
                    accept=".csv"
                    :aria-invalid="errors.file ? 'true' : undefined"
                    :aria-describedby="errors.file ? `${uid}-file-error ${uid}-file-help` : `${uid}-file-help`"
                    @change="onPick"
                  />
                  <label class="imp__button" :for="`${uid}-input`">{{ form.file ? T.changeFile : T.pickFile }}</label>
                </span>
              </div>
              <p v-if="errors.file" :id="`${uid}-file-error`" class="imp__error" role="alert">{{ errors.file }}</p>
              <p :id="`${uid}-file-help`" class="imp__help">{{ T.fileHelp }}</p>
            </div>
          </section>
        </fieldset>

        <div class="imp__actions">
          <div v-if="sending" key="progress" ref="progressBox" class="imp__progress" tabindex="-1">
            <p class="imp__state-title">{{ allSent ? T.sentTitle : T.sendingTitle }}</p>
            <p class="imp__state-detail">{{ allSent ? T.sentDetail : T.sendingDetail }}</p>
            <template v-if="sent && !allSent">
              <div
                v-if="percent !== null"
                class="imp__bar"
                role="progressbar"
                :aria-label="T.progressLabel"
                aria-valuemin="0"
                aria-valuemax="100"
                :aria-valuenow="percent"
              >
                <span class="imp__bar-fill" :style="{ width: `${percent}%` }" />
              </div>
              <p class="imp__sent num">
                <strong v-if="percent !== null">{{ percent }}%</strong>
                <span>{{ formatBytes(sent.loaded) }}<template v-if="sent.total !== null"> / {{ formatBytes(sent.total) }}</template></span>
              </p>
            </template>
          </div>
          <div v-else-if="wait || failure" key="feedback" ref="feedbackBox" class="imp__feedback" tabindex="-1">
            <ImportWaitNotice v-if="wait" :subject="T.uploadFailedTitle" :message="wait.title" :remaining="remaining" :initial-seconds="wait.initialSeconds" :ready="T.uploadReady" />
            <template v-if="failure">
              <div role="alert" class="imp__failure">
                <p class="imp__failure-title">{{ failure.title }}</p>
                <p v-for="(d, i) in failure.details" :key="i" class="imp__state-detail"><ImportText :text="d" /></p>
              </div>
              <RouterLink v-if="failure.maintenance" to="/maintenance" class="imp__link">{{ T.maintenanceLink }}</RouterLink>
              <BaseButton v-if="failure.inProgress && history?.active" class="imp__link" variant="link" @click="openImport(history.active)">{{ T.toActive }}</BaseButton>
              <p v-if="failure.traceId" class="imp__trace num">{{ T.traceId(failure.traceId) }}</p>
            </template>
          </div>
          <BaseButton class="imp__submit" type="submit" :loading="sending" :disabled="waiting">
            {{ failure?.retryable ? T.retry : T.submit }}
          </BaseButton>
        </div>
      </form>
    </template>

    <section v-else class="card imp__track" :aria-labelledby="`${uid}-track`">
      <div class="imp__state">
        <h2 :id="`${uid}-track`" ref="heading" class="imp__track-title" :class="`imp__track-title--${track.tone}`" tabindex="-1">
          <span v-if="busy" class="imp__spinner" aria-hidden="true" />
          <span><ImportText :text="track.title" /></span>
        </h2>
        <p v-for="(d, i) in track.details" :key="i" class="imp__state-detail"><ImportText :text="d" /></p>
        <ul v-if="notices.length > 0" class="imp__notices">
          <li v-for="n in notices" :key="n">{{ n }}</li>
        </ul>
        <RouterLink v-if="problem?.kind === 'maintenance'" to="/maintenance" class="imp__link">{{ T.maintenanceLink }}</RouterLink>
        <p v-if="problem?.traceId" class="imp__trace num">{{ T.traceId(problem.traceId) }}</p>
      </div>
      <ImportWaitNotice
        v-if="pollWait"
        :subject="mode === 'stopped' ? undefined : T.stoppedTitle"
        :message="pollWait.title"
        :remaining="pollRemaining"
        :initial-seconds="pollWait.initialSeconds"
        :label="mode === 'auto' ? T.nextCheckLabel : T.recheckLabel"
        :ready="mode === 'stopped' ? T.recheckReady : undefined"
      />

      <ImportResult v-if="mode === 'done' && detail" :detail="detail" />
      <dl v-else-if="viewing" class="imp__file-info">
        <dt>{{ T.infoFile }}</dt>
        <dd>{{ viewing.name }}</dd>
      </dl>

      <div v-if="opened" class="imp__buttons">
        <BaseButton variant="secondary" @click="back">{{ T.back }}</BaseButton>
        <BaseButton v-if="recheckable && !busy" :disabled="pollLimited" :aria-disabled="checking ? 'true' : undefined" @click="check">
          {{ checking ? T.rechecking : T.recheck }}
        </BaseButton>
        <RouterLink v-else-if="succeeded" to="/transactions" class="imp__button imp__button--primary">{{ T.toTransactions }}</RouterLink>
      </div>
      <div v-else-if="!busy" class="imp__buttons">
        <template v-if="recheckable">
          <RouterLink to="/transactions" class="imp__button">{{ T.toTransactions }}</RouterLink>
          <BaseButton :disabled="pollLimited" :aria-disabled="checking ? 'true' : undefined" @click="check">
            {{ checking ? T.rechecking : T.recheck }}
          </BaseButton>
        </template>
        <template v-else-if="succeeded">
          <BaseButton variant="secondary" @click="another">{{ T.another }}</BaseButton>
          <RouterLink to="/transactions" class="imp__button imp__button--primary">{{ T.toTransactions }}</RouterLink>
        </template>
        <BaseButton v-else @click="another">{{ T.again }}</BaseButton>
      </div>
    </section>

    <ImportConfirmDialog
      v-if="confirming"
      :file-name="confirming.file.name"
      :source-type="confirming.sourceType"
      :rate="confirming.exchangeRate"
      :return-focus="() => root?.querySelector<HTMLElement>('.imp__submit')"
      @close="confirming = null"
      @confirm="confirming && send(confirming)"
    />

    <ImportHistory ref="history" :latest="detail" :viewing-id="viewing?.id ?? null" :disabled="sending" @open="openImport" @ready="resume" />
  </div>
</template>

<style scoped>
.imp {
  display: grid;
  gap: 20px;
  min-width: 0;
  word-break: keep-all;
  overflow-wrap: anywhere;
  /* 마지막 줄에 낱말 하나만 남지 않게 한다(지원하지 않는 브라우저는 보통 줄바꿈). */
  text-wrap: pretty;
}

.imp__intro {
  color: var(--c-muted);
}

.imp__form {
  padding: 8px 32px 32px;
}

.imp__body {
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 0;
}

.imp__section {
  display: grid;
  grid-template-columns: 220px minmax(0, 1fr);
  gap: 24px;
  padding: 28px 0;
  border-bottom: 1px solid var(--c-line);
}

.imp__section-title {
  padding-top: 2px;
  font-size: var(--fs-lg);
  font-weight: var(--fw-bold);
}

.imp__fields {
  display: grid;
  gap: 22px;
  min-width: 0;
}

.imp__choice {
  display: grid;
  gap: 8px;
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 0;
}

.imp__options {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 36px;
}

.imp__option {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  min-height: var(--touch-min);
  color: var(--c-body);
  font-size: var(--fs-md);
  white-space: nowrap;
  cursor: pointer;
}

.imp__option input {
  width: 20px;
  height: 20px;
  margin: 0;
  accent-color: var(--c-brand);
  cursor: pointer;
}

.imp__help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

/* 필수 항목 안내: 입력란(흰 바탕·테두리)과 구분되게 옅은 바탕만 쓴다. */
.imp__spec {
  display: grid;
  gap: 4px;
  min-width: 0;
  margin-top: 4px;
  padding: 16px;
  border-radius: var(--radius-control);
  background: var(--c-side);
  color: var(--c-body);
  font-size: var(--fs-sm);
}

.imp__spec-title {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.imp__columns {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 20px;
  margin: 8px 0 0;
  padding: 0;
  list-style: none;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.imp__columns li {
  display: inline-flex;
  gap: 6px;
}

.imp__column-no {
  color: var(--c-muted);
  font-weight: var(--fw-regular);
}

.imp__error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
}

.imp__rate {
  max-width: 340px;
}

.imp__rate-now {
  display: grid;
  gap: 2px;
  margin-top: 6px;
  color: var(--c-body);
  font-size: var(--fs-sm);
}

.imp__rate-warn {
  color: var(--c-warn);
  font-weight: var(--fw-semibold);
}

.imp__file {
  display: grid;
  gap: 8px;
  min-width: 0;
}

.imp__drop {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 14px 12px;
  min-width: 0;
  padding: 16px;
  border: 1px dashed var(--c-muted);
  border-radius: var(--radius-control);
}

/* 파일을 놓을 수 있는 빈 자리는 점선, 파일이 들어 있으면 입력란과 같은 실선 */
.imp__drop--filled {
  border: 1px solid var(--c-input);
}

.imp__file-icon {
  color: var(--c-muted);
}

.imp__drop--filled .imp__file-icon {
  color: var(--c-brand);
}

.imp__drop--error {
  border-color: var(--c-danger);
}

.imp__drop--over {
  border-color: var(--c-brand);
  background: var(--c-select-bg);
}

.imp__picked {
  display: grid;
  gap: 2px;
  min-width: 0;
}

.imp__none {
  color: var(--c-body);
}

.imp__name {
  min-width: 0;
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.imp__size,
.imp__drag-hint {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

/* 실제 파일 입력은 버튼 모양 라벨 위에 겹쳐 두고 보이지 않게 한다(키보드·낭독기는 원래 입력을 그대로 쓴다). */
.imp__pick {
  position: relative;
  flex: none;
}

.imp__input {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
  pointer-events: none;
}

.imp__input:focus-visible + .imp__button {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
}

.imp__button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: var(--touch-min);
  padding: 10px 19px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-body);
  font-weight: var(--fw-semibold);
  text-align: center;
  text-decoration: none;
  white-space: nowrap;
  cursor: pointer;
}

.imp__button--primary {
  border-color: transparent;
  background: var(--c-brand);
  color: #fff;
}

.imp__body:disabled .imp__button,
.imp__body:disabled .imp__option,
.imp__body:disabled .imp__option input {
  color: var(--c-muted);
  cursor: not-allowed;
}

/* 건너뛴 행·확인할 항목 건수. 넓으면 한 줄, 좁으면 줄을 바꾼다. */
.imp__notices {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 20px;
  margin: 0;
  padding: 0;
  color: var(--c-warn);
  font-weight: var(--fw-semibold);
  list-style: none;
}

/* 버튼은 오른쪽 끝, 전송·실패 안내는 입력란 열에 맞춘다(내 재무정보와 같은 배치). */
.imp__actions {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 16px 24px;
  align-items: end;
  padding: 24px 0 0 244px;
}

.imp__progress,
.imp__feedback {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.imp__progress:focus,
.imp__feedback:focus {
  outline: none;
}

.imp__submit {
  grid-column: 2;
}

.imp__failure {
  display: grid;
  gap: 4px;
}

.imp__failure-title {
  color: var(--c-danger);
  font-weight: var(--fw-semibold);
}

.imp__state-title {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.imp__state-detail {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.imp__bar {
  height: 8px;
  margin-top: 8px;
  overflow: hidden;
  border-radius: 4px;
  background: var(--c-line);
}

.imp__bar-fill {
  display: block;
  height: 100%;
  background: var(--c-brand);
}

.imp__sent {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.imp__sent strong {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.imp__link {
  justify-self: start;
  font-size: var(--fs-sm);
}

/* 점검 안내 링크: 글자 모양은 그대로 두고 누르는 높이만 44px로 넓힌다. */
a.imp__link {
  display: flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-block: -4px;
  scroll-margin-block: calc(var(--mobile-topbar-h) + 8px) calc(var(--bottom-nav-h) + 16px + env(safe-area-inset-bottom));
}

.imp__trace {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.imp__track {
  display: grid;
  gap: 24px;
  padding: 32px;
}

.imp__state {
  display: grid;
  gap: 6px;
}

.imp__track-title {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: var(--fs-xl);
  font-weight: var(--fw-bold);
  /* 이력에서 열었을 때 카드 윗선까지 보이게 한다(카드 안쪽 여백 + 16px). */
  scroll-margin-top: 48px;
}

.imp__track-title:focus {
  outline: none;
}

.imp__track-title--warn {
  color: var(--c-warn);
}

.imp__track-title--danger {
  color: var(--c-danger);
}

.imp__spinner {
  flex: none;
  width: 18px;
  height: 18px;
  border: 2px solid var(--c-line);
  border-top-color: var(--c-brand);
  border-radius: 50%;
  animation: imp-spin 0.9s linear infinite;
}

@keyframes imp-spin {
  to {
    transform: rotate(360deg);
  }
}

.imp__file-info {
  display: grid;
  grid-template-columns: 104px minmax(0, 1fr);
  gap: 12px;
  margin: 0;
}

.imp__file-info dt {
  color: var(--c-muted);
}

.imp__file-info dd {
  margin: 0;
  color: var(--c-ink);
}

.imp__buttons {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
}

@media (max-width: 1150px) {
  .imp__form {
    padding: 4px 24px 24px;
  }

  .imp__section {
    grid-template-columns: minmax(0, 1fr);
    gap: 16px;
    padding: 24px 0;
  }

  .imp__actions {
    padding-left: 0;
  }

  .imp__track {
    padding: 24px;
  }

  .imp__track-title {
    scroll-margin-top: 40px;
  }
}

@media (max-width: 760px) {
  .imp__form {
    padding: 0 18px 20px;
  }

  .imp__section {
    padding: 22px 0;
  }

  .imp__rate {
    max-width: none;
  }

  .imp__drop {
    grid-template-columns: auto minmax(0, 1fr);
    padding: 14px;
  }

  /* 손으로 쓰는 좁은 화면에는 끌어다 놓기 안내가 필요 없다. */
  .imp__drag-hint {
    display: none;
  }

  .imp__pick {
    grid-column: 1 / -1;
  }

  .imp__pick .imp__button {
    width: 100%;
  }

  .imp__actions {
    grid-template-columns: minmax(0, 1fr);
    padding-top: 20px;
  }

  .imp__submit {
    grid-column: 1;
    width: 100%;
  }

  .imp__track {
    padding: 22px 18px;
  }

  .imp__track-title {
    font-size: 20px;
    scroll-margin-top: calc(var(--mobile-topbar-h) + 34px);
  }

  .imp__file-info {
    grid-template-columns: 84px minmax(0, 1fr);
  }

  .imp__buttons > * {
    flex: 1 1 0;
    min-width: 0;
    padding-inline: 8px;
  }
}
</style>
