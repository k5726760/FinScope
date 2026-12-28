<script setup lang="ts">
// F01 내 재무정보(확정 시안 06·21, P7_FINAL_UI_SPEC D3·§6.8·§15 P7-4). GET·PUT /api/v1/me/financial-profile만 부른다.
// - 404 RESOURCE_NOT_FOUND = 아직 등록하지 않음 → 최초 등록 폼(If-Match 없이 PUT → 201).
// - 수정은 서버 ETag 원문을 If-Match로 보낸다(→ 200). 409는 덮어쓰지 않고 입력값을 유지한 채 [최신 내용 불러오기]를 안내하며,
//   입력값을 버리기 전에 확인한다(P7_UI_DESIGN §13).
// - 저장 성공은 서버의 성공 응답(201·200 + 계약에 맞는 본문 + ETag)으로만 판단하고, 화면 값은 서버 응답으로 다시 채운다.
// - 금융 값을 계산하지 않는다. 세션 세대가 바뀌면 상태를 비우고 늦은 응답은 버린다. 값을 콘솔에 남기지 않는다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { RouterLink, onBeforeRouteLeave } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import RetryAfterNotice from '@/components/base/RetryAfterNotice.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { fetchProfile, saveProfile, type ProfileResult } from '@/api/endpoints/profile'
import type { ProfileResponse, WorkDay } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { useRetryAfter } from '@/composables/useRetryAfter'
import { useAuthStore } from '@/stores/auth'
import MoneyInput from './MoneyInput.vue'
import { toFinanceFeedback, type FinanceFeedback } from './feedback'
import { kstToday } from './kstDate'
import {
  PROFILE_FIELDS,
  REGULAR_CYCLES,
  WORK_DAY_LABEL,
  WORK_DAY_ORDER,
  changeIncome,
  emptyForm,
  formFromProfile,
  labelFor,
  payCycleOf,
  sameForm,
  sortWorkDays,
  toRequest,
  validateForm,
  visibleFields,
  type FieldErrors,
  type IncomeKind,
  type ProfileField,
  type ProfileForm,
  type RegularCycle,
} from './profileForm'
import { FINANCE_TEXT as T, FINANCE_VALIDATION } from './texts'

const auth = useAuthStore()

type Phase = 'loading' | 'error' | 'ready'
type Conflict = null | 'open' | 'confirm' | 'reloading'

const phase = ref<Phase>('loading')
const showLoading = ref(false)
const mode = ref<'create' | 'edit'>('create')
const form = ref<ProfileForm>(emptyForm())
const baseline = ref<ProfileForm>(emptyForm())
const etag = ref<string | null>(null)
const profile = ref<ProfileResponse | null>(null)
const errors = ref<FieldErrors>({})
const loadError = ref<{ message: string; traceId: string | null } | null>(null)
const formError = ref<{ message: string; traceId: string | null; maintenance: boolean } | null>(null)
const wait = ref<{ title: string; detail: string | null; initialSeconds: number | null } | null>(null)
/** 등록·저장 결과(201·200·변경 없음). 저장 버튼 옆(모바일은 아래)에 보여 준다(F3). */
const success = ref<string | null>(null)
/**
 * 충돌 뒤 최신 내용을 불러온 안내(서버 GET 성공 뒤에만). 충돌 안내가 있던 자리에 보여 준다.
 * 처리 결과(주요)와 다음 행동(보조)을 StatusMessage의 title·detail로 나눠, 저장 성공 안내(한 문장, 버튼 옆)와 구분한다.
 */
const notice = ref<{ title: string; detail: string } | null>(null)
const actionsEl = ref<HTMLElement | null>(null)
const feedbackEl = ref<HTMLElement | null>(null)
const conflict = ref<Conflict>(null)
const conflictDetailId = `finance-conflict-${useId()}`
const conflictErrorId = `${conflictDetailId}-error`
/** 확인 버튼이 함께 읽힐 안내: 확인 문구와(있으면) 최신 내용 조회 실패 문구. */
const conflictDescribedBy = computed(() => (conflictError.value ? `${conflictDetailId} ${conflictErrorId}` : conflictDetailId))
const conflictError = ref<string | null>(null)
const saving = ref(false)
const today = ref(kstToday())
const root = ref<HTMLElement | null>(null)
const limit = useRetryAfter()

let seq = 0
let disposed = false
let loadingTimer: ReturnType<typeof setTimeout> | undefined

const cycle = computed(() => payCycleOf(form.value))
const visible = computed(() => visibleFields(cycle.value))
const dirty = computed(() => phase.value === 'ready' && !sameForm(form.value, baseline.value))
const submitBlocked = computed(() => saving.value || conflict.value !== null || limit.active.value)
const payAmountLabel = computed(() => labelFor('payAmount', cycle.value))
const showStale = computed(
  () => mode.value === 'edit' && profile.value?.staleBalance === true && form.value.balanceAsOf === profile.value.balanceAsOf,
)
const kindHelp = computed(() => (form.value.kind === 'IRREGULAR' ? T.irregularHelp : form.value.kind === 'NONE' ? T.noneHelp : null))

