// 기간별 소비 요약 S1 (API §5.6). 거래 내역 KPI와 목록 기간(from·to)의 기준이다. 합계를 화면에서 계산하지 않는다.
import { ApiContractError, isDate, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { SpendingPeriod, SpendingSummary } from '../types'

export const SPENDING_SUMMARY_PATH = '/me/spending/summary'
export const SPENDING_PERIODS: readonly SpendingPeriod[] = ['THIS_MONTH', 'LAST_MONTH', 'LAST_3_MONTHS', 'LAST_6_MONTHS']

export function parseSpendingSummary(data: unknown, asked: SpendingPeriod): SpendingSummary {
  if (!isRecord(data)) throw new ApiContractError('spending summary')
  const r = data
  if (r.period !== asked) throw new ApiContractError('spending summary')
  if (!isDate(r.from) || !isDate(r.to) || !isDate(r.today) || r.from > r.to) throw new ApiContractError('spending summary')
  if (!isSafeInt(r.incomeTotal) || !isSafeInt(r.totalSpent) || !isSafeInt(r.netAmount)) throw new ApiContractError('spending summary')
  if (typeof r.analysisPending !== 'boolean' || typeof r.computedAt !== 'string') throw new ApiContractError('spending summary')
  return {
    period: asked,
    from: r.from,
    to: r.to,
    today: r.today,
    incomeTotal: r.incomeTotal,
    totalSpent: r.totalSpent,
    netAmount: r.netAmount,
    analysisPending: r.analysisPending,
    computedAt: r.computedAt,
  }
}

export async function fetchSpendingSummary(period: SpendingPeriod, signal?: AbortSignal): Promise<SpendingSummary> {
  const res = await request<unknown>('GET', SPENDING_SUMMARY_PATH, { params: { period }, signal })
  return parseSpendingSummary(res.data, period)
}
