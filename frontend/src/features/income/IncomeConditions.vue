<script setup lang="ts">
// 소득 조건(확정 시안 05-income 왼쪽). 현재 월 소득은 읽기 전용 값이고, 유형을 바꾸는 입력은 접힌 "상세 조건"에 둔다(D7·D9).
import { computed, nextTick, ref } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import type { PayCycle, ProfileResponse } from '@/api/types'
import MoneyInput from '@/features/finance/MoneyInput.vue'
import { WORK_DAY_LABEL, WORK_DAY_ORDER } from '@/features/finance/profileForm'
import { FINANCE_TEXT as F, FINANCE_VALIDATION as V } from '@/features/finance/texts'
import KpiAmount from '@/features/transactions/KpiAmount.vue'
import { hasNoSchedule, INCOME_FIELDS, validateIncome, type IncomeErrors, type IncomeField, type IncomeForm } from './incomeForm'
import { CYCLE_LABEL, INCOME_TEXT as T } from './texts'

const props = defineProps<{
  profile: ProfileResponse
  /** 요청 중 */
  busy: boolean
  /** 비교할 수 없는 상태(데이터 부족, 서버가 정한 대기 시간) */
  blocked: boolean
  /** 보여 주는 결과와 입력이 다름 */
  dirty: boolean
}>()
const emit = defineEmits<{ submit: [] }>()
const form = defineModel<IncomeForm>({ required: true })

const PAYDAYS = Array.from({ length: 28 }, (_, i) => String(i + 1))
const CYCLES: readonly PayCycle[] = ['MONTHLY', 'BIWEEKLY', 'WEEKLY', 'DAILY', 'IRREGULAR', 'NONE']
const cycles = computed(() => CYCLES.filter((c) => c !== props.profile.payCycle))

const errors = ref<IncomeErrors>({})
const open = ref(hasNoSchedule(props.profile.payCycle))
const root = ref<HTMLElement | null>(null)

function patch(next: Partial<IncomeForm>): void {
  form.value = { ...form.value, ...next }
  // 고친 입력란의 오류만 지운다. 유형 오류는 월 소득을 고쳐도 풀릴 수 있다.
  const rest = { ...errors.value }
  for (const k of Object.keys(next)) delete rest[k as IncomeField]
  if ('requestedMonthlyIncome' in next) delete rest.payCycle
  if ('payCycle' in next) for (const k of ['requestedMonthlyIncome', 'payday', 'payAnchorDate', 'workDays'] as const) delete rest[k]
  errors.value = rest
}

/** 유형마다 뜻이 다른 값은 유형을 바꾸면 비운다. */
function changeCycle(value: string): void {
  patch({ payCycle: value as PayCycle | '', payday: '', payAnchorDate: '', workDays: [] })
}

function toggleDay(day: (typeof WORK_DAY_ORDER)[number]): void {
  const days = form.value.workDays
  patch({ workDays: days.includes(day) ? days.filter((d) => d !== day) : [...days, day] })
}

function reject(field: 'requestedMonthlyIncome' | 'targetSavings', name: string, reason: 'format' | 'range'): void {
  errors.value = { ...errors.value, [field]: reason === 'format' ? V.amountFormat(name) : V.amountRange(name) }
}

/** 오류를 입력란에 보이고 첫 오류로 초점을 옮긴다. */
async function showErrors(next: IncomeErrors): Promise<void> {
  errors.value = next
  const first = INCOME_FIELDS.find((f) => next[f] !== undefined)
  if (!first) return
  if (first !== 'requestedMonthlyIncome' && first !== 'targetSavings') open.value = true
  await nextTick()
  root.value?.querySelector<HTMLElement>(`[data-field="${first}"] input, [data-field="${first}"] select`)?.focus()
}

function submit(): void {
  if (props.busy || props.blocked) return
  const found = validateIncome(form.value, props.profile.payCycle)
  if (Object.keys(found).length > 0) void showErrors(found)
  else {
    errors.value = {}
    emit('submit')
  }
}
defineExpose({ showErrors })
</script>