const KIND_OPTIONS: { value: IncomeKind; label: string }[] = [
  { value: 'REGULAR', label: T.kindRegular },
  { value: 'IRREGULAR', label: T.kindIrregular },
  { value: 'NONE', label: T.kindNone },
]
const CYCLE_LABEL: Record<RegularCycle, string> = {
  MONTHLY: T.cycleMonthly,
  BIWEEKLY: T.cycleBiweekly,
  WEEKLY: T.cycleWeekly,
  DAILY: T.cycleDaily,
}
const PAYDAYS = Array.from({ length: 28 }, (_, i) => i + 1)

// 사용자가 입력란 값을 바꾼 그 이벤트 안에서 그 입력란의 오류만 거둔다(F5, 2026-12-22 승인).
// 예전에는 폼 전체를 지켜보는 watch가 다음 렌더 직전에 오류를 거둬서, 값 변경과 제출이 같은 처리 구간에 있으면
// 제출 검사가 방금 넣은 오류까지 지웠다. 서버 값으로 다시 채우거나 초기화할 때는 오류를 따로 비우므로 여기서 다루지 않는다.
// 입력란에서 거부한 금액(소수점·음수 등)은 값이 바뀌지 않아 update 이벤트가 없으므로 오류가 남는다.
function onUserEdit(...fields: ProfileField[]): void {
  const hit = fields.filter((f) => errors.value[f])
  if (hit.length === 0) return
  const next = { ...errors.value }
  for (const f of hit) delete next[f]
  errors.value = next
}

/** 소득 유형·주기를 바꾸면 값이 바뀐 입력란(초기화된 유형별 입력 포함)의 오류만 거둔다. */
function changedFields(before: ProfileForm, after: ProfileForm): ProfileField[] {
  const key = (f: ProfileForm, field: ProfileField) => (field === 'payCycle' ? `${f.kind}|${f.cycle}` : JSON.stringify(f[field]))
  return PROFILE_FIELDS.filter((field) => key(before, field) !== key(after, field))
}

// 서버 대기 시간이 끝나면 대기 안내를 거둔다.
watch(limit.active, (on, was) => {
  if (was && !on) wait.value = null
})

function resetAll(): void {
  seq += 1
  phase.value = 'loading'
  mode.value = 'create'
  form.value = emptyForm()
  baseline.value = emptyForm()
  etag.value = null
  profile.value = null
  clearMessages()
  loadError.value = null
  conflict.value = null
  conflictError.value = null
  saving.value = false
  limit.clear()
  wait.value = null
}

function clearMessages(): void {
  errors.value = {}
  formError.value = null
  success.value = null
  notice.value = null
  if (!limit.active.value) wait.value = null
}

function applyResult(r: ProfileResult): void {
  profile.value = r.profile
  etag.value = r.etag
  form.value = formFromProfile(r.profile)
  baseline.value = formFromProfile(r.profile)
  mode.value = 'edit'
}

function startCreate(): void {
  profile.value = null
  etag.value = null
  form.value = emptyForm()
  baseline.value = emptyForm()
  mode.value = 'create'
}

function startWait(fb: Extract<FinanceFeedback, { kind: 'wait' }>): void {
  const i = fb.message.indexOf('. ')
  const title = i < 0 ? fb.message : fb.message.slice(0, i + 1)
  const detail = i < 0 ? null : fb.message.slice(i + 2).trim() || null
  wait.value = { title, detail, initialSeconds: fb.seconds }
  limit.start(fb.seconds)
}

async function load(): Promise<void> {
  const my = ++seq
  phase.value = 'loading'
  loadError.value = null
  showLoading.value = false
  clearTimeout(loadingTimer)
  loadingTimer = setTimeout(() => {
    if (my === seq && phase.value === 'loading') showLoading.value = true
  }, 300)
  today.value = kstToday()
  try {
    const r = await fetchProfile()
    if (disposed || my !== seq) return
    applyResult(r)
    phase.value = 'ready'
  } catch (e) {
    if (disposed || my !== seq) return
    const fb = toFinanceFeedback(e)
    if (fb.kind === 'ignore') return
    if (fb.kind === 'notRegistered') {
      startCreate()
      phase.value = 'ready'
      return
    }
    if (fb.kind === 'wait') {
      startWait(fb)
      loadError.value = null
    } else if (fb.kind === 'message') loadError.value = { message: fb.message, traceId: fb.traceId }
    else if (fb.kind === 'maintenance') loadError.value = { message: fb.message, traceId: null }
    else loadError.value = { message: T.serverError, traceId: null }
    phase.value = 'error'
  } finally {
    if (my === seq) {
      clearTimeout(loadingTimer)
      showLoading.value = false
    }
  }
}

function focusField(field: ProfileField): void {
  const key = field === 'payCycle' && form.value.kind === 'REGULAR' ? 'payCycleRegular' : field
  const box = root.value?.querySelector(`[data-field="${key}"]`)
  const target = box?.querySelector<HTMLElement>('input:checked') ?? box?.querySelector<HTMLElement>('input, select')
  target?.focus()
}

function focusFirstError(): void {
  void nextTick(() => {
    const first = PROFILE_FIELDS.find((f) => errors.value[f])
    if (first) focusField(first)
  })
}

