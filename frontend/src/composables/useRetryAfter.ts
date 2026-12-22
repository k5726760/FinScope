// Retry-After(초) 카운트다운. 서버가 준 값만 쓰고, 값이 없으면 제한 시간을 만들지 않는다(start(null)은 아무것도 하지 않음).
// 남은 시간은 시작 시각 기준으로 다시 계산하므로 탭이 숨겨져 타이머가 늦어도 실제 시간과 맞는다.
import { computed, onScopeDispose, ref } from 'vue'

export function useRetryAfter(now: () => number = () => Date.now()) {
  const until = ref<number | null>(null)
  const remaining = ref(0)
  let timer: ReturnType<typeof setInterval> | undefined

  function clear(): void {
    if (timer !== undefined) clearInterval(timer)
    timer = undefined
    until.value = null
    remaining.value = 0
  }

  function tick(): void {
    if (until.value === null) return
    const left = Math.max(0, Math.ceil((until.value - now()) / 1000))
    remaining.value = left
    if (left === 0) clear()
  }

  /** 서버의 Retry-After 초로 시작한다. null·0 이하이면 제한을 걸지 않는다. */
  function start(seconds: number | null): void {
    clear()
    if (seconds === null || !Number.isFinite(seconds) || seconds <= 0) return
    until.value = now() + seconds * 1000
    remaining.value = Math.ceil(seconds)
    timer = setInterval(tick, 1000)
  }

  const active = computed(() => until.value !== null && remaining.value > 0)
  onScopeDispose(clear)
  return { remaining, active, start, clear }
}

/** 남은 시간 표시(디자인 확정 예: "약 3분 후"). 1분 이상은 분 단위 올림, 1분 미만은 초. */
export function formatRetryAfter(seconds: number): string {
  if (seconds >= 60) return `약 ${Math.ceil(seconds / 60)}분 후`
  return `${Math.max(1, Math.ceil(seconds))}초 후`
}
