// 기간별 소비 요약 S1 (API §5.6). 거래 내역 KPI와 목록 기간(from·to)의 기준이다. 합계를 화면에서 계산하지 않는다.
import { ApiContractError, addMonths, isNullableString, isDate, isOneOf, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { SpendingCategory, SpendingMonth, SpendingOverview, SpendingPeriod, SpendingSummary } from '../types'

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

// ── P7-6B 홈·소비 분석이 쓰는 전체 응답 ──

const TREND_MONTHS = 6

function isCount(v: unknown): v is number {
  return isSafeInt(v) && v >= 0
}

function parseCategories(v: unknown): SpendingCategory[] | null {
  if (!Array.isArray(v)) return null
  const seen = new Set<string>()
  const out: SpendingCategory[] = []
  for (const raw of v) {
    if (!isRecord(raw) || typeof raw.category !== 'string' || raw.category === '' || seen.has(raw.category)) return null
    if (!isNullableString(raw.displayName) || !isSafeInt(raw.amount) || !isCount(raw.count)) return null
    if (typeof raw.share !== 'string' || !/^\d+\.\d{2}$/.test(raw.share)) return null
    seen.add(raw.category)
    out.push({ category: raw.category, displayName: raw.displayName, amount: raw.amount, share: raw.share, count: raw.count })
  }
  return out
}

function parseTrend(v: unknown, lastMonth: string): SpendingMonth[] | null {
  if (!Array.isArray(v) || v.length !== TREND_MONTHS) return null
  const out: SpendingMonth[] = []
  for (const [i, raw] of v.entries()) {
    if (!isRecord(raw) || raw.month !== addMonths(lastMonth, i - (TREND_MONTHS - 1))) return null
    if (!isSafeInt(raw.totalSpent) || typeof raw.partial !== 'boolean') return null
    out.push({ month: raw.month, totalSpent: raw.totalSpent, partial: raw.partial })
  }
  return out
}

/** 전체 필드 검사. 공통 필드는 거래 내역 화면과 같은 검사를 쓴다. */
export function parseSpendingOverview(data: unknown, asked: SpendingPeriod): SpendingOverview {
  const base = parseSpendingSummary(data, asked)
  const fail = () => new ApiContractError('spending summary')
  if (!isRecord(data)) throw fail()
  const r = data
  if (!isSafeInt(r.fixedSpent) || !isSafeInt(r.variableSpent) || !isSafeInt(r.unclassifiedSpent) || !isSafeInt(r.anomalySpent)) throw fail()
  if (!isCount(r.anomalyCount) || !isCount(r.observedDays) || !isCount(r.periodDays)) throw fail()
  if (!isOneOf(r.analysisIntegrity, ['OK', 'UNRESOLVED'] as const)) throw fail()
  const categories = parseCategories(r.categories)
  const monthlyTrend = parseTrend(r.monthlyTrend, base.to.slice(0, 7))
  if (!categories || !monthlyTrend) throw fail()
  return {
    ...base,
    fixedSpent: r.fixedSpent,
    variableSpent: r.variableSpent,
    unclassifiedSpent: r.unclassifiedSpent,
    anomalySpent: r.anomalySpent,
    anomalyCount: r.anomalyCount,
    categories,
    monthlyTrend,
    observedDays: r.observedDays,
    periodDays: r.periodDays,
    analysisIntegrity: r.analysisIntegrity,
  }
}

export async function fetchSpendingOverview(period: SpendingPeriod, signal?: AbortSignal): Promise<SpendingOverview> {
  const res = await request<unknown>('GET', SPENDING_SUMMARY_PATH, { params: { period }, signal })
  return parseSpendingOverview(res.data, period)
}
