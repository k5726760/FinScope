// 월말 예상 잔액의 표시 값. 서버가 준 순서와 금액을 그대로 쓰고 점을 만들거나 고치지 않는다.
import type { MonthlyBalance } from '@/api/types'
import { formatWon } from '@/utils/format'

/** "2027-06" → "2027년 6월" */
export function monthText(month: string): string {
  return `${month.slice(0, 4)}년 ${Number(month.slice(5, 7))}월`
}

export const monthEndText = (month: string): string => `${monthText(month)} 말`

/** 가로축 글자. 1월과 첫 달에만 연도를 덧붙인다. 바로 다음이 1월이면 연도가 겹치므로 첫 달에는 붙이지 않는다. */
export function monthAxisLabels(points: readonly Pick<MonthlyBalance, 'month'>[]): (string | string[])[] {
  const isJanuary = (p: Pick<MonthlyBalance, 'month'> | undefined) => p?.month.endsWith('-01') === true
  return points.map((p, i) => {
    const month = `${Number(p.month.slice(5, 7))}월`
    return isJanuary(p) || (i === 0 && !isJanuary(points[1])) ? [month, `${p.month.slice(0, 4)}년`] : month
  })
}

/** 차트 요약. 첫 달과 마지막 달의 서버 값만 말한다. */
export function balanceSummary(points: readonly MonthlyBalance[]): string {
  const say = (p: MonthlyBalance | undefined) => (p ? `${monthEndText(p.month)} ${formatWon(p.endBalance)}` : '')
  return `월말 예상 잔액 차트. ${say(points[0])}, ${say(points[points.length - 1])}.`
}
