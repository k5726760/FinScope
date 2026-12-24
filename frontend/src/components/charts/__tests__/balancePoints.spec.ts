import { describe, expect, it } from 'vitest'
import { balanceSummary, monthAxisLabels, monthEndText } from '../balancePoints'

const points = (...months: string[]) => months.map((month, i) => ({ month, endBalance: 1_000_000 - i * 700_001 }))

describe('월말 잔액 표시 값', () => {
  it('첫 달과 1월에 연도를 붙이고, 첫 달 바로 다음이 1월이면 1월에만 붙인다', () => {
    expect(monthAxisLabels(points('2026-10', '2026-11', '2026-12', '2027-01'))).toEqual([['10월', '2026년'], '11월', '12월', ['1월', '2027년']])
    expect(monthAxisLabels(points('2026-12', '2027-01', '2027-02'))).toEqual(['12월', ['1월', '2027년'], '2월'])
    expect(monthAxisLabels(points('2027-01', '2027-02'))).toEqual([['1월', '2027년'], '2월'])
  })

  it('요약은 첫 달과 마지막 달의 금액을 줄이지 않고 말한다', () => {
    expect(monthEndText('2027-06')).toBe('2027년 6월 말')
    expect(balanceSummary(points('2026-12', '2027-01', '2027-02'))).toBe('월말 예상 잔액 차트. 2026년 12월 말 1,000,000원, 2027년 2월 말 −400,002원.')
  })
})
