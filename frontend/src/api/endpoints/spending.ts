// 기간별 소비 요약 S1 (API §5.6). 거래 내역 KPI와 목록 기간(from·to)의 기준이다. 합계를 화면에서 계산하지 않는다.
import { ApiContractError, addMonths, isNullableString, isDate, isOneOf, isRecord, isSafeInt } from '../contract'
import { request } from '../http'
import type { SpendingAnomaly, SpendingAnomalyPage, SpendingCategory, SpendingMonth, SpendingOverview, SpendingPeriod, SpendingSummary } from '../types'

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

// ── P7-7 이상 지출 목록 S4 (API §5.7) ──

export const SPENDING_ANOMALIES_PATH = '/me/spending/anomalies'

function parseAnomaly(raw: unknown, from: string, to: string): SpendingAnomaly | null {
  if (!isRecord(raw)) return null
  const r = raw
  if (!isSafeInt(r.transactionId) || !isDate(r.transactedOn) || r.transactedOn < from || r.transactedOn > to) return null
  if (typeof r.description !== 'string' || typeof r.category !== 'string' || !isNullableString(r.displayName) || !isSafeInt(r.amount)) return null
  if (typeof r.baselineStatus !== 'string') return null
  // 비교 값은 AVAILABLE일 때만 있다. 어긋난 응답을 0원이나 빈 값으로 보여 주지 않는다.
  const { baselineAverage, excessAmount } = r
  if (r.baselineStatus === 'AVAILABLE') {
    if (typeof baselineAverage !== 'string' || !/^\d+\.\d{2}$/.test(baselineAverage) || !isSafeInt(excessAmount)) return null
  } else if (baselineAverage !== null || excessAmount !== null) return null
  return {
    transactionId: r.transactionId,
    transactedOn: r.transactedOn,
    description: r.description,
    category: r.category,
    displayName: r.displayName,
    amount: r.amount,
    baselineStatus: r.baselineStatus,
    baselineAverage: baselineAverage as string | null,
    excessAmount: excessAmount as number | null,
  }
}

export function parseSpendingAnomalies(data: unknown, asked: SpendingPeriod): SpendingAnomalyPage {
  const fail = () => new ApiContractError('spending anomalies')
  if (!isRecord(data)) throw fail()
  const r = data
  const { from, to } = r
  if (r.period !== asked || !isDate(from) || !isDate(to) || from > to || !Array.isArray(r.items)) throw fail()
  if (typeof r.analysisPending !== 'boolean' || !isOneOf(r.analysisIntegrity, ['OK', 'UNRESOLVED'] as const)) throw fail()
  if (typeof r.hasNext !== 'boolean' || !isNullableString(r.nextCursor) || r.hasNext !== (r.nextCursor !== null)) throw fail()
  const items = r.items.map((raw) => parseAnomaly(raw, from, to))
  if (!items.every((i) => i !== null)) throw fail()
  return { period: asked, from, to, items, nextCursor: r.nextCursor, hasNext: r.hasNext, analysisPending: r.analysisPending, analysisIntegrity: r.analysisIntegrity }
}

/** 커서에는 기간이 없으므로 다음 쪽도 처음과 같은 기간으로 보낸다. */
export async function fetchSpendingAnomalies(period: SpendingPeriod, limit: number, cursor: string | null, signal?: AbortSignal): Promise<SpendingAnomalyPage> {
  const params: Record<string, string | number> = { period, limit }
  if (cursor !== null) params.cursor = cursor
  const res = await request<unknown>('GET', SPENDING_ANOMALIES_PATH, { params, signal })
  return parseSpendingAnomalies(res.data, period)
}
