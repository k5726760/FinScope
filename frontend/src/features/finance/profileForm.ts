// 재무 프로필 입력 모델(계산 없음). D3 2단계 선택(정기·비정기·없음 → 정기면 지급 주기 4종)을 서버 payCycle 6종과 오간다.
// 유형이 바뀌면 그 유형에서 쓰지 않는 값과 의미가 달라지는 값을 즉시 비운다(P7_UI_DESIGN §11, X13 E2-8 사례 방지).
import type { PayCycle, ProfileRequest, ProfileResponse, WorkDay } from '@/api/types'
import { amountToDigits, digitsToAmount } from './moneyInput'
import { isRealDate } from './kstDate'
import { FINANCE_TEXT, FINANCE_VALIDATION } from './texts'

export type IncomeKind = 'REGULAR' | 'IRREGULAR' | 'NONE'
export type RegularCycle = 'MONTHLY' | 'BIWEEKLY' | 'WEEKLY' | 'DAILY'

export const REGULAR_CYCLES: readonly RegularCycle[] = ['MONTHLY', 'BIWEEKLY', 'WEEKLY', 'DAILY']
export const WORK_DAY_ORDER: readonly WorkDay[] = ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN']
export const WORK_DAY_LABEL: Record<WorkDay, string> = { MON: '월', TUE: '화', WED: '수', THU: '목', FRI: '금', SAT: '토', SUN: '일' }

/** 서버 필드 이름 = 오류 표시 키. */
export type ProfileField =
  | 'currentBalance'
  | 'balanceAsOf'
  | 'payCycle'
  | 'payAmount'
  | 'payday'
  | 'payAnchorDate'
  | 'workDays'
  | 'expectedMonthlyIncome'
  | 'targetSavings'

export const PROFILE_FIELDS: readonly ProfileField[] = [
  'currentBalance',
  'balanceAsOf',
  'payCycle',
  'payAmount',
  'payday',
  'payAnchorDate',
  'workDays',
  'expectedMonthlyIncome',
  'targetSavings',
]

/** 입력란 상태. 금액은 숫자만 남긴 문자열(빈 값 = 미입력), 날짜는 "YYYY-MM-DD"(빈 값 = 미입력). */
export interface ProfileForm {
  currentBalance: string
  balanceAsOf: string
  kind: IncomeKind | null
  cycle: RegularCycle | null
  payAmount: string
  payday: string
  payAnchorDate: string
  workDays: WorkDay[]
  expectedMonthlyIncome: string
  targetSavings: string
}

export function emptyForm(): ProfileForm {
  return {
    currentBalance: '',
    balanceAsOf: '',
    kind: null,
    cycle: null,
    payAmount: '',
    payday: '',
    payAnchorDate: '',
    workDays: [],
    expectedMonthlyIncome: '',
    targetSavings: '',
  }
}

export function kindOf(cycle: PayCycle): IncomeKind {
  if (cycle === 'NONE') return 'NONE'
  if (cycle === 'IRREGULAR') return 'IRREGULAR'
  return 'REGULAR'
}

/** 2단계 선택 → 서버 payCycle. 정기인데 주기를 고르지 않았으면 null. */
export function payCycleOf(form: Pick<ProfileForm, 'kind' | 'cycle'>): PayCycle | null {
  if (form.kind === null) return null
  if (form.kind === 'REGULAR') return form.cycle
  return form.kind
}

/** 서버 응답 → 입력란. 값을 바꾸지 않고 형식만 옮긴다. */
export function formFromProfile(p: ProfileResponse): ProfileForm {
  const kind = kindOf(p.payCycle)
  return {
    currentBalance: amountToDigits(p.currentBalance),
    balanceAsOf: p.balanceAsOf,
    kind,
    cycle: kind === 'REGULAR' ? (p.payCycle as RegularCycle) : null,
    payAmount: kind === 'REGULAR' ? amountToDigits(p.payAmount) : '',
    payday: p.payCycle === 'MONTHLY' && p.payday !== null ? String(p.payday) : '',
    payAnchorDate: (p.payCycle === 'BIWEEKLY' || p.payCycle === 'WEEKLY') && p.payAnchorDate !== null ? p.payAnchorDate : '',
    workDays: p.payCycle === 'DAILY' && p.workDays ? sortWorkDays(p.workDays) : [],
    expectedMonthlyIncome: p.payCycle === 'IRREGULAR' ? amountToDigits(p.expectedMonthlyIncome) : '',
    targetSavings: amountToDigits(p.targetSavings),
  }
}

export function sortWorkDays(days: readonly WorkDay[]): WorkDay[] {
  return WORK_DAY_ORDER.filter((d) => days.includes(d))
}

/** 이 유형에서 보이는 입력란. */
export function visibleFields(cycle: PayCycle | null): Set<ProfileField> {
  const s = new Set<ProfileField>(['currentBalance', 'balanceAsOf', 'payCycle', 'targetSavings'])
  if (cycle === 'MONTHLY') ['payAmount', 'payday'].forEach((f) => s.add(f as ProfileField))
  if (cycle === 'BIWEEKLY' || cycle === 'WEEKLY') ['payAmount', 'payAnchorDate'].forEach((f) => s.add(f as ProfileField))
  if (cycle === 'DAILY') ['payAmount', 'workDays'].forEach((f) => s.add(f as ProfileField))
  if (cycle === 'IRREGULAR') s.add('expectedMonthlyIncome')
  return s
}

/**
 * 유형 변경. 실제 payCycle이 바뀌면 유형별 값(지급액·지급일·기준 지급일·근무 요일·예상 월 소득)을 모두 비운다.
 * 지급액은 유형마다 뜻이 달라(월 소득·회당 지급액·일당) 같은 정기 소득 안에서도 남기지 않는다. 공통 값(잔액·기준일·목표 저축액)은 그대로다.
 */