function setKind(kind: IncomeKind): void {
  const before = form.value
  form.value = changeIncome(before, { kind })
  onUserEdit('payCycle', ...changedFields(before, form.value))
}

function setCycle(c: RegularCycle): void {
  const before = form.value
  form.value = changeIncome(before, { cycle: c })
  onUserEdit('payCycle', ...changedFields(before, form.value))
}

function toggleWorkDay(day: WorkDay, on: boolean): void {
  const next = on ? [...form.value.workDays, day] : form.value.workDays.filter((d) => d !== day)
  form.value = { ...form.value, workDays: sortWorkDays(next) }
  onUserEdit('workDays')
}

// F1(2026-12-22 승인): 저장 중에는 입력 묶음과 저장 버튼이 비활성이 되어 브라우저가 포커스를 문서(body)로 놓는다.
// 요청을 시작할 때 포커스가 이 폼 안에 있었고, 끝났을 때 포커스가 여전히 어디에도 없을 때만 되돌린다.
// 사용자가 그사이 다른 요소(메뉴 등)로 옮겼으면 빼앗지 않는다. 공통 BaseButton은 바꾸지 않는다.
type Outcome = 'success' | 'conflict' | 'disabled' | 'failure'

function focusInForm(): boolean {
  const a = document.activeElement
  return a !== null && a !== document.body && root.value?.contains(a) === true
}

function focusLost(): boolean {
  const a = document.activeElement
  return a === null || a === document.body
}

function submitButton(): HTMLButtonElement | null {
  return root.value?.querySelector<HTMLButtonElement>('.finance__submit') ?? null
}

/**
 * F3: 안내·버튼이 화면(모바일 상단 고정 헤더·하단 메뉴 제외, scroll-margin으로 지정)에 이미 보이면 스크롤하지 않고,
 * 가려져 있을 때만 가장 가까운 위치로 최소한만 스크롤한다.
 */
function ensureVisible(el: HTMLElement | null | undefined): void {
  if (!el || typeof el.scrollIntoView !== 'function') return
  const r = el.getBoundingClientRect()
  const s = getComputedStyle(el)
  const top = parseFloat(s.scrollMarginTop) || 0
  const bottom = parseFloat(s.scrollMarginBottom) || 0
  if (r.top >= top && r.bottom <= window.innerHeight - bottom) return
  el.scrollIntoView({ block: 'nearest' })
}

function afterRequest(outcome: Outcome, hadFocus: boolean): void {
  void nextTick(() => {
    if (disposed || phase.value !== 'ready') return
    const lost = focusLost()
    if (hadFocus && lost) {
      const submit = submitButton()
      const target =
        outcome === 'conflict'
          ? root.value?.querySelector<HTMLElement>(conflict.value === 'open' ? '.finance__conflict-reload' : '.finance__conflict-yes')
          : outcome === 'disabled' || !submit || submit.disabled
            ? feedbackEl.value
            : submit
      target?.focus({ preventScroll: true })
    }
    // 포커스가 이 폼에 있거나(되돌린 경우 포함) 어디에도 없을 때만 결과가 보이게 한다. 다른 곳을 보고 있으면 화면을 옮기지 않는다.
    if (!(focusLost() || focusInForm())) return
    if (outcome !== 'success') ensureVisible(feedbackEl.value)
    // 포커스가 저장 버튼에 있으면 버튼(과 결과 안내)이 하단 메뉴에 가리지 않게 한다. 실패 안내는 버튼 바로 위에 있어 함께 보인다.
    if (outcome === 'success' || document.activeElement === submitButton()) ensureVisible(actionsEl.value)
  })
}

function onMoneyReject(field: ProfileField, reason: 'format' | 'range'): void {
  const label = labelFor(field, cycle.value)
  errors.value = { ...errors.value, [field]: reason === 'format' ? FINANCE_VALIDATION.amountFormat(label) : FINANCE_VALIDATION.amountRange(label) }
}

function describedBy(field: ProfileField, help: boolean): string | undefined {
  return [help ? `fin-${field}-help` : null, errors.value[field] ? `fin-${field}-error` : null].filter(Boolean).join(' ') || undefined
}

async function save(): Promise<void> {
  if (submitBlocked.value || phase.value !== 'ready') return
  clearMessages()
  today.value = kstToday()
  const local = validateForm(form.value, today.value)
  if (Object.keys(local).length > 0) {
    errors.value = local
    focusFirstError()
    return
  }
  if (mode.value === 'edit' && sameForm(form.value, baseline.value)) {
    success.value = T.noChange
    afterRequest('success', false)
    return
  }
  const body = toRequest(form.value)
  const creating = mode.value === 'create'
  const hadFocus = focusInForm()
  const my = seq
  let outcome: Outcome | null = null
  saving.value = true
  try {
    const r = await saveProfile(body, creating ? null : etag.value)
    if (disposed || my !== seq) return
    applyResult(r)
    success.value = r.status === 201 ? T.created : T.updated
    outcome = 'success'
  } catch (e) {
    if (disposed || my !== seq) return
    // F2: 최초 등록(If-Match 없이 보낸 요청)에서만 "그사이 프로필이 생김"을 충돌로 본다(feedback.ts).
    const fb = toFinanceFeedback(e, { creating })
    if (fb.kind === 'ignore') return
    if (fb.kind === 'conflict') {
      conflict.value = 'open'
      conflictError.value = null
      outcome = 'conflict'
    } else if (fb.kind === 'fields') {
      errors.value = fb.fields
      if (fb.form) formError.value = { message: fb.form, traceId: fb.traceId, maintenance: false }
      if (Object.keys(fb.fields).length > 0) focusFirstError()
      else outcome = 'failure'
    } else if (fb.kind === 'wait') {
      startWait(fb)
      outcome = 'disabled'
    } else if (fb.kind === 'maintenance') {
      formError.value = { message: fb.message, traceId: null, maintenance: true }
      outcome = 'failure'
    } else if (fb.kind === 'message') {
      formError.value = { message: fb.message, traceId: fb.traceId, maintenance: false }
      outcome = 'failure'
    } else {
      formError.value = { message: T.serverError, traceId: null, maintenance: false }
      outcome = 'failure'
    }
  } finally {
    if (my === seq) {
      saving.value = false
      if (outcome !== null) afterRequest(outcome, hadFocus)
    }
  }
}

