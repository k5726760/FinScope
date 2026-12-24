// 소득 조건 입력 모델(계산 없음). 소득 유형을 바꿀 때 필요한 입력만 보내고, 빈 월 소득을 0원으로 바꾸지 않는다.
import type { IncomeSimulationRequest, PayCycle, WorkDay } from '@/api/types'
import { isRealDate } from '@/features/finance/kstDate'
import { digitsToAmount } from '@/features/finance/moneyInput'
import { sortWorkDays } from '@/features/finance/profileForm'
import { FINANCE_TEXT as F, FINANCE_VALIDATION as V } from '@/features/finance/texts'
import { INCOME_TEXT as T } from './texts'

/** 서버 필드 이름 = 오류 표시 키. 화면에 놓인 순서 */
export const INCOME_FIELDS = ['requestedMonthlyIncome', 'targetSavings', 'payCycle', 'payday', 'payAnchorDate', 'workDays'] as const
export type IncomeField = (typeof INCOME_FIELDS)[number]
export type IncomeErrors = Partial<Record<IncomeField, string>>

export interface IncomeForm {
  requestedMonthlyIncome: string
  targetSavings: string
  /** '' = 현재와 같음 */
  payCycle: PayCycle | ''
  payday: string
  payAnchorDate: string
  workDays: WorkDay[]
}

export const emptyIncomeForm = (): IncomeForm => ({ requestedMonthlyIncome: '', targetSavings: '', payCycle: '', payday: '', payAnchorDate: '', workDays: [] })

/** 지급 일정이 없는 유형. 0원보다 큰 소득을 비교하려면 유형을 골라야 한다. */
export const hasNoSchedule = (cycle: PayCycle): boolean => cycle === 'NONE' || cycle === 'IRREGULAR'

export function validateIncome(form: IncomeForm, current: PayCycle): IncomeErrors {
  const errors: IncomeErrors = {}
  if (form.requestedMonthlyIncome === '') errors.requestedMonthlyIncome = V.required(T.newIncomeName)
  else if (form.payCycle === '' && hasNoSchedule(current) && form.requestedMonthlyIncome !== '0') errors.payCycle = T.cycleRequired
  if (form.payCycle === 'MONTHLY' && form.payday === '') errors.payday = F.selectPayday
  if ((form.payCycle === 'BIWEEKLY' || form.payCycle === 'WEEKLY') && !isRealDate(form.payAnchorDate)) errors.payAnchorDate = V.required(F.payAnchorDate)
  if (form.payCycle === 'DAILY' && form.workDays.length === 0) errors.workDays = F.selectWorkDays
  return errors
}

/** 입력란 → 요청. 유형을 바꾸지 않으면 일정 필드를 보내지 않는다. 월 소득이 비어 있으면 만들지 않는다. */
export function toIncomeRequest(form: IncomeForm): IncomeSimulationRequest | null {
  const income = digitsToAmount(form.requestedMonthlyIncome)
  if (income === null) return null
  const body: IncomeSimulationRequest = { requestedMonthlyIncome: income, targetSavings: digitsToAmount(form.targetSavings) }
  if (form.payCycle === '') return body
  body.payCycle = form.payCycle
  if (form.payCycle === 'MONTHLY') body.payday = Number(form.payday)
  if (form.payCycle === 'BIWEEKLY' || form.payCycle === 'WEEKLY') body.payAnchorDate = form.payAnchorDate
  if (form.payCycle === 'DAILY') body.workDays = sortWorkDays(form.workDays)
  return body
}