<template>
  <section ref="root" class="card conditions" aria-labelledby="income-conditions">
    <h2 id="income-conditions" class="conditions__title">{{ T.conditions }}</h2>
    <form class="conditions__form" novalidate @submit.prevent="submit">
      <dl class="conditions__current">
        <dt>{{ T.currentIncome }}</dt>
        <dd><KpiAmount :amount="profile.monthlyIncome" /></dd>
        <dd v-if="profile.payCycle === 'IRREGULAR'" class="conditions__help">{{ T.irregularCurrent }}</dd>
      </dl>
      <MoneyInput
        data-field="requestedMonthlyIncome"
        :model-value="form.requestedMonthlyIncome"
        :label="T.newIncome"
        :error="errors.requestedMonthlyIncome"
        required
        @update:model-value="patch({ requestedMonthlyIncome: $event })"
        @reject="reject('requestedMonthlyIncome', T.newIncomeName, $event)"
      />
      <MoneyInput
        data-field="targetSavings"
        :model-value="form.targetSavings"
        :label="T.targetSavings"
        :error="errors.targetSavings"
        @update:model-value="patch({ targetSavings: $event })"
        @reject="reject('targetSavings', F.targetSavings, $event)"
      />

      <div class="conditions__details">
        <button type="button" class="conditions__toggle" :aria-expanded="open" aria-controls="income-details" @click="open = !open">
          {{ T.details }}<span class="conditions__arrow" :class="{ 'conditions__arrow--open': open }" aria-hidden="true"></span>
        </button>
        <div v-show="open" id="income-details" class="conditions__fields">
          <div class="field" data-field="payCycle">
            <label class="field__label" for="income-cycle">{{ T.cycle }}</label>
            <select
              id="income-cycle"
              class="field__input"
              :value="form.payCycle"
              :aria-invalid="errors.payCycle ? 'true' : undefined"
              :aria-describedby="errors.payCycle ? 'income-cycle-error' : undefined"
              @change="changeCycle(($event.target as HTMLSelectElement).value)"
            >
              <option value="">{{ T.cycleSame(CYCLE_LABEL[profile.payCycle]) }}</option>
              <option v-for="c in cycles" :key="c" :value="c">{{ CYCLE_LABEL[c] }}</option>
            </select>
            <p v-if="errors.payCycle" id="income-cycle-error" class="field__error">{{ errors.payCycle }}</p>
          </div>
          <div v-if="form.payCycle === 'MONTHLY'" class="field" data-field="payday">
            <label class="field__label" for="income-payday">{{ F.payday }}</label>
            <select
              id="income-payday"
              class="field__input num"
              :value="form.payday"
              :aria-invalid="errors.payday ? 'true' : undefined"
              :aria-describedby="errors.payday ? 'income-payday-error' : undefined"
              @change="patch({ payday: ($event.target as HTMLSelectElement).value })"
            >
              <option value="" disabled>{{ F.paydayPlaceholder }}</option>
              <option v-for="d in PAYDAYS" :key="d" :value="d">{{ F.paydayOption(Number(d)) }}</option>
            </select>
            <p v-if="errors.payday" id="income-payday-error" class="field__error">{{ errors.payday }}</p>
          </div>
          <div v-if="form.payCycle === 'BIWEEKLY' || form.payCycle === 'WEEKLY'" class="field" data-field="payAnchorDate">
            <label class="field__label" for="income-anchor">{{ F.payAnchorDate }}</label>
            <input
              id="income-anchor"
              type="date"
              class="field__input num"
              :value="form.payAnchorDate"
              :aria-invalid="errors.payAnchorDate ? 'true' : undefined"
              :aria-describedby="errors.payAnchorDate ? 'income-anchor-help income-anchor-error' : 'income-anchor-help'"
              @input="patch({ payAnchorDate: ($event.target as HTMLInputElement).value })"
            />
            <p id="income-anchor-help" class="field__help">{{ F.payAnchorDateHelp }}</p>
            <p v-if="errors.payAnchorDate" id="income-anchor-error" class="field__error">{{ errors.payAnchorDate }}</p>
          </div>
          <fieldset v-if="form.payCycle === 'DAILY'" class="field field--set" data-field="workDays">
            <legend class="field__label">{{ F.workDays }}</legend>
            <div class="days">
              <label v-for="d in WORK_DAY_ORDER" :key="d" class="days__item">
                <input type="checkbox" :checked="form.workDays.includes(d)" :aria-describedby="errors.workDays ? 'income-days-error' : undefined" @change="toggleDay(d)" />
                <span>{{ WORK_DAY_LABEL[d] }}</span>
              </label>
            </div>
            <p v-if="errors.workDays" id="income-days-error" class="field__error">{{ errors.workDays }}</p>
          </fieldset>
        </div>
      </div>

      <div class="conditions__submit">
        <BaseButton type="submit" block :loading="busy" :disabled="blocked">{{ busy ? T.submitting : T.submit }}</BaseButton>
        <p class="conditions__changed" role="status">{{ dirty ? T.changed : '' }}</p>
        <p class="conditions__help">{{ T.notSaved }}</p>
      </div>
    </form>
  </section>
