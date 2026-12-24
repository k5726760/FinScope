// 개발 전용 소득 시뮬레이션 Mock(FINSCOPE_DEV_MOCK). 입력 검사 순서와 응답 모양(API §5.4)을 흉내 내며 실제 연동 검증이 아니다.
// 재무정보를 바꾸지 않는다. 회당 지급액 버림과 예산 계산식은 API §5.4와 같다.
import { addDays, addMonths } from '@/api/contract'
import type { PayCycle, ProfileResponse, RunwayResponse } from '@/api/types'
import type { TxMockReply } from './transactionMocks'

const FIELDS = ['requestedMonthlyIncome', 'targetSavings', 'payCycle', 'payday', 'payAnchorDate', 'workDays']
const MAX = 999_999_999_999

function invalid(field: string, reason: string, message: string): TxMockReply {
  const errors = [{ field, reason, message }]
  return { status: 400, data: { code: 'INVALID_REQUEST', message: '입력값이 올바르지 않습니다.', timestamp: new Date().toISOString(), traceId: 'dev-mock-income', errors }, delayMs: 300 }
}

/** 월 소득 → 회당 지급액 → 다시 월 소득(원 단위 버림). */
function payOf(cycle: PayCycle, monthly: number, workDays: number): { pay: number; effective: number } {
  if (cycle === 'NONE' || cycle === 'IRREGULAR') return { pay: 0, effective: 0 }
  const perYear = cycle === 'MONTHLY' ? 12 : cycle === 'BIWEEKLY' ? 26 : cycle === 'WEEKLY' ? 52 : 52 * workDays
  const pay = Math.floor((monthly * 12) / perYear)
  return { pay, effective: Math.floor((pay * perYear) / 12) }
}

export function mockIncomeSimulation(
  p: ProfileResponse,
  rawData: unknown,
  runway: (p: ProfileResponse, income: number) => RunwayResponse,
  mismatch: boolean,
): TxMockReply {
  const body = (typeof rawData === 'string' ? JSON.parse(rawData) : rawData) as Record<string, unknown>
  for (const k of Object.keys(body)) if (!FIELDS.includes(k)) return invalid(k, 'unknown or not allowed field', '이 요청에서 지원하지 않는 입력 항목입니다.')
  const isAmount = (v: unknown): v is number => typeof v === 'number' && Number.isInteger(v) && v >= 0 && v <= MAX
  const n = body.requestedMonthlyIncome
  if (!isAmount(n)) return invalid('requestedMonthlyIncome', 'must not be null', '변경할 월 소득을 입력해 주세요.')
  if (body.targetSavings !== undefined && body.targetSavings !== null && !isAmount(body.targetSavings)) {
    return invalid('targetSavings', 'must be an integer between 0 and 999999999999', '목표 저축액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.')
  }
  const savings = body.targetSavings === undefined ? p.targetSavings : ((body.targetSavings as number | null) ?? 0)
  const target = body.payCycle as PayCycle | undefined
  if (!target && n > 0 && (p.payCycle === 'NONE' || p.payCycle === 'IRREGULAR')) return invalid('payCycle', 'required to change income', '변경할 소득 유형을 함께 입력해 주세요.')
  if (target === 'NONE' && n > 0) return invalid('requestedMonthlyIncome', 'must be 0 when payCycle is NONE', '소득 유형이 정기 소득 없음이면 월 소득은 0원이어야 합니다.')
  const cycle = target ?? p.payCycle
  const workDays = ((body.workDays as string[] | undefined) ?? p.workDays ?? []).length

  const c = p.monthlyIncome
  const { pay, effective: e } = !target && n === c ? { pay: p.payAmount, effective: c } : payOf(cycle, n, workDays)
  const after = runway({ ...p, payday: (body.payday as number | undefined) ?? p.payday }, e)
  const l = after.longTermMonthlyExpense + (mismatch ? 1_000 : 0)
  const month = after.forecast.targetMonth
  const days = Number((addDays(`${addMonths(month, 1)}-01`, -1) ?? '').slice(8, 10))
  const extra = Math.max(0, e - c - Math.max(0, l - c) - savings)
  const shortfall = Math.max(0, savings - Math.max(0, e - l))
  const { forecast, staleBalance, incomeBasis: _basis, expectedMonthlyIncome: _expected, expectedNetCashflow: _net, ...result } = after
  return {
    status: 200,
    delayMs: 300,
    data: {
      currentMonthlyIncome: c,
      requestedMonthlyIncome: n,
      effectiveMonthlyIncome: e,
      simulatedPayAmount: pay,
      changeType: e === c ? 'UNCHANGED' : e === 0 ? 'STOPPED' : e > c ? 'INCREASE' : 'DECREASE',
      incomeChange: e - c,
      currentNetCashflow: c - l,
      newNetCashflow: e - l,
      existingDeficit: Math.max(0, l - c),
      newMonthlyDeficit: Math.max(0, l - e),
      targetSavings: savings,
      savingsStatus: savings === 0 ? 'NO_TARGET' : shortfall === 0 ? 'ACHIEVABLE' : 'NOT_ACHIEVABLE',
      savingsShortfall: shortfall,
      monthlySurplusAfterSavings: e - l - savings,
      requiredExpenseReduction: { toBreakEven: Math.max(0, l - e), toMeetSavings: Math.max(0, l + savings - e) },
      extraMonthlyBudget: extra,
      extraDailyBudget: Math.floor(extra / days),
      newRunway: { ...result, longTermMonthlyExpense: l, netCashflow: e - l },
      forecast,
      staleBalance,
      expectedMonthlyIncome: cycle === 'IRREGULAR' ? n : null,
    },
  }
}
