// 업로드 처리 상태 확인(API §4.2: 2초 간격, 최대 5분). 화면마다 하나만 쓰고 한 번에 요청 하나만 보낸다.
// - 5분은 자동 확인의 상한이다. 지나면 확인만 멈춘다(expired). 실패는 서버 status = FAILED로만 판단한다.
// - 숨김 탭에서는 요청하지 않고, 다시 보이면 바로 한 번 확인한 뒤 이어 간다. 5분은 시작 시각부터 실제 시간으로 잰다.
//   숨어 있는 동안 5분이 지났으면 돌아왔을 때 한 번만 확인하고, 아직 처리 중이면 자동 확인을 다시 시작하지 않는다.
// - 수동 확인은 요청 한 번. 아직 처리 중이면 새 5분 자동 확인을 한 번 시작한다.
// - 429·503은 서버 Retry-After까지 보류한다. 5분 상한과는 별개라 상한이 지나도 남은 대기 시간은 지우지 않고, 그동안은 수동·복귀 확인도 보내지 않는다. 연결 실패·5xx는 연속 3번이면 멈춘다. 404·점검·계약 위반은 바로 멈춘다.
//   이력에서 다른 업로드를 열거나 업로드 화면으로 돌아가도 남은 대기 시간은 유지한다(세션이 바뀔 때만 지운다).
// - 화면 이탈(scope 해제)·세션 전환 때 타이머와 진행 중 요청을 모두 정리하고, 늦은 응답은 세대로 버린다.
import { onScopeDispose, ref, shallowRef } from 'vue'
import { fetchImport } from '@/api/endpoints/imports'
import type { ImportDetail } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { useRetryAfter } from '@/composables/useRetryAfter'
import { toPollFailure } from './feedback'

export const POLL_INTERVAL_MS = 2_000
export const POLL_LIMIT_MS = 5 * 60_000
export const MAX_TRANSIENT_FAILURES = 3

/** idle: 확인할 업로드 없음 / auto: 자동 확인 중 / expired: 5분 경과 / stopped: 확인 실패로 멈춤 / done: 처리 끝 */
export type PollMode = 'idle' | 'auto' | 'expired' | 'stopped' | 'done'

export interface PollProblem {
  kind: 'message' | 'notFound' | 'maintenance'
  message: string | null
  traceId: string | null
}

export function isFinished(d: Pick<ImportDetail, 'status'>): boolean {
  return d.status === 'COMPLETED' || d.status === 'FAILED'
}

