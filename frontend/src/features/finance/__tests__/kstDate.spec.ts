import { describe, expect, it } from 'vitest'
import { isRealDate, kstToday } from '../kstDate'

describe('한국 시간 오늘', () => {
  it('UTC 15:00 이후는 한국 날짜로 다음 날', () => {
    expect(kstToday(new Date('2026-12-21T14:59:59Z'))).toBe('2026-12-21')
    expect(kstToday(new Date('2026-12-21T15:00:00Z'))).toBe('2026-12-22')
    expect(kstToday(new Date('2026-12-31T15:00:00Z'))).toBe('2027-01-01')
  })

  it('실제 날짜만(윤년 포함)', () => {
    expect(isRealDate('2028-02-29')).toBe(true)
    expect(isRealDate('2026-02-29')).toBe(false)
    expect(isRealDate('2026-13-01')).toBe(false)
    expect(isRealDate('2026-1-01')).toBe(false)
  })
})
