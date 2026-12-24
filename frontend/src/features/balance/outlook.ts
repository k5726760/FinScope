// 잔액 전망 표시 규칙. 서버가 준 금액·날짜·상태를 고르고 형식만 바꾼다. 월중 잔액을 만들거나 다시 계산하지 않는다.
// 차트 값은 월말 잔액이고 소진일·부족일은 월중 날짜라서, 두 값이 달라 보이는 이유를 여기서 문장으로 만든다(P7-8 D3).
import { addMonths } from '@/api/contract'
import type { MonthlyBalance, RunwayResult } from '@/api/types'
import { monthText } from '@/components/charts/balancePoints'
import type { ChartMarker } from '@/components/charts/longChart'
import { formatLocalDate, formatWon } from '@/utils/format'
import { BALANCE_TEXT as T } from './texts'

/** 기준 월과 그 뒤 12개월의 월말 */
export const SHORT_RANGE_POINTS = 13
const MONTHS_AHEAD = 6

/** 잔액 기준 월에서 6개월 뒤의 달. 배열 순서가 아니라 달 이름으로 찾는다. */
export const sixMonthsLater = (targetMonth: string): string => addMonths(targetMonth, MONTHS_AHEAD)

export function balanceOf(balances: readonly MonthlyBalance[], month: string): number | null {
  return balances.find((b) => b.month === month)?.endBalance ?? null
}

/** "2027-09-19" → "9월 19일" */
export const dayText = (date: string): string => `${Number(date.slice(5, 7))}월 ${Number(date.slice(8, 10))}일`

export interface LowEvent {
  kind: 'depletion' | 'shortage'
  date: string
}

/** 잔액이 처음 0원 이하가 되는 날. 서버가 준 날짜가 없으면 null. */
export function lowEventOf(r: Pick<RunwayResult, 'depletionDate' | 'shortageDate'>): LowEvent | null {
  if (r.depletionDate !== null) return { kind: 'depletion', date: r.depletionDate }
  if (r.shortageDate !== null) return { kind: 'shortage', date: r.shortageDate }
  return null
}

/** 차트 점선과 표에 함께 쓰는 표시. prefix는 비교 화면에서 어느 소득인지 붙일 때만 쓴다. */
export function markerOf(e: LowEvent, prefix = ''): ChartMarker {
  const mark = e.kind === 'depletion' ? T.depletionMark : T.shortageMark
  return { month: e.date.slice(0, 7), label: prefix + mark(dayText(e.date)) }
}

/** 차트 범위 밖의 날짜는 연도까지 말한다("소진 예상 2029년 3월 5일"). */
export function longEventLabel(e: LowEvent): string {
  return (e.kind === 'depletion' ? T.depletionMark : T.shortageMark)(`${e.date.slice(0, 4)}년 ${dayText(e.date)}`)
}

/** 0원 이하가 되는 날이 있는데 그달 월말이 0원보다 클 때만 이유를 설명한다. 그 사이에 잔액을 늘리는 것은 소득뿐이다. */
export function midMonthNote(r: Pick<RunwayResult, 'depletionDate' | 'shortageDate' | 'monthlyBalances'>): string | null {
  const e = lowEventOf(r)
  if (e === null) return null
  const end = balanceOf(r.monthlyBalances, e.date.slice(0, 7))
  return end !== null && end > 0 ? T.midMonth(dayText(e.date), `${Number(e.date.slice(5, 7))}월`, formatWon(end)) : null
}

export interface OutlookRow {
  label: string
  value: string
  negative?: boolean
}

/** 상태별로 필요한 값([명세] §6.4). */
export function outlookRows(r: RunwayResult): OutlookRow[] {
  const min = { label: T.minBalance, value: formatWon(r.minBalance), negative: r.minBalance < 0 }
  if (r.status === 'CASH_SHORTAGE') {
    const recovery = r.recoveryDate === null ? T.noRecovery : (formatLocalDate(r.recoveryDate) ?? '')
    return [
      { label: T.shortageDate, value: formatLocalDate(r.shortageDate) ?? '' },
      { label: T.recoveryDate, value: r.recoveryDate !== null && r.recoveryDate === r.shortageDate ? `${recovery} (${T.sameDay})` : recovery },
      min,
    ]
  }
  if (r.status === 'DEPLETING' && r.runwayDays !== null && r.runwayMonths !== null && r.depletionMonth !== null) {
    // 한 달이 안 되면 "0.0개월" 대신 서버가 준 일수로 말한다(D4).
    return [
      { label: T.remaining, value: Number(r.runwayMonths) < 1 ? T.days(r.runwayDays) : T.months(r.runwayMonths) },
      { label: T.depletionMonth, value: monthText(r.depletionMonth) },
      min,
    ]
  }
  return [min]
}

/** 서버의 10진수 문자열("25085.71")에 쉼표만 넣는다. 반올림하지 않는다. */
export function formatDecimalWon(text: string): string {
  const [whole = '', fraction] = text.split('.')
  return `${whole.replace(/\B(?=(\d{3})+(?!\d))/g, ',')}${fraction === undefined ? '' : `.${fraction}`}원`
}