export function useImportPolling() {
  const mode = ref<PollMode>('idle')
  const detail = shallowRef<ImportDetail | null>(null)
  const problem = ref<PollProblem | null>(null)
  const wait = ref<{ title: string; initialSeconds: number | null } | null>(null)
  /** 사용자가 누른 확인이 진행 중 */
  const checking = ref(false)
  const limit = useRetryAfter()

  let generation = 0
  let importId: number | null = null
  let timer: ReturnType<typeof setTimeout> | undefined
  let limitTimer: ReturnType<typeof setTimeout> | undefined
  let controller: AbortController | null = null
  let failures = 0
  let holdUntil = 0
  let expiredHidden = false

  /** 타이머·요청을 모두 멈추고 이전 세대의 늦은 응답을 무효로 만든다. */
  function halt(): void {
    generation += 1
    clearTimeout(timer)
    clearTimeout(limitTimer)
    timer = undefined
    limitTimer = undefined
    controller?.abort()
    controller = null
    checking.value = false
    expiredHidden = false
  }

  function clearFeedback(): void {
    problem.value = null
    wait.value = null
    limit.clear()
    holdUntil = 0
  }

  /** 서버가 준 대기 시간을 건다(값이 없으면 안내만). */
  function hold(message: string, seconds: number | null): void {
    holdUntil = seconds !== null && seconds > 0 ? Date.now() + seconds * 1000 : 0
    limit.start(seconds)
    wait.value = { title: message, initialSeconds: seconds }
  }

  const held = (): boolean => Date.now() < holdUntil

  /** 안내를 비우되, 서버 대기 시간이 남아 있으면 그 안내와 시간은 남긴다. */
  function release(): void {
    if (held()) problem.value = null
    else clearFeedback()
  }

  function reset(): void {
    halt()
    release()
    importId = null
    detail.value = null
    mode.value = 'idle'
  }

  function schedule(delay: number): void {
    clearTimeout(timer)
    timer = undefined
    if (mode.value !== 'auto' || document.hidden) return
    timer = setTimeout(() => void autoCheck(), delay)
  }

  function beginAuto(): void {
    halt()
    release()
    failures = 0
    mode.value = 'auto'
    limitTimer = setTimeout(() => {
      halt()
      if (!held()) clearFeedback()
      mode.value = 'expired'
      expiredHidden = document.hidden
    }, POLL_LIMIT_MS)
    schedule(Math.max(POLL_INTERVAL_MS, holdUntil - Date.now()))
  }

  function finish(d: ImportDetail): void {
    halt()
    clearFeedback()
    detail.value = d
    mode.value = 'done'
  }

  function stop(p: PollProblem | null): void {
    halt()
    clearFeedback()
    problem.value = p
    mode.value = 'stopped'
  }

  /** 접수된 업로드의 자동 확인을 시작한다. 이미 돌던 확인은 정리한다(동시에 하나만). */
  function start(id: number): void {
    reset()
    importId = id
    beginAuto()
  }

  async function fetchOnce(): Promise<{ ok: true; detail: ImportDetail } | { ok: false; error: unknown } | null> {
    if (importId === null) return null
    const my = generation
    const ctl = new AbortController()
    controller = ctl
    try {
      const d = await fetchImport(importId, ctl.signal)
      return my === generation ? { ok: true, detail: d } : null
    } catch (error) {
      return my === generation ? { ok: false, error } : null
    } finally {
      if (controller === ctl) controller = null
    }
  }

  async function autoCheck(): Promise<void> {
    if (mode.value !== 'auto' || controller !== null) return
    const r = await fetchOnce()
    if (r === null) return
    if (r.ok) {
      if (isFinished(r.detail)) return finish(r.detail)
      failures = 0
      clearFeedback()
      detail.value = r.detail
      return schedule(POLL_INTERVAL_MS)
    }
    const f = toPollFailure(r.error)
    if (f.kind === 'ignore') return halt()
    if (f.kind === 'wait' && f.seconds !== null && f.seconds > 0) {
      failures = 0
      hold(f.message, f.seconds)
      return schedule(f.seconds * 1000)
    }
    if (f.kind === 'wait' || f.kind === 'transient') {
      failures += 1
      if (failures < MAX_TRANSIENT_FAILURES) return schedule(POLL_INTERVAL_MS)
    }
    stopWith(f)
  }

  function stopWith(f: Exclude<ReturnType<typeof toPollFailure>, { kind: 'ignore' }>): void {
    if (f.kind === 'wait') {
      stop(null)
      hold(f.message, f.seconds)
    } else if (f.kind === 'notFound') stop({ kind: 'notFound', message: null, traceId: null })
    else if (f.kind === 'maintenance') stop({ kind: 'maintenance', message: f.message, traceId: null })
    else stop({ kind: 'message', message: f.message, traceId: f.traceId })
  }

  /**
   * 요청 한 번. 서버 대기 시간이 남아 있으면 보내지 않는다.
   * resume이면(사용자가 누름) 아직 처리 중일 때 새 자동 확인을 시작하고, 실패하면 이유를 보여 준다. 아니면(복귀 확인) 대기 시간만 지킨다.
   */
  async function checkOnce(resume: boolean): Promise<void> {
    if (importId === null || checking.value || held()) return
    halt()
    checking.value = true
    const r = await fetchOnce()
    if (r === null) return
    checking.value = false
    if (r.ok) {
      if (isFinished(r.detail)) return finish(r.detail)
      detail.value = r.detail
      if (resume) beginAuto()
      else clearFeedback()
      return
    }
    const f = toPollFailure(r.error)
    if (resume) {
      if (f.kind !== 'ignore') stopWith(f)
    } else if (f.kind === 'wait') hold(f.message, f.seconds)
  }

  /** [다시 확인]. 요청 한 번이며, 아직 처리 중일 때만 새 자동 확인을 시작한다. */
  function check(): void {
    if (mode.value === 'expired' || mode.value === 'stopped') void checkOnce(true)
  }

  /** 이미 접수된 업로드(같은 파일·이력)를 바로 한 번 확인한다. 아직 처리 중이면 자동 확인을 시작한다. 대기 시간이 남아 있으면 요청하지 않는다. */
  function load(id: number): Promise<void> {
    reset()
    importId = id
    mode.value = 'stopped'
    return checkOnce(true)
  }

  function onVisibility(): void {
    if (mode.value === 'expired' && expiredHidden && !document.hidden) return void checkOnce(false)
    if (mode.value !== 'auto') return
    if (document.hidden) {
      clearTimeout(timer)
      timer = undefined
      return
    }
    if (controller === null) schedule(Math.max(0, holdUntil - Date.now()))
  }

  document.addEventListener('visibilitychange', onVisibility)
  const offSession = onSessionEnd(() => {
    reset()
    clearFeedback()
  })
  onScopeDispose(() => {
    document.removeEventListener('visibilitychange', onVisibility)
    offSession()
    halt()
  })

  return { mode, detail, problem, wait, checking, remaining: limit.remaining, limited: limit.active, start, load, check, reset }
}
