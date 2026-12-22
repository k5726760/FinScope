import { mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { useSceneRotation, type SceneRotation } from '../useSceneRotation'

let reduced = false
let motionListeners: ((e: MediaQueryListEvent) => void)[] = []
let hidden = false

function setHidden(v: boolean): void {
  hidden = v
  document.dispatchEvent(new Event('visibilitychange'))
}

function setup(isReady: (i: number) => boolean = () => true) {
  let api!: SceneRotation
  const Comp = defineComponent({
    setup() {
      api = useSceneRotation({ count: 5, intervalMs: 6000, isReady })
      return () => h('div')
    },
  })
  const wrapper = mount(Comp)
  return { api, wrapper }
}

beforeEach(() => {
  vi.useFakeTimers()
  reduced = false
  motionListeners = []
  hidden = false
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden })
  window.matchMedia = vi.fn<(q: string) => MediaQueryList>().mockImplementation(
    (q: string) =>
      ({
        matches: reduced,
        media: q,
        addEventListener: (_: string, cb: (e: MediaQueryListEvent) => void) => motionListeners.push(cb),
        removeEventListener: (_: string, cb: (e: MediaQueryListEvent) => void) => {
          motionListeners = motionListeners.filter((l) => l !== cb)
        },
      }) as unknown as MediaQueryList,
  )
})

afterEach(() => {
  vi.useRealTimers()
})

describe('장면 자동 전환', () => {
  it('첫 장면으로 시작해 6초마다 다음 장면, 마지막 다음은 처음', () => {
    const { api } = setup()
    expect(api.current.value).toBe(0)
    vi.advanceTimersByTime(5999)
    expect(api.current.value).toBe(0)
    vi.advanceTimersByTime(1)
    expect(api.current.value).toBe(1)
    vi.advanceTimersByTime(6000 * 4)
    expect(api.current.value).toBe(0)
  })

  it('일시정지하면 넘어가지 않고, 재생하면 6초 뒤부터 다시 넘어간다', () => {
    const { api } = setup()
    vi.advanceTimersByTime(3000)
    api.togglePaused()
    expect(api.paused.value).toBe(true)
    vi.advanceTimersByTime(60000)
    expect(api.current.value).toBe(0)
    api.togglePaused()
    vi.advanceTimersByTime(5999)
    expect(api.current.value).toBe(0)
    vi.advanceTimersByTime(1)
    expect(api.current.value).toBe(1)
  })

  it('장면 선택: 재생 중이면 그 장면에서 6초를 처음부터 센다', () => {
    const { api } = setup()
    vi.advanceTimersByTime(5000)
    api.select(3)
    expect(api.current.value).toBe(3)
    vi.advanceTimersByTime(5999)
    expect(api.current.value).toBe(3)
    vi.advanceTimersByTime(1)
    expect(api.current.value).toBe(4)
  })

  it('장면 선택: 정지 중이면 정지 상태를 유지한다', () => {
    const { api } = setup()
    api.togglePaused()
    api.select(2)
    expect(api.current.value).toBe(2)
    expect(api.paused.value).toBe(true)
    vi.advanceTimersByTime(30000)
    expect(api.current.value).toBe(2)
  })

  it('숨김 탭에서는 멈추고, 돌아오면 남은 시간부터 이어 간다', () => {
    const { api } = setup()
    vi.advanceTimersByTime(4000)
    setHidden(true)
    vi.advanceTimersByTime(60000)
    expect(api.current.value).toBe(0)
    setHidden(false)
    vi.advanceTimersByTime(1999)
    expect(api.current.value).toBe(0)
    vi.advanceTimersByTime(1)
    expect(api.current.value).toBe(1)
  })

  it('사용자가 정지한 상태는 탭 복귀 뒤에도 정지', () => {
    const { api } = setup()
    api.togglePaused()
    setHidden(true)
    setHidden(false)
    vi.advanceTimersByTime(30000)
    expect(api.current.value).toBe(0)
    expect(api.paused.value).toBe(true)
  })

  it('모션 감소 환경이면 정지 상태로 시작한다', () => {
    reduced = true
    const { api } = setup()
    expect(api.reducedMotion.value).toBe(true)
    expect(api.paused.value).toBe(true)
    vi.advanceTimersByTime(30000)
    expect(api.current.value).toBe(0)
  })

  it('재생 중 모션 감소가 켜지면 정지한다', () => {
    const { api } = setup()
    for (const l of motionListeners) l({ matches: true } as MediaQueryListEvent)
    expect(api.paused.value).toBe(true)
    vi.advanceTimersByTime(30000)
    expect(api.current.value).toBe(0)
  })

  it('다음 장면이 준비되지 않았으면 전환을 미루고, 준비되는 즉시 넘긴다', () => {
    const ready = [true, false, true, true, true]
    const { api } = setup((i) => ready[i] === true)
    vi.advanceTimersByTime(6000)
    expect(api.current.value).toBe(0)
    vi.advanceTimersByTime(10000)
    expect(api.current.value).toBe(0)
    ready[1] = true
    api.notifyReady(1)
    expect(api.current.value).toBe(1)
    vi.advanceTimersByTime(6000)
    expect(api.current.value).toBe(2)
  })

  it('준비되지 않은 장면을 고르면 준비된 뒤 그 장면을 보여 준다', () => {
    const ready = [true, true, true, false, true]
    const { api } = setup((i) => ready[i] === true)
    api.select(3)
    expect(api.current.value).toBe(0)
    ready[3] = true
    api.notifyReady(3)
    expect(api.current.value).toBe(3)
  })

  it('컴포넌트 해제 시 타이머와 이벤트를 정리한다', () => {
    const removeSpy = vi.spyOn(document, 'removeEventListener')
    const { api, wrapper } = setup()
    wrapper.unmount()
    expect(vi.getTimerCount()).toBe(0)
    expect(removeSpy).toHaveBeenCalledWith('visibilitychange', expect.any(Function))
    expect(motionListeners).toHaveLength(0)
    vi.advanceTimersByTime(60000)
    expect(api.current.value).toBe(0)
    removeSpy.mockRestore()
  })
})