</template>

<style scoped>
.conditions {
  padding: 22px;
  word-break: keep-all;
}

.conditions__title {
  min-height: 28px;
  margin-bottom: 14px;
  font-size: 21px;
  font-weight: var(--fw-bold);
  letter-spacing: -0.4px;
}

.conditions__form,
.conditions__fields {
  display: grid;
  gap: 20px;
  min-width: 0;
}

/* 고칠 수 없는 값이므로 입력란 모양을 쓰지 않는다(D7). */
.conditions__current {
  margin: 0;
  padding: 14px 16px;
  border-radius: 8px;
  background: var(--c-side);
}

.conditions__current dt {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.conditions__current dd {
  margin: 0;
  font-size: 20px;
  font-weight: var(--fw-bold);
}

.conditions__current .conditions__help {
  margin-top: 4px;
  font-size: var(--fs-sm);
  font-weight: var(--fw-regular);
}

.conditions__help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  text-wrap: pretty;
}

.conditions__details {
  border-top: 1px solid var(--c-line);
  border-bottom: 1px solid var(--c-line);
}

.conditions__toggle {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  min-height: 48px;
  padding: 0;
  border: 0;
  background: none;
  color: var(--c-body);
  font-weight: var(--fw-semibold);
  cursor: pointer;
  scroll-margin: 84px 0 100px;
}

.conditions__arrow {
  width: 9px;
  height: 9px;
  margin: -4px 4px 0 0;
  border-right: 2px solid var(--c-muted);
  border-bottom: 2px solid var(--c-muted);
  transform: rotate(45deg);
}

.conditions__arrow--open {
  margin-top: 6px;
  transform: rotate(-135deg);
}

.conditions__fields {
  padding: 6px 0 18px;
}

.conditions__submit {
  display: grid;
  gap: 10px;
}

.conditions__submit :deep(.base-button) {
  scroll-margin: 84px 0 100px;
}

.conditions__changed {
  color: var(--c-warn);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.conditions__changed:empty {
  display: none;
}

/* 거꾸로 이동해도 위쪽 헤더와 모바일 하단 메뉴에 가려지지 않게 한다. */
.conditions__form :deep(input),
.conditions__form select {
  scroll-margin: 84px 0 100px;
}

/* 입력란 모양은 내 재무정보와 같다. */
.field {
  display: grid;
  gap: 6px;
  min-width: 0;
  align-content: start;
}

.field--set {
  margin: 0;
  padding: 0;
  border: 0;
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

.field__input[aria-invalid='true'] {
  border-color: var(--c-danger);
}

.field__help {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.field__error {
  color: var(--c-danger);
  font-size: var(--fs-sm);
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

@media (max-width: 760px) {
  .conditions {
    padding: 17px 16px;
    border-radius: 10px;
  }

  .conditions__title {
    font-size: 18px;
  }
}
</style>
