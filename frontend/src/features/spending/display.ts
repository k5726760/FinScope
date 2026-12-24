// 소비 분석의 표시 규칙. 서버 값을 고르고 형식만 바꾼다. 금액이나 비율을 합치거나 고치지 않는다.
import type { SpendingAnomaly, SpendingCategory, SpendingMonth } from '@/api/types'
import { formatWon } from '@/utils/format'
import { monthText } from '@/components/charts/balancePoints'
import { SPENDING_TEXT as T } from './texts'

export const categoryName = (c: Pick<SpendingCategory, 'category' | 'displayName'>): string => c.displayName ?? c.category

/** 도넛 조각 색(확정 시안). 앞의 세 카테고리만 색을 나누고 나머지는 같은 옅은 색으로 각각 그린다(D3). */
export const DONUT_COLORS = ['#477eaf', '#8dafce', '#8797a9'] as const
export const DONUT_REST = '#d5dce3'
export const donutColor = (index: number): string => DONUT_COLORS[index] ?? DONUT_REST

export interface LegendItem {
  key: string
  name: string
  color: string
  /** 서버 비율 문자열. 여러 카테고리를 묶어 부르는 줄에는 없다(합치지 않는다) */
  share: string | null
}

export function donutLegend(categories: readonly SpendingCategory[]): LegendItem[] {
  const one = (c: SpendingCategory, i: number): LegendItem => ({ key: c.category, name: categoryName(c), color: donutColor(i), share: c.share })
  const top = DONUT_COLORS.length
  if (categories.length <= top + 1) return categories.map(one)
  return [...categories.slice(0, top).map(one), { key: '', name: T.others(categories.length - top), color: DONUT_REST, share: null }]
}

/** 막대 폭에만 쓴다. */
export const barWidth = (share: string): string => `${Math.min(100, Math.max(0, Number(share) || 0))}%`

export const trendMonthText = (m: SpendingMonth): string => (m.partial ? T.partialMonth(monthText(m.month)) : monthText(m.month))

/** "2026.07 ~ 2026.12" */
export function trendRange(trend: readonly SpendingMonth[]): string {
  const say = (m: SpendingMonth | undefined) => m?.month.replace('-', '.') ?? ''
  return `${say(trend[0])} ~ ${say(trend[trend.length - 1])}`
}

export function trendSummary(trend: readonly SpendingMonth[]): string {
  const say = (m: SpendingMonth | undefined) => (m ? `${trendMonthText(m)} ${formatWon(m.totalSpent)}` : '')
  return `월별 소비 차트. ${say(trend[0])}, ${say(trend[trend.length - 1])}.`
}

/** 평소와 비교한 안내(명세 §6.7). 비교할 수 있으면 null이고 증가액을 따로 보여 준다. */
export function baselineMessage(a: Pick<SpendingAnomaly, 'baselineStatus'>): string | null {
  if (a.baselineStatus === 'AVAILABLE') return null
  if (a.baselineStatus === 'ANALYSIS_PENDING') return T.anomaliesPending
  if (a.baselineStatus === 'INSUFFICIENT_BASELINE') return T.baselineShort
  return T.baselineUnknown
}
