import { describe, expect, it } from 'vitest'
import { moneyAxis } from '../moneyTicks'

const labels = (values: number[]) => {
  const a = moneyAxis(values)
  return a.ticks.map(a.label)
}

describe('금액 축 눈금', () => {
  it('확정 시안 값이면 만원 단위로 나누어떨어지는 눈금만 쓴다', () => {
    expect(labels([5_000_000, 5_920_000, 10_520_000])).toEqual(['400만원', '600만원', '800만원', '1,000만원', '1,200만원'])
  })

  it('작은 금액은 원, 큰 금액은 억원으로 쓰고 한 축에서 단위를 섞지 않는다', () => {
    expect(labels([1_200, 5_000])).toEqual(['1,000원', '2,000원', '3,000원', '4,000원', '5,000원'])
    expect(labels([300_000_000, 1_100_000_000])).toEqual(['2억원', '4억원', '6억원', '8억원', '10억원', '12억원'])
    expect(labels([120_000_000, 260_000_000])).toEqual(['10,000만원', '15,000만원', '20,000만원', '25,000만원', '30,000만원'])
  })

  it('음수가 있으면 0원을 반드시 포함하고 모두 음수여도 0원까지 보여 준다', () => {
    expect(labels([1_500_000, -2_400_000])).toEqual(['−300만원', '−200만원', '−100만원', '0원', '100만원', '200만원'])
    expect(moneyAxis([-500_000, -900_000]).max).toBe(0)
  })

  it('값이 모두 같거나 0원이어도 위아래가 있는 범위를 만들고 0원 아래로 내려가지 않는다', () => {
    const same = moneyAxis([1_200_000, 1_200_000])
    expect(same.min).toBeLessThan(1_200_000)
    expect(same.max).toBeGreaterThan(1_200_000)
    const zero = moneyAxis([0, 0, 0])
    expect(zero.min).toBe(0)
    expect(zero.max).toBeGreaterThan(0)
    expect(zero.label(0)).toBe('0원')
  })

  it.each([
    [[9_007_199_254_740_991, 8_000_000_000_000_000]],
    [[-9_007_199_254_740_991, 9_007_199_254_740_991]],
    [[999_999_999_999, 999_999_000_000]],
    [[1, 2]],
    [[0, 7]],
    [[4_999_999, 5_000_001, 5_000_000]],
  ])('%j: 눈금은 2~6개이고 모든 값을 담으며 글자가 겹치지 않는다', (values) => {
    const a = moneyAxis(values)
    expect(a.ticks.length).toBeGreaterThanOrEqual(2)
    expect(a.ticks.length).toBeLessThanOrEqual(6)
    expect(a.min).toBeLessThanOrEqual(Math.min(...values))
    expect(a.max).toBeGreaterThanOrEqual(Math.max(...values))
    const text = a.ticks.map(a.label)
    expect(new Set(text).size).toBe(text.length)
    expect(text.join()).not.toMatch(/\.|NaN|∞/)
  })
})
