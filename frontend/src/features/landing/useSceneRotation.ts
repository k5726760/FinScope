// 메인 홈페이지 장면 자동 전환 상태(P7_FINAL_UI_SPEC §4.1, 확정 HTML 시연의 동작).
// - 6초마다 다음 장면. 사용자가 일시정지하면 그 상태를 유지한다(포커스·hover로 멈추지 않음).
// - 숨김 탭에서는 멈추고, 돌아오면 남은 시간부터 이어 간다(사용자가 정지한 상태면 계속 정지).
// - 장면 선택: 재생 중이면 6초를 처음부터, 정지 중이면 정지 유지.
// - 모션 감소 환경이면 정지 상태로 시작하고, 도중에 켜지면 정지한다.
// - 다음 장면 이미지가 아직 준비되지 않았으면 전환을 미루고, 준비되는 즉시 넘긴다(빈 화면 방지).
import { onBeforeUnmount, onMounted, ref, type Ref } from 'vue'

export const SCENE_INTERVAL_MS = 6000

export interface SceneRotationOptions {
  count: number
  intervalMs?: number
  /** 그 장면 이미지를 바로 보여 줄 수 있는지(디코드 완료). */
  isReady: (index: number) => boolean
}

export interface SceneRotation {
  current: Ref<number>
  paused: Ref<boolean>
  reducedMotion: Ref<boolean>
  /** 장면 선택(점 버튼). 준비되지 않은 장면이면 준비되는 즉시 보여 준다. */
  select: (index: number) => void
  togglePaused: () => void
  /** 이미지 하나가 준비되었다고 알린다(미뤄 둔 전환·선택을 처리). */
  notifyReady: (index: number) => void
}

export function useSceneRotation(options: SceneRotationOptions): SceneRotation {
  const interval = options.intervalMs ?? SCENE_INTERVAL_MS
  const current = ref(0)
  const paused = ref(false)
  const reducedMotion = ref(false)

  let timer: ReturnType<typeof setTimeout> | null = null
  let startedAt = 0
  let remaining = interval
  let waitingAdvance = false
  let pendingSelect: number | null = null
  let motionQuery: MediaQueryList | null = null

  const normalize = (i: number) => ((i % options.count) + options.count) % options.count

  function clearTimer(): void {
    if (timer !== null) clearTimeout(timer)
    timer = null
  }

  function canRun(): boolean {
    return !paused.value && !document.hidden
  }

  function startTimer(ms: number): void {
    clearTimer()
    waitingAdvance = false
    if (!canRun()) {
      remaining = ms
      return
    }
    remaining = ms
    startedAt = Date.now()
    timer = setTimeout(onTick, ms)
  }

  function onTick(): void {
    timer = null
    if (!canRun()) return
    const next = normalize(current.value + 1)
    if (!options.isReady(next)) {
      waitingAdvance = true
      return
    }
    current.value = next
    startTimer(interval)
  }

  function select(index: number): void {
    const target = normalize(index)
    if (!options.isReady(target)) {
      pendingSelect = target
      return
    }
    pendingSelect = null
    current.value = target
    startTimer(interval)
  }

  function togglePaused(): void {
    paused.value = !paused.value
    if (paused.value) {
      clearTimer()
      remaining = interval
      waitingAdvance = false
    } else {
      startTimer(interval)
    }
  }

  function notifyReady(index: number): void {
    if (pendingSelect === index) {
      select(index)
      return
    }
    if (waitingAdvance && canRun() && index === normalize(current.value + 1)) {
      current.value = index
      startTimer(interval)
    }
  }

  function onVisibility(): void {
    if (document.hidden) {
      if (timer !== null) remaining = Math.max(0, remaining - (Date.now() - startedAt))
      clearTimer()
    } else if (canRun() && timer === null) {
      if (waitingAdvance) onTick()
      else startTimer(remaining)
    }
  }

  function onMotionChange(e: MediaQueryListEvent): void {
    reducedMotion.value = e.matches
    if (e.matches && !paused.value) togglePaused()
  }

  onMounted(() => {
    motionQuery = typeof window.matchMedia === 'function' ? window.matchMedia('(prefers-reduced-motion: reduce)') : null
    reducedMotion.value = motionQuery?.matches ?? false
    paused.value = reducedMotion.value
    motionQuery?.addEventListener('change', onMotionChange)
    document.addEventListener('visibilitychange', onVisibility)
    startTimer(interval)
  })

  onBeforeUnmount(() => {
    clearTimer()
    motionQuery?.removeEventListener('change', onMotionChange)
    document.removeEventListener('visibilitychange', onVisibility)
  })

  return { current, paused, reducedMotion, select, togglePaused, notifyReady }
}
