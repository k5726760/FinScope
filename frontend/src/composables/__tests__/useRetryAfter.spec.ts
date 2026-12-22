import { effectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatRetryAfter, useRetryAfter } from '../useRetryAfter'

beforeEach(() => vi.useFakeTimers())
afterEach(() => vi.useRealTimers())

describe('useRetryAfter', () => {
  it('서버 Retry-After 초만큼 활성 상태이고 끝나면 풀린다', () => {
    const scope = effectScope()
    const r = scope.run(() => useRetryAfter())!
    r.start(3)
    expect(r.active.value).toBe(true)
    expect(r.remaining.value).toBe(3)
    vi.advanceTimersByTime(1000)
    expect(r.remaining.value).toBe(2)
    vi.advanceTimersByTime(2000)
    expect(r.active.value).toBe(false)
    scope.stop()
  })

  it('Retry-After가 없거나 0 이하이면 임의의 제한 시간을 만들지 않는다', () => {
    const scope = effectScope()
    const r = scope.run(() => useRetryAfter())!
    r.start(null)
    expect(r.active.value).toBe(false)
    r.start(0)
    expect(r.active.value).toBe(false)
    r.start(Number.NaN)
    expect(r.active.value).toBe(false)
    scope.stop()
  })

  it('타이머가 늦어도 시작 시각 기준으로 남은 시간을 다시 계산한다', () => {
    let now = 0
    const scope = effectScope()
    const r = scope.run(() => useRetryAfter(() => now))!
    r.start(120)
    now = 90_000
    vi.advanceTimersByTime(1000)
    expect(r.remaining.value).toBe(30)
    scope.stop()
  })

  it('표시: 1분 이상은 분 올림("약 N분 후"), 1분 미만은 초', () => {
    expect(formatRetryAfter(185)).toBe('약 4분 후')
    expect(formatRetryAfter(60)).toBe('약 1분 후')
    expect(formatRetryAfter(3600)).toBe('약 60분 후')
    expect(formatRetryAfter(59)).toBe('59초 후')
    expect(formatRetryAfter(0.2)).toBe('1초 후')
  })
})