async function reloadLatest(): Promise<void> {
  if (conflict.value !== 'confirm') return
  const hadFocus = focusInForm()
  const my = ++seq
  conflict.value = 'reloading'
  conflictError.value = null
  try {
    const r = await fetchProfile()
    if (disposed || my !== seq) return
    applyResult(r)
    conflict.value = null
    clearMessages()
    notice.value = { title: T.reloadedTitle, detail: T.reloadedDetail }
    focusFirstFieldIfLost(hadFocus)
  } catch (e) {
    if (disposed || my !== seq) return
    const fb = toFinanceFeedback(e)
    if (fb.kind === 'ignore') return
    if (fb.kind === 'notRegistered') {
      startCreate()
      conflict.value = null
      clearMessages()
      focusFirstFieldIfLost(hadFocus)
      return
    }
    conflict.value = 'confirm'
    conflictError.value = T.reloadFailed
    afterRequest('conflict', hadFocus)
  }
}

// 충돌 확인 단계 포커스(2026-12-22 사용자 승인 추가 보완): [최신 내용 불러오기]·[취소]를 누르면 그 버튼이 다른 버튼으로
// 바뀌어 포커스가 문서(body)로 빠진다. 누를 때 포커스가 충돌 안내 안에 있었고, 다시 그린 뒤에도 포커스가 어디에도 없을 때만 옮긴다.
// 확인 단계는 입력값을 바꾸는 [최신 내용으로 바꾸기]가 아니라 [취소]에 둔다(Enter를 한 번 더 눌러도 입력값이 바뀌지 않게).
// 확인 문구는 두 버튼의 aria-describedby로 함께 읽힌다. 자동 클릭·확인·조회는 하지 않는다.
function conflictFocusWasInside(): boolean {
  const a = document.activeElement
  return a !== null && root.value?.querySelector('.finance__conflict')?.contains(a) === true
}

function moveConflictFocus(selector: string, hadFocus: boolean): void {
  void nextTick(() => {
    if (disposed || !hadFocus || !focusLost()) return
    root.value?.querySelector<HTMLElement>(selector)?.focus({ preventScroll: true })
    // 확인 단계가 열리며 안내가 길어지면 버튼이 모바일 하단 메뉴 아래로 내려간다. 가려졌을 때만 최소한으로 스크롤한다.
    ensureVisible(feedbackEl.value)
  })
}

function openConflictConfirm(): void {
  if (conflict.value !== 'open') return
  const hadFocus = conflictFocusWasInside()
  conflict.value = 'confirm'
  moveConflictFocus('.finance__conflict-no', hadFocus)
}

function cancelConflictConfirm(): void {
  if (conflict.value !== 'confirm') return
  const hadFocus = conflictFocusWasInside()
  conflict.value = 'open'
  moveConflictFocus('.finance__conflict-reload', hadFocus)
}

/** F1: 최신 내용으로 바꾼 뒤에는 첫 입력란(현재 잔액)에서 다시 수정을 시작한다. 포커스가 다른 곳에 있으면 옮기지 않는다. */
function focusFirstFieldIfLost(hadFocus: boolean): void {
  void nextTick(() => {
    if (!disposed && hadFocus && focusLost()) focusField('currentBalance')
  })
}

function onBeforeUnload(e: BeforeUnloadEvent): void {
  if (!dirty.value) return
  e.preventDefault()
  e.returnValue = ''
}

const SYSTEM_PATHS = new Set(['/login', '/verify-required', '/maintenance'])
onBeforeRouteLeave((to) => {
  if (!dirty.value || !auth.isAuthenticated || SYSTEM_PATHS.has(to.path)) return true
  return window.confirm(T.leaveConfirm)
})

const offSession = onSessionEnd(resetAll)

onMounted(() => {
  window.addEventListener('beforeunload', onBeforeUnload)
  void load()
})

onBeforeUnmount(() => {
  disposed = true
  seq += 1
  clearTimeout(loadingTimer)
  offSession()
  window.removeEventListener('beforeunload', onBeforeUnload)
})
</script>

