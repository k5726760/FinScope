// 잔액 전망 표시 규칙. 기대값은 여기에 직접 적는다.
import { describe, expect, it } from 'vitest'
import type { MonthlyBalance, RunwayResult } from '@/api/types'
import { balanceOf, dayText, formatDecimalWon, longEventLabel, lowEventOf, markerOf, midMonthNote, outlookRows, sixMonthsLater } from '../outlook'

const BASE: RunwayResult = {
  status: 'SUSTAINABLE', monthlyIncome: 0, longTermMonthlyExpense: 0, netCashflow: 0, startDate: '2026-12-23', depletionDate: null, depletionMonth: null,
  depletesBeyondHorizon: false, shortageDate: null, minBalance: 0, recoveryDate: null, runwayDays: null, runwayMonths: null, monthlyBalances: [],
}
const DEPLETING: RunwayResult = {
  ...BASE, status: 'DEPLETING', depletionDate: '2027-09-19', depletionMonth: '2027-09', runwayDays: 270, runwayMonths: '8.8', minBalance: -10,
  monthlyBalances: [{ month: '2027-08', endBalance: 5 }, { month: '2027-09', endBalance: 904_815 }],
}
const withEnd = (r: RunwayResult, endBalance: number): RunwayResult => ({ ...r, monthlyBalances: r.monthlyBalances.map((b) => (b.month === '2027-09' ? { ...b, endBalance } : b)) })

describe('6개월 뒤 잔액', () => {
  it('배열 순서가 아니라 달 이름으로 찾고, 없으면 null이다(0원과 구분)', () => {
    const list: MonthlyBalance[] = [{ month: '2027-06', endBalance: 0 }, { month: '2026-12', endBalance: 7 }]
    expect(sixMonthsLater('2026-12')).toBe('2027-06')
    expect(sixMonthsLater('2026-07')).toBe('2027-01')
    expect([balanceOf(list, '2027-06'), balanceOf(list, '2027-05')]).toEqual([0, null])
  })
})

describe('월중 날짜와 월말 잔액', () => {
  it('소진된 달의 월말이 0원보다 크면 이유를 서버 값으로 설명한다', () => {
    expect(midMonthNote(DEPLETING)).toBe('9월 19일에는 잔액이 0원 이하로 내려가지만, 그 뒤 소득이 들어와 9월 말에는 904,815원이 될 것으로 예상됩니다.')
  })
  it('일시 부족에도 같은 규칙을 쓴다', () => {
    const r: RunwayResult = { ...BASE, status: 'CASH_SHORTAGE', shortageDate: '2026-12-24', recoveryDate: '2026-12-25', monthlyBalances: [{ month: '2026-12', endBalance: 1_427_494 }] }
    expect(midMonthNote(r)).toContain('12월 말에는 1,427,494원이')
  })
  it('그달 월말도 0원 이하이거나 달을 찾지 못하면 설명을 만들지 않는다', () => {
    expect(midMonthNote(withEnd(DEPLETING, 0))).toBeNull()
    expect(midMonthNote(withEnd(DEPLETING, -246_542))).toBeNull()
    expect(midMonthNote({ ...DEPLETING, monthlyBalances: [] })).toBeNull()
    expect(midMonthNote(BASE)).toBeNull()
  })
  it('차트 표시는 그 달과 날짜만 담고 금액을 만들지 않는다', () => {
    const e = lowEventOf(DEPLETING)!
    expect(markerOf(e)).toEqual({ month: '2027-09', label: '소진 예상 9월 19일' })
    expect(markerOf(e, '변경 소득 ').label).toBe('변경 소득 소진 예상 9월 19일')
    expect(markerOf({ kind: 'shortage', date: '2026-12-04' }).label).toBe('부족 예상 12월 4일')
    expect(longEventLabel(e)).toBe('소진 예상 2027년 9월 19일')
    expect(lowEventOf(BASE)).toBeNull()
    expect(dayText('2027-01-05')).toBe('1월 5일')
  })
})

describe('상태별 값', () => {
  const rows = (r: RunwayResult) => outlookRows(r).map((x) => [x.label, x.value])
  it('소진: 남은 기간, 소진 예정 월, 최저 잔액', () => {
    expect(rows(DEPLETING)).toEqual([['남은 기간', '8.8개월'], ['소진 예정 월', '2027년 9월'], ['최저 예상 잔액', '−10원']])
  })
  it('한 달이 안 되면 서버의 일수로 말한다("0.0개월" 금지)', () => {
    expect(rows({ ...DEPLETING, runwayDays: 1, runwayMonths: '0.0' })[0]).toEqual(['남은 기간', '1일'])
    expect(rows({ ...DEPLETING, runwayDays: 31, runwayMonths: '1.0' })[0]).toEqual(['남은 기간', '1.0개월'])
  })
  it('일시 부족: 회복, 같은 날 회복, 회복하지 못함을 구분한다', () => {
    const r: RunwayResult = { ...BASE, status: 'CASH_SHORTAGE', shortageDate: '2026-12-24' }
    expect(rows({ ...r, recoveryDate: '2026-12-25' })[1]).toEqual(['회복일', '2026.12.25'])
    expect(rows({ ...r, recoveryDate: '2026-12-24' })[1]).toEqual(['회복일', '2026.12.24 (같은 날 회복)'])
    expect(rows(r)[1]).toEqual(['회복일', '계산 기간 안에 회복하지 않습니다.'])
  })
  it('5년 안에 소진되지 않으면 소진 관련 값을 만들지 않는다', () => {
    expect(rows({ ...BASE, status: 'DEPLETING', depletesBeyondHorizon: true })).toEqual([['최저 예상 잔액', '0원']])
  })
})

it('일평균은 반올림하지 않고 쉼표만 넣는다', () => {
  expect(['25085.71', '0.00', '999', '1234567.10'].map(formatDecimalWon)).toEqual(['25,085.71원', '0.00원', '999원', '1,234,567.10원'])
})
