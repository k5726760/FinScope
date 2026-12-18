import { describe, expect, it } from 'vitest'
import { formatKstDate, formatLocalDate, formatWon } from '../format'

describe('formatWon', () => {
  it('천 단위 쉼표와 원, 음수는 유니코드 마이너스', () => {
    expect(formatWon(0)).toBe('0원')
    expect(formatWon(1234567)).toBe('1,234,567원')
    expect(formatWon(-12000)).toBe('−12,000원')
    expect(formatWon(14500, true)).toBe('+14,500원')
    expect(formatWon(Number.MAX_SAFE_INTEGER)).toBe('9,007,199,254,740,991원')
  })
  it('정수가 아니면 숨기지 않고 오류', () => {
    expect(() => formatWon(1.5)).toThrow(RangeError)
    expect(() => formatWon(Number.MAX_SAFE_INTEGER + 1)).toThrow(RangeError)
  })
})

describe('날짜 표시', () => {
  it('서버 시각은 KST 날짜로', () => {
    expect(formatKstDate('2026-11-20T23:30:00+00:00')).toBe('2026.11.21')
    expect(formatKstDate('2026-11-20T04:00:12+09:00')).toBe('2026.11.20')
    expect(formatKstDate('not-a-date')).toBeNull()
    expect(formatKstDate(null)).toBeNull()
  })
  it('날짜 문자열은 시간대 변환 없이', () => {
    expect(formatLocalDate('2026-12-18')).toBe('2026.12.18')
    expect(formatLocalDate('2026-12')).toBeNull()
  })
})