<template>
  <div ref="root" class="finance">
    <p class="finance__intro">{{ T.intro }}</p>

    <section v-if="phase === 'loading'" class="card finance__state" aria-busy="true" aria-label="내 재무정보">
      <p v-if="showLoading" role="status" class="finance__loading">{{ T.loading }}</p>
    </section>

    <section v-else-if="phase === 'error'" class="card finance__state" aria-label="내 재무정보">
      <RetryAfterNotice v-if="wait" :title="wait.title" :detail="wait.detail" :remaining="limit.remaining.value" :initial-seconds="wait.initialSeconds" />
      <StatusMessage v-else :title="T.loadFailed" :detail="loadError?.message ?? null" tone="danger" live="assertive" />
      <p v-if="loadError?.traceId" class="finance__trace num">{{ T.traceId(loadError.traceId) }}</p>
      <div class="finance__state-actions">
        <BaseButton variant="secondary" :disabled="limit.active.value" @click="load">{{ T.retry }}</BaseButton>
      </div>
    </section>

    <form v-else class="card finance__form" novalidate aria-label="내 재무정보 입력" @submit.prevent="save">
      <StatusMessage
        v-if="mode === 'create'"
        class="finance__first"
        :title="T.notRegisteredTitle"
        :detail="T.notRegisteredDetail"
        live="polite"
      />

      <fieldset class="finance__body" :disabled="saving || conflict === 'reloading'">
        <section class="finance__section" aria-labelledby="fin-sec-balance">
          <h2 id="fin-sec-balance" class="finance__section-title">{{ T.sectionBalance }}</h2>
          <div class="finance__fields">
            <div data-field="currentBalance">
              <MoneyInput
                v-model="form.currentBalance"
                :label="T.currentBalance"
                :error="errors.currentBalance ?? null"
                required
                name="currentBalance"
                @update:model-value="onUserEdit('currentBalance')"
                @reject="onMoneyReject('currentBalance', $event)"
              />
            </div>
            <div class="field" data-field="balanceAsOf">
              <label class="field__label" for="fin-balanceAsOf">{{ T.balanceAsOf }}</label>
              <input
                id="fin-balanceAsOf"
                v-model="form.balanceAsOf"
                class="field__input num"
                :class="{ 'field__input--error': !!errors.balanceAsOf }"
                type="date"
                name="balanceAsOf"
                :max="today"
                @input="onUserEdit('balanceAsOf')"
                aria-required="true"
                :aria-invalid="errors.balanceAsOf ? 'true' : undefined"
                :aria-describedby="describedBy('balanceAsOf', showStale)"
              />
              <p v-if="showStale" id="fin-balanceAsOf-help" class="field__help field__help--warn">{{ T.staleBalance }}</p>
              <p v-if="errors.balanceAsOf" id="fin-balanceAsOf-error" class="field__error">{{ errors.balanceAsOf }}</p>
            </div>
          </div>
        </section>

        <section class="finance__section" aria-labelledby="fin-sec-income">
          <h2 id="fin-sec-income" class="finance__section-title">{{ T.sectionIncome }}</h2>
          <div class="finance__fields">
            <fieldset class="choice finance__wide" data-field="payCycle">
              <legend class="field__label">{{ T.incomeKind }}</legend>
              <div class="choice__options">
                <label v-for="opt in KIND_OPTIONS" :key="opt.value" class="choice__option">
                  <input
                    type="radio"
                    name="incomeKind"
                    :value="opt.value"
                    :checked="form.kind === opt.value"
                    :aria-describedby="describedBy('payCycle', kindHelp !== null && form.kind === opt.value)"
                    @change="setKind(opt.value)"
                  />
                  <span>{{ opt.label }}</span>
                </label>
              </div>
              <p v-if="kindHelp" id="fin-payCycle-help" class="field__help">{{ kindHelp }}</p>
              <p v-if="errors.payCycle && form.kind !== 'REGULAR'" id="fin-payCycle-error" class="field__error">{{ errors.payCycle }}</p>
            </fieldset>

            <fieldset v-if="form.kind === 'REGULAR'" class="choice finance__wide" data-field="payCycleRegular">
              <legend class="field__label">{{ T.payCycle }}</legend>
              <div class="choice__options">
                <label v-for="c in REGULAR_CYCLES" :key="c" class="choice__option">
                  <input
                    type="radio"
                    name="regularCycle"
                    :value="c"
                    :checked="form.cycle === c"
                    :aria-describedby="describedBy('payCycle', false)"
                    @change="setCycle(c)"
                  />
                  <span>{{ CYCLE_LABEL[c] }}</span>
                </label>
              </div>
              <p v-if="errors.payCycle" id="fin-payCycle-error" class="field__error">{{ errors.payCycle }}</p>
            </fieldset>

            <div v-if="visible.has('payAmount')" :key="`pay-${cycle}`" data-field="payAmount">
              <MoneyInput
                v-model="form.payAmount"
                :label="payAmountLabel"
                :error="errors.payAmount ?? null"
                required
                name="payAmount"
                @update:model-value="onUserEdit('payAmount')"
                @reject="onMoneyReject('payAmount', $event)"
              />
            </div>

            <div v-if="visible.has('payday')" class="field" data-field="payday">
              <label class="field__label" for="fin-payday">{{ T.payday }}</label>
              <select
                id="fin-payday"
                v-model="form.payday"
                class="field__input field__select num"
                :class="{ 'field__input--error': !!errors.payday }"
                name="payday"
                @change="onUserEdit('payday')"
                aria-required="true"
                :aria-invalid="errors.payday ? 'true' : undefined"
                :aria-describedby="describedBy('payday', true)"
              >
                <option value="" disabled>{{ T.paydayPlaceholder }}</option>
                <option v-for="d in PAYDAYS" :key="d" :value="String(d)">{{ T.paydayOption(d) }}</option>
              </select>
              <p id="fin-payday-help" class="field__help">{{ T.paydayHelp }}</p>
              <p v-if="errors.payday" id="fin-payday-error" class="field__error">{{ errors.payday }}</p>
            </div>

            <div v-if="visible.has('payAnchorDate')" class="field" data-field="payAnchorDate">
              <label class="field__label" for="fin-payAnchorDate">{{ T.payAnchorDate }}</label>
              <input
                id="fin-payAnchorDate"
                v-model="form.payAnchorDate"
                class="field__input num"
                :class="{ 'field__input--error': !!errors.payAnchorDate }"
                type="date"
                name="payAnchorDate"
                @input="onUserEdit('payAnchorDate')"
                aria-required="true"
                :aria-invalid="errors.payAnchorDate ? 'true' : undefined"
                :aria-describedby="describedBy('payAnchorDate', true)"
              />
              <p id="fin-payAnchorDate-help" class="field__help">{{ T.payAnchorDateHelp }}</p>
              <p v-if="errors.payAnchorDate" id="fin-payAnchorDate-error" class="field__error">{{ errors.payAnchorDate }}</p>
            </div>

            <fieldset v-if="visible.has('workDays')" class="choice finance__wide" data-field="workDays">
              <legend class="field__label">{{ T.workDays }}</legend>
              <div class="days">
                <label v-for="d in WORK_DAY_ORDER" :key="d" class="days__item">
                  <input
                    type="checkbox"
                    name="workDays"
                    :value="d"
                    :checked="form.workDays.includes(d)"
                    :aria-describedby="describedBy('workDays', true)"
                    @change="toggleWorkDay(d, ($event.target as HTMLInputElement).checked)"
                  />
                  <span>{{ WORK_DAY_LABEL[d] }}</span>
                </label>
              </div>
              <p id="fin-workDays-help" class="field__help">{{ T.workDaysHelp }}</p>
              <p v-if="errors.workDays" id="fin-workDays-error" class="field__error">{{ errors.workDays }}</p>
            </fieldset>

            <div v-if="visible.has('expectedMonthlyIncome')" data-field="expectedMonthlyIncome">
              <MoneyInput
                v-model="form.expectedMonthlyIncome"
                :label="T.expectedMonthlyIncomeLabel"
                :help="T.expectedMonthlyIncomeHelp"
                :error="errors.expectedMonthlyIncome ?? null"
                name="expectedMonthlyIncome"
                @update:model-value="onUserEdit('expectedMonthlyIncome')"
                @reject="onMoneyReject('expectedMonthlyIncome', $event)"
              />
            </div>
          </div>
        </section>

        <section class="finance__section" aria-labelledby="fin-sec-savings">
          <h2 id="fin-sec-savings" class="finance__section-title">{{ T.sectionSavings }}</h2>
          <div class="finance__fields">
            <div data-field="targetSavings">
              <MoneyInput
                v-model="form.targetSavings"
                :label="T.targetSavingsLabel"
                :error="errors.targetSavings ?? null"
                name="targetSavings"
                @update:model-value="onUserEdit('targetSavings')"
                @reject="onMoneyReject('targetSavings', $event)"
              />
            </div>
          </div>
        </section>
      </fieldset>

      <div ref="feedbackEl" class="finance__feedback" tabindex="-1">
        <!-- 400·409 충돌 공통. 주요(상황)·보조(행동) 문장을 역할로 나눈다. 확인 단계에서는 더 이상 필요 없는 행동 안내 대신
             결정할 내용(확인 문구)을 강조해 보여 준다(2026-12-22 가독성 보완 승인, 문구 원문·버튼·순서·포커스 정책 그대로). -->
        <div v-if="conflict !== null" class="finance__conflict" role="alert">
          <div class="finance__conflict-text">
            <p class="finance__conflict-title">{{ T.conflictTitle }}</p>
            <p v-if="conflict === 'open'" class="finance__conflict-guide">{{ T.conflictGuide }}</p>
            <p v-else :id="conflictDetailId" class="finance__conflict-detail">{{ T.conflictConfirm }}</p>
          </div>
          <p v-if="conflictError" :id="conflictErrorId" class="finance__conflict-error">{{ conflictError }}</p>
          <div class="finance__conflict-actions">
            <BaseButton v-if="conflict === 'open'" class="finance__conflict-reload" variant="secondary" @click="openConflictConfirm">{{ T.conflictReload }}</BaseButton>
            <template v-else>
              <BaseButton
                class="finance__conflict-yes"
                variant="primary"
                :loading="conflict === 'reloading'"
                :aria-describedby="conflictDescribedBy"
                @click="reloadLatest"
              >
                {{ T.conflictConfirmYes }}
              </BaseButton>
              <BaseButton
                class="finance__conflict-no"
                variant="secondary"
                :disabled="conflict === 'reloading'"
                :aria-describedby="conflictDescribedBy"
                @click="cancelConflictConfirm"
              >
                {{ T.conflictConfirmNo }}
              </BaseButton>
            </template>
          </div>
        </div>
        <RetryAfterNotice v-if="wait" :title="wait.title" :detail="wait.detail" :remaining="limit.remaining.value" :initial-seconds="wait.initialSeconds" />
        <div v-if="formError" class="finance__form-error" role="alert">
          <p>{{ formError.message }}</p>
          <p v-if="formError.traceId" class="finance__trace num">{{ T.traceId(formError.traceId) }}</p>
          <RouterLink v-if="formError.maintenance" to="/maintenance" class="finance__link">{{ T.maintenanceLink }}</RouterLink>
        </div>
        <StatusMessage v-if="notice" class="finance__notice" :title="notice.title" :detail="notice.detail" live="polite" />
      </div>

      <!-- F3: 등록·저장 결과는 버튼을 밀지 않도록 버튼과 같은 줄(PC·태블릿: 입력란 열 왼쪽, 모바일: 버튼 아래)에 둔다. -->
      <div ref="actionsEl" class="finance__actions">
        <div class="finance__actions-row">
          <BaseButton type="submit" class="finance__submit" :loading="saving" :disabled="submitBlocked">
            {{ saving ? (mode === 'create' ? T.submittingCreate : T.submittingUpdate) : mode === 'create' ? T.submitCreate : T.submitUpdate }}
          </BaseButton>
          <StatusMessage v-if="success" class="finance__success" :title="success" live="polite" />
        </div>
      </div>
    </form>
  </div>
