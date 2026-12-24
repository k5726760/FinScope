// 분석 대기 관리자(P7_FINAL_UI_SPEC §7). 화면마다 하나만 만들고, 화면의 조회를 add()로 등록한다. 화면 표시는 하지 않는다.
//
// - 대기 = 503 ANALYSIS_IN_PROGRESS. 3초마다 대기 중인 조회 하나만 순서대로 다시 요청하고, 보이는 시간 60초에 자동 확인을 끝낸다.
// - 하나가 대기에서 풀리면(200·422·409) 남은 대기 조회를 한 번씩 이어서 확인한다. 확인 요청은 동시에 최대 2건이다.
//   연결 실패·5xx·429는 분석이 끝났다는 근거가 아니므로 이어서 확인하지 않고 그 조회만 오류로 둔다.
// - 200 + 분석 진행 중(isPending)은 결과를 보여 주는 상태다. 503 대기가 풀리면 한 번 다시 조회하고,
//   503 대기가 한 번도 없던 화면에서만 3초 규칙에 넣는다.
// - Retry-After가 온 조회는 그 시간 안에 다시 요청하지 않고 자동 차례도 보류한다. 끝나도 그 조회를 자동으로 요청하지 않는다.
// - 60초·경과 시간은 수동 확인으로 초기화하지 않는다. 숨긴 탭에서는 시간과 요청을 멈춘다.
// - 기간처럼 조건이 바뀌면 replace()로 같은 자리의 조회를 바꾼다. 이전 요청은 취소하고, 60초·경과 시간과 서버의 재요청 제한은 이어받는다.
// - 화면을 떠나거나 세션이 바뀌면 타이머·요청·데이터를 모두 정리하고 늦은 응답은 버린다. 내용을 로그에 남기지 않는다.
import { computed, onScopeDispose, readonly, ref, shallowReactive } from 'vue'
import { currentEpoch, onSessionEnd } from '@/app/session'
import { isApiError } from '@/api/errors'

export const TURN_INTERVAL_MS = 3_000
export const LONG_WAIT_MS = 10_000
export const MAX_WAIT_MS = 60_000
export const MAX_CONCURRENT_CHECKS = 2

export type ResourceStatus = 'idle' | 'loading' | 'success' | 'waiting' | 'error'
/** idle = 대기 없음, initial = 10초 전, long = 10~60초, stopped = 자동 확인 종료 */
export type WaitPhase = 'idle' | 'initial' | 'long' | 'stopped'

export interface ResourceSpec<T> {
  /** 경로와 쿼리. 같은 키는 조회 하나를 함께 쓴다 */
  key: string
  load: (signal: AbortSignal) => Promise<T>
  /** 200이지만 분석이 끝나지 않은 응답인지(소비 요약의 analysisPending) */
  isPending?: (data: T) => boolean
}

export interface AnalysisResource<T> {
  readonly status: ResourceStatus
  readonly data: T | null
  /** 마지막 요청의 오류. 결과를 보여 주는 중에 다시 확인하다 실패하면 status는 success 그대로다 */
  readonly error: unknown
  /** 요청이 진행 중이거나 차례를 기다리는 중(버튼 비활성) */
  readonly requesting: boolean
  /** 결과는 있지만 분석이 끝나면 바뀔 수 있음 */
  readonly provisional: boolean
  /** 처음 조회와 [다시 시도]. 이전 결과를 지우고 다시 받는다. 보낼 수 없으면 false */
  load: () => Promise<boolean>
  /** [다시 확인하기]. 대기 중인 이 조회만 한 번 확인한다. 보낼 수 없으면 false */
  check: () => boolean
  /** 이미 받은 결과를 둔 채 한 번 다시 받는다. 실패해도 결과는 남고 error로만 알린다. 보낼 수 없으면 false */
  refresh: () => boolean
  /** 서버가 정한 재요청 제한이 끝날 때까지 남은 초. 없으면 0 */
  blockedSeconds: () => number
}

interface State {
  status: ResourceStatus
  data: unknown
  error: unknown
  requesting: boolean
  provisional: boolean
}

