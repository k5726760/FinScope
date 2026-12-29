// 홈 카드의 표시 규칙. 서버 값을 고르고 형식만 바꾼다. 여기서 만든 비율은 막대 폭과 글자 크기에만 쓰고 화면에 숫자로 보이지 않는다.
import { analysisDay } from '@/api/endpoints/budget'
import type { DailyBudgetResponse, ForecastQuality } from '@/api/types'
import type { AnalysisResource } from '@/composables/useAnalysisWaitCoordinator'
import { formatKstDate } from '@/utils/format'
import { HOME_TEXT as T } from './texts'

/** 홈 소비 분석에 보이는 카테고리 수. 서버가 준 순서 그대로 앞에서부터 고르고 나머지를 합치지 않는다. */
export const HOME_CATEGORY_COUNT = 5

/** 홈 잔액 차트의 점 개수: 기준 월부터 7개 월말. 서버가 준 앞 7개를 그대로 쓴다. */
export const HOME_BALANCE_MONTHS = 7

const WEEK_MS = 7 * 24 * 3_600_000

/** 저장된 분석 결과를 쓴 응답이 만든 지 7일 이상이면 만든 날(KST). 서버 시각 두 개로만 정한다(명세 §6.9). */
export function oldResultDate(f: Pick<ForecastQuality, 'source' | 'generatedAt' | 'computedAt'>): string | null {
  if (f.source !== 'SNAPSHOT' || f.generatedAt === null) return null
  const age = Date.parse(f.computedAt) - Date.parse(f.generatedAt)
  return age >= WEEK_MS ? formatKstDate(f.generatedAt) : null
}

export interface QualityNotes {
  unresolved: boolean
  /** 결과를 낮은 신뢰도로 계산했을 때. 예측을 쓰지 않는 값에는 없다. */
  low?: boolean
  oldDate: string | null
}

export const NO_NOTES: QualityNotes = { unresolved: false, oldDate: null }

export function qualityNotes(f: ForecastQuality): QualityNotes {
  return { unresolved: f.analysisIntegrity === 'UNRESOLVED', low: f.lowConfidence, oldDate: oldResultDate(f) }
}

/** 앞 카드에서 이미 알린 내용은 다음 카드에서 되풀이하지 않는다. */
export function withoutShown(notes: QualityNotes, shown: QualityNotes): QualityNotes {
  return {
    unresolved: notes.unresolved && !shown.unresolved,
    low: notes.low && !shown.low,
    oldDate: notes.oldDate === shown.oldDate ? null : notes.oldDate,
  }
}

export type BudgetState = 'unavailable' | 'zero' | 'normal' | 'allUsed' | 'exceeded'

export interface BudgetView {
  state: BudgetState
  title: string
  /** 예산 기준일이 오늘이 아닐 때만 */
  basis: string | null
  dailyBudget: number | null
  spent: number
  remaining: number | null
  /** 계산할 수 없는 이유. 서버 응답으로 알 수 있을 때만 */
  reason: string | null
  /** 막대 폭(%). 예산이 없거나 0원이면 막대를 그리지 않는다 */
  barWidth: number | null
}

export function budgetView(b: DailyBudgetResponse): BudgetView {
  const day = analysisDay(b)
  const today = b.analysisDate === b.today
  const base = {
    title: today ? T.budgetToday : T.budget,
    basis: today ? null : T.basisDate(b.analysisDate),
    dailyBudget: b.dailyBudget,
    spent: day.variableSpent,
    remaining: day.remaining,
    reason: null,
    barWidth: null,
  }
  if (b.dailyBudget === null) {
    const reason =
      b.forecast.source === 'SIMPLE_AVERAGE' ? T.budgetUnavailableAverage : b.forecast.snapshotMonth !== null ? T.budgetUnavailablePrevious : null
    return { ...base, state: 'unavailable', reason }
  }
  if (b.dailyBudget === 0) return { ...base, state: 'zero' }
  if (day.exceeded) return { ...base, state: 'exceeded', barWidth: 100 }
  if (day.remaining === 0) return { ...base, state: 'allUsed', barWidth: 100 }
  return { ...base, state: 'normal', barWidth: Math.min(1, Math.max(0, day.variableSpent / b.dailyBudget)) * 100 }
}

/**
 * 금액 글자 크기 비율(글자 크기 = 칸 폭 ÷ 이 값). 가장 긴 금액이 칸 안에 한 줄로 들어가는 크기를 고른다.
 * 숫자·쉼표·부호·"원"을 평균 0.6em으로 넉넉히 잡고, 짧은 금액이 지나치게 커지지 않게 아래를 6으로 막는다.
 */
export function fitRatio(texts: readonly string[]): number {
  return Math.round(Math.max(6, ...texts.map((t) => t.length * 0.6)) * 100) / 100
}

/** 카드가 오류를 보여 주고 다시 시도하는 데 필요한 것만. */
export type Failable = Pick<AnalysisResource<unknown>, 'error' | 'blockedSeconds'>