export function changeIncome(form: ProfileForm, next: { kind?: IncomeKind; cycle?: RegularCycle }): ProfileForm {
  const kind = next.kind ?? form.kind
  let cycle = next.cycle ?? form.cycle
  if (kind !== 'REGULAR') cycle = null
  else if (next.kind === 'REGULAR' && form.kind !== 'REGULAR') cycle = null
  const before = payCycleOf(form)
  const after = payCycleOf({ kind, cycle })
  const out: ProfileForm = { ...form, kind, cycle, workDays: [...form.workDays] }
  if (before !== after) {
    out.payAmount = ''
    out.payday = ''
    out.payAnchorDate = ''
    out.workDays = []
    out.expectedMonthlyIncome = ''
  }
  return out
}

export type FieldErrors = Partial<Record<ProfileField, string>>

export function labelFor(field: ProfileField, cycle: PayCycle | null): string {
  switch (field) {
    case 'currentBalance':
      return FINANCE_TEXT.currentBalance
    case 'balanceAsOf':
      return FINANCE_TEXT.balanceAsOf
    case 'payCycle':
      return FINANCE_TEXT.incomeKind
    case 'payAmount':
      return cycle === 'MONTHLY' ? FINANCE_TEXT.payAmountMonthly : cycle === 'DAILY' ? FINANCE_TEXT.payAmountDaily : FINANCE_TEXT.payAmountPerPay
    case 'payday':
      return FINANCE_TEXT.payday
    case 'payAnchorDate':
      return FINANCE_TEXT.payAnchorDate
    case 'workDays':
      return FINANCE_TEXT.workDays
    case 'expectedMonthlyIncome':
      return FINANCE_TEXT.expectedMonthlyIncome
    case 'targetSavings':
      return FINANCE_TEXT.targetSavings
  }
}

/**
 * 보내기 전 검사. 서버와 같은 규칙만 본다(필수·금액 범위·날짜 형식·미래 날짜·지급일 1~28·근무 요일 1개 이상).
 * 서버 검증을 대체하지 않는다. 금액 형식·범위는 입력란에서 먼저 막으므로 여기서는 남은 경우만 확인한다.
 */
export function validateForm(form: ProfileForm, today: string): FieldErrors {
  const errors: FieldErrors = {}
  const cycle = payCycleOf(form)
  const v = FINANCE_VALIDATION
  if (form.currentBalance === '') errors.currentBalance = v.required(FINANCE_TEXT.currentBalance)
  if (form.balanceAsOf === '' || !isRealDate(form.balanceAsOf)) errors.balanceAsOf = v.required(FINANCE_TEXT.balanceAsOf)
  else if (form.balanceAsOf > today) errors.balanceAsOf = v.notFuture(FINANCE_TEXT.balanceAsOf)
  if (form.kind === null) errors.payCycle = FINANCE_TEXT.selectKind
  else if (cycle === null) errors.payCycle = FINANCE_TEXT.selectCycle
  const visible = visibleFields(cycle)
  if (visible.has('payAmount') && form.payAmount === '') errors.payAmount = v.required(labelFor('payAmount', cycle))
  if (visible.has('payday')) {
    const d = Number(form.payday)
    if (form.payday === '' || !Number.isInteger(d) || d < 1 || d > 28) errors.payday = FINANCE_TEXT.selectPayday
  }
  if (visible.has('payAnchorDate') && (form.payAnchorDate === '' || !isRealDate(form.payAnchorDate))) {
    errors.payAnchorDate = v.required(FINANCE_TEXT.payAnchorDate)
  }
  if (visible.has('workDays') && form.workDays.length === 0) errors.workDays = FINANCE_TEXT.selectWorkDays
  return errors
}

/**
 * 입력란 → PUT 본문(전체 교체). 쓰지 않는 필드는 null로 명시하고, 지급 일정이 없는 유형(NONE·IRREGULAR)의 지급액은 0이다(API §3).
 * 예상 월 소득은 빈 값이면 null(미입력), "0"이면 0(0원)으로 구분한다. 목표 저축액 빈 값은 null(서버가 0으로 저장).
 * 검사를 통과한 입력에서만 부른다.
 */
export function toRequest(form: ProfileForm): ProfileRequest {
  const cycle = payCycleOf(form)
  if (cycle === null) throw new Error('payCycle not selected')
  const currentBalance = digitsToAmount(form.currentBalance)
  if (currentBalance === null) throw new Error('currentBalance missing')
  const regular = cycle !== 'NONE' && cycle !== 'IRREGULAR'
  const payAmount = regular ? digitsToAmount(form.payAmount) : 0
  if (payAmount === null) throw new Error('payAmount missing')
  return {
    currentBalance,
    balanceAsOf: form.balanceAsOf,
    payCycle: cycle,
    payAmount,
    payday: cycle === 'MONTHLY' ? Number(form.payday) : null,
    payAnchorDate: cycle === 'BIWEEKLY' || cycle === 'WEEKLY' ? form.payAnchorDate : null,
    targetSavings: digitsToAmount(form.targetSavings),
    workDays: cycle === 'DAILY' ? sortWorkDays(form.workDays) : null,
    expectedMonthlyIncome: cycle === 'IRREGULAR' ? digitsToAmount(form.expectedMonthlyIncome) : null,
  }
}

/** 두 입력 상태가 보낼 값 기준으로 같은지(변경 여부·이탈 확인용). */
export function sameForm(a: ProfileForm, b: ProfileForm): boolean {
  return JSON.stringify(normalize(a)) === JSON.stringify(normalize(b))
}

function normalize(f: ProfileForm): unknown {
  return { ...f, workDays: sortWorkDays(f.workDays) }
}