</template>

<style scoped>
.finance {
  display: grid;
  gap: 20px;
  min-width: 0;
}

.finance__intro {
  color: var(--c-muted);
}

.finance__state {
  display: grid;
  gap: 12px;
  min-height: 160px;
  align-content: start;
}

.finance__loading {
  color: var(--c-muted);
}

.finance__state-actions {
  margin-top: 4px;
}

.finance__form {
  padding: 8px 32px 32px;
}

.finance__first {
  margin-top: 24px;
  padding: 16px 18px;
  border-radius: var(--radius-control);
  background: var(--c-side);
}

.finance__body {
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 0;
}

.finance__section {
  display: grid;
  grid-template-columns: 220px minmax(0, 1fr);
  gap: 24px;
  padding: 28px 0;
  border-bottom: 1px solid var(--c-line);
}

.finance__section-title {
  font-size: var(--fs-lg);
  font-weight: var(--fw-bold);
  padding-top: 2px;
}

.finance__fields {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 22px 28px;
  min-width: 0;
}

.finance__wide {
  grid-column: 1 / -1;
}

.field {
  display: grid;
  gap: 6px;
  min-width: 0;
  align-content: start;
}

.field__label {
  padding: 0;
  color: var(--c-ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.field__input {
  width: 100%;
  min-height: var(--touch-min);
  padding: 10px 14px;
  border: 1px solid var(--c-field);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-ink);
  font-size: var(--fs-md);
}

.field__input:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 1px;
}

