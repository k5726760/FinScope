// 공통 예측 품질 객체 검사 (API §5.0). 런웨이와 일일 예산이 함께 쓴다.
import { isDate, isMonth, isNullable, isOneOf, isRecord, isTimestamp } from '../contract'
import type { ForecastQuality } from '../types'

const SOURCES = ['ANALYTICS', 'SNAPSHOT', 'SIMPLE_AVERAGE'] as const
const REASONS = ['ANALYTICS_OUTAGE', 'INPUT_LIMIT'] as const
const SCOPES = ['VARIABLE_ONLY', 'TOTAL_EXPENSE'] as const
const INTEGRITY = ['OK', 'UNRESOLVED'] as const

/** 계약과 다르면 null. 값을 채우거나 고치지 않는다. */
export function parseForecastQuality(v: unknown): ForecastQuality | null {
  if (!isRecord(v)) return null
  const { source, fallbackReason, snapshotMonth, generatedAt } = v
  if (!isOneOf(source, SOURCES) || !(fallbackReason === null || isOneOf(fallbackReason, REASONS))) return null
  if (typeof v.degraded !== 'boolean' || typeof v.lowConfidence !== 'boolean' || typeof v.forecastRefreshFailed !== 'boolean') return null
  if (!isOneOf(v.dailyAverageScope, SCOPES) || !isOneOf(v.analysisIntegrity, INTEGRITY)) return null
  if (!isMonth(v.targetMonth) || !isMonth(v.resultTargetMonth) || !isNullable(snapshotMonth, isMonth)) return null
  if (!isDate(v.dataAsOfDate) || !isTimestamp(v.computedAt) || !isNullable(generatedAt, isTimestamp)) return null
  // 폴백 이유는 폴백일 때만, 스냅샷 정보는 스냅샷일 때만 있다.
  if ((source === 'ANALYTICS') !== (fallbackReason === null)) return null
  if (source !== 'SNAPSHOT' && (snapshotMonth !== null || generatedAt !== null)) return null
  return {
    source,
    fallbackReason,
    degraded: v.degraded,
    lowConfidence: v.lowConfidence,
    dailyAverageScope: v.dailyAverageScope,
    targetMonth: v.targetMonth,
    resultTargetMonth: v.resultTargetMonth,
    snapshotMonth,
    dataAsOfDate: v.dataAsOfDate,
    generatedAt,
    computedAt: v.computedAt,
    analysisIntegrity: v.analysisIntegrity,
    forecastRefreshFailed: v.forecastRefreshFailed,
  }
}
