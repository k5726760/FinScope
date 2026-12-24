import { describe, expect, it } from 'vitest'
import type { SpendingCategory } from '@/api/types'
import { barWidth, donutColor, donutLegend, trendRange, trendSummary } from '../display'

const cats = (n: number): SpendingCategory[] => Array.from({ length: n }, (_, i) => ({ category: `C${i}`, displayName: i === 1 ? null : `이름${i}`, amount: 100 - i, share: `${10 - i}.00`, count: 1 }))

describe('도넛 범례', () => {
  it.each([[1, 1], [3, 3], [4, 4], [5, 4], [20, 4]])('카테고리 %i개면 %i줄', (n, lines) => {
    expect(donutLegend(cats(n))).toHaveLength(lines)
  })

  it('5개부터 앞 3개만 이름을 적고 나머지는 개수만 적는다(비율을 합치지 않는다)', () => {
    expect(donutLegend(cats(5)).map((l) => [l.name, l.share])).toEqual([['이름0', '10.00'], ['C1', '9.00'], ['이름2', '8.00'], ['그 밖의 2개 카테고리', null]])
    expect(donutColor(3)).toBe(donutColor(19))
  })
})

describe('표시 형식', () => {
  it('막대 폭은 0~100%로 막는다', () => {
    expect(['49.75', '0.00', '120.00', 'x'].map(barWidth)).toEqual(['49.75%', '0%', '100%', '0%'])
  })

  it('월별 요약은 첫 달과 마지막 달의 서버 값만 말한다', () => {
    const trend = [{ month: '2026-07', totalSpent: 0, partial: false }, { month: '2026-12', totalSpent: 1_406_900, partial: true }]
    expect(trendRange(trend)).toBe('2026.07 ~ 2026.12')
    expect(trendSummary(trend)).toBe('월별 소비 차트. 2026년 7월 0원, 2026년 12월(집계 중) 1,406,900원.')
  })
})