.field__input--error {
  border-color: var(--c-danger);
}

.field__input:disabled {
  background: var(--c-side);
  color: var(--c-muted);
}

.field__select {
  cursor: pointer;
}

.field__help,
.field__error {
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.field__help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.field__help--warn {
  color: var(--c-warn);
}

.field__error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
}

.choice {
  display: grid;
  gap: 8px;
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 0;
}

.choice__options {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 36px;
}

.choice__option {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  min-height: var(--touch-min);
  color: var(--c-body);
  font-size: var(--fs-md);
  white-space: nowrap;
  cursor: pointer;
}

.choice__option input {
  width: 20px;
  height: 20px;
  margin: 0;
  accent-color: var(--c-brand);
  cursor: pointer;
}

.days {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.days__item {
  position: relative;
  display: inline-flex;
}

.days__item input {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
  cursor: pointer;
}

.days__item span {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: var(--touch-min);
  min-height: var(--touch-min);
  padding: 0 12px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  background: #fff;
  color: var(--c-body);
  font-weight: var(--fw-medium);
}

.days__item input:checked + span {
  border-color: var(--c-select);
  background: var(--c-select-bg);
  color: var(--c-select);
  font-weight: var(--fw-semibold);
}

.days__item input:checked + span::before {
  content: '✓';
  margin-right: 4px;
  font-size: var(--fs-sm);
}

.days__item input:focus-visible + span {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
}

.finance__body:disabled .choice__option,
.finance__body:disabled .days__item span {
  color: var(--c-muted);
  cursor: not-allowed;
}

.finance__feedback {
  display: grid;
  gap: 12px;
  padding-top: 24px;
}

/* F1: 저장 버튼을 누를 수 없을 때(429·503 대기) 포커스를 받는 안내 영역. 본문(main)과 같이 포커스 테두리를 그리지 않는다. */
.finance__feedback:focus {
  outline: none;
}

/* F6: 이 화면의 상태 안내(조회 실패·대기·오류·충돌·성공)는 어절 단위로 줄을 바꾸고, 긴 확인 번호·영문만 필요할 때 끊는다.
   공통 StatusMessage·전역 CSS는 바꾸지 않고 상속으로만 적용한다. */
.finance__state,
.finance__feedback,
.finance__actions {
  word-break: keep-all;
  overflow-wrap: anywhere;
}

.finance__feedback:empty {
  display: none;
}

.finance__conflict {
  display: grid;
  gap: 8px;
  padding: 16px 18px;
  border: 1px solid #e7c9a9;
  border-radius: var(--radius-control);
  background: #fffaf4;
}

/* 주요·보조 문장은 한 묶음(간격 4px)으로 두고, 버튼·조회 실패 문구와는 상자의 기존 간격(8px)을 유지한다. */
.finance__conflict-text {
  display: grid;
  gap: 4px;
}

/*
 * 2026-12-22 실제 화면 비교(320·390·486·768·1280): keep-all만 쓰면 320px 안내 문장("주세요.")과 390px 확인 문장("바뀝니다.")의
 * 마지막 어절 하나만 다음 줄로 떨어졌다. pretty는 두 경우만 줄 길이를 고르게 바꾸고(높이·넘침 변화 없음) 다른 폭은 같았다.
 * 이 상자 안 문장에만 적용한다. 지원하지 않는 브라우저는 이 선언을 무시하고 기존 keep-all 줄바꿈으로 표시한다(내용 손실 없음).
 */
.finance__conflict-text p {
  text-wrap: pretty;
}

.finance__conflict-title {
  color: var(--c-warn);
  font-weight: var(--fw-semibold);
}

.finance__conflict-guide {
  color: var(--c-body);
  font-weight: var(--fw-regular);
}

/* 확인 단계: 사용자가 결정할 내용이므로 본문 중 가장 진한 색과 굵기 600으로 강조한다(새 색·크기 없음). */
.finance__conflict-detail {
  color: var(--c-ink);
  font-weight: var(--fw-semibold);
}

.finance__conflict-error,
.finance__form-error {
  color: var(--c-danger);
}

.finance__conflict-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 4px;
}