interface Entry {
  spec: ResourceSpec<unknown>
  state: State
  /** 요청 순번. 바뀌면 이전 요청의 응답을 버린다 */
  seq: number
  controller: AbortController | null
  /** 자동 확인으로 보낸 요청인지(60초에 취소 대상) */
  auto: boolean
  /** 요청을 보낼 때의 확인 회차(releaseRound) */
  round: number
  blockedUntil: number
  /** 503 대기가 풀린 뒤 한 번 다시 조회해야 함 */
  refreshDue: boolean
  /** refresh()로 보낸 요청인지(실패해도 결과를 남긴다) */
  keep: boolean
  resource: AnalysisResource<unknown>
}

const isWaitingError = (e: unknown) => isApiError(e) && e.status === 503 && e.code === 'ANALYSIS_IN_PROGRESS'
const isChanged = (e: unknown) => isApiError(e) && e.status === 409 && e.code === 'DATA_CHANGED'
/** 서버는 분석 대기를 이 오류들보다 먼저 판정하므로, 이 응답이 오면 대기가 끝난 것이다. */
const provesReleased = (e: unknown) => isApiError(e) && (e.status === 422 || isChanged(e))

export function useAnalysisWaitCoordinator(options: {
  /** 지금 금융 API를 요청해도 되는지(로그인·이메일 인증 확인). false면 아무 요청도 보내지 않는다 */
  canRequest: () => boolean
  now?: () => number
}) {
  const now = options.now ?? (() => performance.now())
  const epoch = currentEpoch()
  const entries: Entry[] = shallowReactive([])
  const queue: { entry: Entry; seq: number }[] = []
  let alive = true
  let activeChecks = 0
  let lastTurn = -1
  let holdUntil = 0
  /** 대기가 풀려 남은 조회를 한 번씩 확인한 횟수. 같은 회차 안의 응답은 이어서 확인하기를 다시 시작하지 않는다 */
  let releaseRound = 0

  const sawWait = ref(false)
  const phase = ref<Exclude<WaitPhase, 'idle'>>('initial')
  let elapsedBefore = 0
  let runningSince: number | null = null
  let turnTimer: ReturnType<typeof setTimeout> | undefined
  let phaseTimer: ReturnType<typeof setTimeout> | undefined

  const usable = () => alive && epoch === currentEpoch() && options.canRequest()
  const visible = () => document.visibilityState !== 'hidden'
  const waitingEntries = () => entries.filter((e) => e.state.status === 'waiting')

  /** 자동 확인 대상. 503 대기가 있으면 그것만, 한 번도 없었으면 분석 중인 결과를 넣는다. */
  function members(): Entry[] {
    const waiting = waitingEntries()
    if (waiting.length > 0 || sawWait.value) return waiting
    // 다시 확인하다 실패한 결과는 자동 확인에서 뺀다.
    return entries.filter((e) => e.state.provisional && e.state.error === null)
  }

  // ── 시간: 보이는 탭에서 대상이 있을 때만 흐른다 ──
  const elapsed = () => elapsedBefore + (runningSince === null ? 0 : now() - runningSince)

  function pauseClock(): void {
    elapsedBefore = elapsed()
    runningSince = null
    clearTimeout(turnTimer)
    clearTimeout(phaseTimer)
  }

  function syncClock(): void {
    const run = alive && phase.value !== 'stopped' && visible() && members().length > 0
    if (run && runningSince === null) {
      runningSince = now()
      turnTimer = setTimeout(turn, TURN_INTERVAL_MS)
      watchPhase()
    } else if (!run && runningSince !== null) pauseClock()
  }

  function watchPhase(): void {
    clearTimeout(phaseTimer)
    const at = elapsed()
    if (at >= MAX_WAIT_MS) return stopAuto()
    if (at >= LONG_WAIT_MS) phase.value = 'long'
    phaseTimer = setTimeout(watchPhase, (at >= LONG_WAIT_MS ? MAX_WAIT_MS : LONG_WAIT_MS) - at)
  }

  function stopAuto(): void {
    phase.value = 'stopped'
    pauseClock()
    for (const e of entries) if (e.state.requesting && e.auto) cancel(e)
  }

  /** 3초 차례: 다음 순서의 대상 하나만 확인한다. */
  function turn(): void {
    clearTimeout(turnTimer)
    if (runningSince === null) return
    if (elapsed() >= MAX_WAIT_MS) return stopAuto()
    turnTimer = setTimeout(turn, TURN_INTERVAL_MS)
    if (now() < holdUntil || activeChecks + queue.length >= MAX_CONCURRENT_CHECKS || !usable()) return
    const targets = members()
    for (let i = 1; i <= entries.length; i++) {
      const at = (lastTurn + i) % entries.length
      const e = entries[at]!
      if (!targets.includes(e) || !canSend(e)) continue
      lastTurn = at
      enqueue(e, true)
      return
    }
  }

  // ── 요청 ──
  const canSend = (e: Entry) => usable() && !e.state.requesting && now() >= e.blockedUntil

  function begin(e: Entry, auto: boolean): number {
    e.state.requesting = true
    e.auto = auto
    e.keep = false
    e.round = releaseRound
    return ++e.seq
  }

  /** 진행 중이거나 차례를 기다리는 요청을 버린다. 대기 상태와 이미 받은 결과는 그대로 둔다. */
  function cancel(e: Entry): void {
    e.seq += 1
    e.controller?.abort()
    e.controller = null
    e.state.requesting = false
  }

  function enqueue(e: Entry, auto: boolean): void {
    if (!canSend(e)) return
    queue.push({ entry: e, seq: begin(e, auto) })
    pump()
  }

  function pump(): void {
    while (activeChecks < MAX_CONCURRENT_CHECKS && queue.length > 0) {
      const { entry, seq } = queue.shift()!
      if (entry.seq !== seq || !alive) continue
      activeChecks += 1
      void send(entry, seq).finally(() => {
        activeChecks -= 1
        pump()
      })
    }
  }

  async function send(e: Entry, seq: number): Promise<void> {
    const controller = new AbortController()
    e.controller = controller
    const current = () => alive && e.seq === seq && epoch === currentEpoch()
    const wasWaiting = e.state.status === 'waiting'
    let data: unknown
    let error: unknown = null
    for (let retried = false; ; retried = true) {
      try {
        data = await e.spec.load(controller.signal)
        error = null
      } catch (err) {
        error = err
      }
      if (!current()) return
      // 조회하는 동안 데이터가 바뀐 경우만 이 조회를 한 번 더 받는다.
      if (!retried && isChanged(error)) continue
      break
    }
    e.controller = null
    e.state.requesting = false
    if (error === null) succeed(e, data)
    else fail(e, error)
    if (wasWaiting && (error === null || provesReleased(error))) released(e)
    refreshIfDue()
    syncClock()
  }

  function succeed(e: Entry, data: unknown): void {
    e.state.data = data
    e.state.error = null
    e.state.provisional = e.spec.isPending?.(data) ?? false
    e.state.status = 'success'
  }

  function fail(e: Entry, error: unknown): void {
    if (isWaitingError(error)) {
      sawWait.value = true
      Object.assign(e.state, { status: 'waiting', data: null, error: null, provisional: false } satisfies Partial<State>)
      return
    }
    e.state.error = error
    if (isApiError(error) && error.retryAfterSeconds) {
      e.blockedUntil = now() + error.retryAfterSeconds * 1000
      holdUntil = Math.max(holdUntil, e.blockedUntil)
    }
    if (!e.state.provisional && !e.keep) e.state.status = 'error'
  }

  /** 503 대기 하나가 풀림: 자동 확인 중이면 남은 대기를 한 번씩 확인하고, 분석 중이던 결과는 다시 조회할 것으로 표시한다. */
  function released(e: Entry): void {
    for (const other of entries) if (other.spec.isPending) other.refreshDue = true
    if (e.auto && e.round === releaseRound && phase.value !== 'stopped' && visible() && now() >= holdUntil) {
      for (const other of waitingEntries()) enqueue(other, true)
      releaseRound += 1
    }
  }

  /** 503 대기가 모두 풀린 뒤, 분석 중으로 받았던 결과를 한 번만 다시 조회한다. 처음 조회가 진행 중이면 그 뒤에 판단한다. */
  function refreshIfDue(): void {
    if (!visible() || waitingEntries().length > 0) return
    for (const e of entries) {
      if (!e.refreshDue || e.state.requesting) continue
      e.refreshDue = false
      if (e.state.provisional) enqueue(e, false)
    }
  }

  // ── 등록 ──
  function add<T>(spec: ResourceSpec<T>): AnalysisResource<T> {
    const existing = entries.find((e) => e.spec.key === spec.key)
    if (existing) return existing.resource as AnalysisResource<T>
    const e = create(spec as ResourceSpec<unknown>)
    entries.push(e)
    return e.resource as AnalysisResource<T>
  }

  /** 조건이 바뀐 조회로 바꾼다. 이전 조회의 요청과 결과는 버리고, 서버가 정한 재요청 제한이 남아 있으면 그 오류까지 이어받는다. */
  function replace<T>(old: AnalysisResource<T>, spec: ResourceSpec<T>): AnalysisResource<T> {
    const at = entries.findIndex((e) => e.resource === old)
    const prev = entries[at]
    if (!prev || prev.spec.key === spec.key) return old
    const e = create(spec as ResourceSpec<unknown>)
    if (now() < prev.blockedUntil) {
      e.blockedUntil = prev.blockedUntil
      Object.assign(e.state, { status: 'error', error: prev.state.error } satisfies Partial<State>)
    }
    cancel(prev)
    Object.assign(prev.state, { status: 'idle', data: null, error: null, provisional: false } satisfies Partial<State>)
    entries[at] = e
    syncClock()
    return e.resource as AnalysisResource<T>
  }

  function create(spec: ResourceSpec<unknown>): Entry {
    const state = shallowReactive<State>({ status: 'idle', data: null, error: null, requesting: false, provisional: false })
    const e: Entry = {
      spec,
      state,
      seq: 0,
      controller: null,
      auto: false,
      round: 0,
      blockedUntil: 0,
      refreshDue: false,
      keep: false,
      resource: {
        get status() {
          return state.status
        },
        get data() {
          return state.data
        },
        get error() {
          return state.error
        },
        get requesting() {
          return state.requesting
        },
        get provisional() {
          return state.provisional
        },
        async load() {
          if (state.status === 'waiting') return e.resource.check()
          if (!canSend(e)) return false
          Object.assign(state, { status: 'loading', data: null, error: null, provisional: false } satisfies Partial<State>)
          await send(e, begin(e, false))
          return true
        },
        check() {
          if ((state.status !== 'waiting' && !state.provisional) || !canSend(e)) return false
          enqueue(e, false)
          return true
        },
        refresh() {
          if (state.status !== 'success' || !canSend(e)) return false
          enqueue(e, false)
          e.keep = true
          return true
        },
        blockedSeconds: () => Math.max(0, Math.ceil((e.blockedUntil - now()) / 1000)),
      },
    }
    return e
  }

  const memberCount = computed(() => members().length)
  const checkingMembers = computed(() => members().some((e) => e.state.requesting))

  /** 공통 [분석 결과 확인]: 대기 중인 조회를 각각 한 번. 진행 중이면 아무것도 하지 않는다. */
  function checkAll(): boolean {
    if (memberCount.value === 0 || checkingMembers.value || !usable()) return false
    for (const e of members()) enqueue(e, false)
    return true
  }

  function onVisibility(): void {
    if (epoch !== currentEpoch()) return dispose()
    if (visible()) {
      refreshIfDue()
      syncClock()
      turn()
    } else syncClock()
  }

  function dispose(): void {
    if (!alive) return
    alive = false
    pauseClock()
    queue.length = 0
    document.removeEventListener('visibilitychange', onVisibility)
    unregister()
    for (const e of entries) {
      cancel(e)
      Object.assign(e.state, { status: 'idle', data: null, error: null, provisional: false } satisfies Partial<State>)
    }
  }

  document.addEventListener('visibilitychange', onVisibility)
  const unregister = onSessionEnd(dispose)
  onScopeDispose(dispose)

  return {
    add,
    replace,
    checkAll,
    /** 대기 표시 단계. 대기가 없으면 idle */
    phase: computed<WaitPhase>(() => (memberCount.value === 0 ? 'idle' : phase.value)),
    /** 공통 버튼은 2 이상일 때만 보인다 */
    waitingCount: readonly(memberCount),
    checking: readonly(checkingMembers),
  }
}
