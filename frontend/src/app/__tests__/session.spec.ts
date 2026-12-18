import { describe, expect, it, vi } from 'vitest'
import { advanceEpoch, currentEpoch, epochSignal, onSessionEnd } from '../session'

describe('세션 세대', () => {
  it('세대를 올리면 이전 신호가 abort되고 정리 함수가 실행된다', () => {
    const before = currentEpoch()
    const signal = epochSignal()
    const cleanup = vi.fn<() => void>()
    const off = onSessionEnd(cleanup)
    advanceEpoch()
    expect(currentEpoch()).toBe(before + 1)
    expect(signal.aborted).toBe(true)
    expect(epochSignal().aborted).toBe(false)
    expect(cleanup).toHaveBeenCalledTimes(1)
    off()
    advanceEpoch()
    expect(cleanup).toHaveBeenCalledTimes(1)
  })

  it('정리 함수 하나가 실패해도 나머지는 실행하고 사용자 데이터는 로그에 남기지 않는다', () => {
    const err = vi.spyOn(console, 'error').mockImplementation(() => {})
    const ok = vi.fn<() => void>()
    const off1 = onSessionEnd(() => {
      throw new Error('user-a@example.test 비공개')
    })
    const off2 = onSessionEnd(ok)
    advanceEpoch()
    expect(ok).toHaveBeenCalled()
    expect(err).toHaveBeenCalledTimes(1)
    expect(String(err.mock.calls[0]?.[0])).not.toContain('example.test')
    off1()
    off2()
    err.mockRestore()
  })
})