.finance__form-error {
  display: grid;
  gap: 4px;
}

.finance__trace {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

/* 점검 안내 링크: 글자 모양은 그대로 두고 누르는 높이만 44px로 넓힌다. */
.finance__link {
  display: flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-block: -4px;
  scroll-margin-block: calc(var(--mobile-topbar-h) + 8px) calc(var(--bottom-nav-h) + 16px + env(safe-area-inset-bottom));
  justify-self: start;
  font-size: var(--fs-sm);
}

/* F3: PC는 구역과 같은 열(제목 220 + 간격 24)에 맞춰 결과 안내를 입력란 열 왼쪽에, 버튼은 기존처럼 오른쪽 끝에 둔다. */
.finance__actions {
  display: grid;
  grid-template-columns: 220px minmax(0, 1fr);
  column-gap: 24px;
  padding-top: 24px;
}

.finance__actions-row {
  display: flex;
  grid-column: 2;
  align-items: center;
  justify-content: flex-end;
  gap: 12px 24px;
  min-width: 0;
}

.finance__success {
  order: -1;
  margin-right: auto;
  min-width: 0;
}

.finance__submit {
  min-width: 196px;
  min-height: 52px;
  font-size: var(--fs-md);
}

@media (max-width: 1150px) {
  .finance__form {
    padding: 4px 24px 24px;
  }

  .finance__section {
    grid-template-columns: minmax(0, 1fr);
    gap: 16px;
    padding: 24px 0;
  }

  .finance__actions {
    grid-template-columns: minmax(0, 1fr);
  }

  .finance__actions-row {
    grid-column: 1;
  }
}

@media (max-width: 760px) {
  .finance__form {
    padding: 0 16px 20px;
  }

  .finance__fields {
    grid-template-columns: minmax(0, 1fr);
    gap: 18px;
  }

  .finance__first {
    margin-top: 16px;
  }

  .finance__section {
    padding: 20px 0;
  }

  /* F4: 모바일 선택 항목. 라디오는 2열(소득 유형 2+1, 지급 주기 2×2), 근무 요일은 5열(평일 5 / 주말 2). 크기·글자는 그대로. */
  .choice__options {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 0 16px;
  }

  .days {
    display: grid;
    grid-template-columns: repeat(5, auto);
    justify-content: start;
    gap: 8px;
  }

  /* F3: 모바일은 버튼(전체 폭) 아래에 결과 안내. 가려졌을 때만 스크롤하며 상단 고정 헤더·하단 메뉴만큼 여백을 둔다. */
  .finance__actions-row {
    flex-direction: column;
    align-items: stretch;
  }

  .finance__success {
    order: 0;
    margin-right: 0;
  }

  .finance__actions,
  .finance__feedback {
    scroll-margin-top: calc(var(--mobile-topbar-h) + 8px);
    scroll-margin-bottom: calc(var(--bottom-nav-h) + 16px + env(safe-area-inset-bottom));
  }

  .finance__submit {
    width: 100%;
    min-width: 0;
  }
}
</style>
