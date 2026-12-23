// 거래 내역 기간·KPI 규칙 (P7_FINAL_UI_SPEC D8·§6.6). 날짜 문자열 비교·달력 계산만 하고 금융 값은 계산하지 않는다.
// - 기본 4개 기간의 목록 기간은 화면이 계산하지 않고 S1 응답의 from·to를 쓴다.
// - 직접 선택은 목록만. 같은 세션에서 이미 받은 S1 응답 중 기간이 정확히 같은 것이 있을 때만 그 KPI를 쓴다(추가 요청 없음).
import type { SpendingPeriod, SpendingSummary } from '@/api/types'
import { isRealDate } from '@/features/finance/kstDate'

export type PeriodChoice = SpendingPeriod | 'CUSTOM'

export const PERIOD_OPTIONS: readonly { value: PeriodChoice; label: string }[] = [
  { value: 'THIS_MONTH', label: '이번 달' },
  { value: 'LAST_MONTH', label: '지난달' },
  { value: 'LAST_3_MONTHS', label: '3개월' },
  { value: 'LAST_6_MONTHS', label: '6개월' },
  { value: 'CUSTOM', label: '직접 선택' },
]

export interface DateRange {
  from: string
  to: string
}

export type RangeError = 'fromRequired' | 'toRequired' | 'fromInvalid' | 'toInvalid' | 'order'

/** 직접 선택 입력 검사. 시작일이 종료일보다 뒤면 요청하지 않는다(서버는 이 경우를 거부하지 않고 빈 목록을 준다). */
export function validateRange(from: string, to: string): RangeError | null {
  if (from === '') return 'fromRequired'
  if (!isRealDate(from)) return 'fromInvalid'
  if (to === '') return 'toRequired'
  if (!isRealDate(to)) return 'toInvalid'
  if (from > to) return 'order'
  return null
}

/** "YYYY-MM" → 그 달 1일~말일(직접 선택의 빠른 입력). 형식이 아니면 null. */
export function monthRange(month: string): DateRange | null {
  const m = /^(\d{4})-(\d{2})$/.exec(month)
  if (!m) return null
  const year = Number(m[1])
  const mon = Number(m[2])
  if (year < 1 || mon < 1 || mon > 12) return null
  const last = new Date(Date.UTC(year, mon, 0)).getUTCDate()
  const mm = String(mon).padStart(2, '0')
  return { from: `${m[1]}-${mm}-01`, to: `${m[1]}-${mm}-${String(last).padStart(2, '0')}` }
}

/**
 * 직접 선택 기간과 정확히 같은 기간의 S1 응답을 찾는다. 받은 응답 가운데 가장 최근 서버 날짜(today)와 같은 날 받은 것만 본다
 * (자정을 넘겨 받은 이전 날짜 응답의 기간은 쓰지 않는다). 없으면 null → KPI 자리에 안내.
 */
export function matchSummary(cache: Iterable<SpendingSummary>, range: DateRange): SpendingSummary | null {
  const all = [...cache]
  if (all.length === 0) return null
  const latest = all.reduce((a, s) => (s.today > a ? s.today : a), all[0]!.today)
  return all.find((s) => s.today === latest && s.from === range.from && s.to === range.to) ?? null
}

/** "YYYY-MM-DD ~ YYYY-MM-DD" 표시(형식 변환만). */
export function rangeLabel(range: DateRange): string {
  return `${range.from.replace(/-/g, '.')} ~ ${range.to.replace(/-/g, '.')}`
}
