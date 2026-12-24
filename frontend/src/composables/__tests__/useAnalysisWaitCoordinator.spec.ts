// 분석 대기 관리자(명세 §7): 확인 순서·간격·상한·요청 횟수·취소·격리. 가짜 타이머로 시간을 정확히 움직인다.
import { effectScope, type EffectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@/api/errors'
import { advanceEpoch } from '@/app/session'
import { useAnalysisWaitCoordinator, type AnalysisResource } from '../useAnalysisWaitCoordinator'

type S1 = { analysisPending: boolean; n?: number }
const err = (status: number, code: string, retryAfterSeconds: number | null = null) => new ApiError({ kind: 'http', status, code, retryAfterSeconds })
const WAIT = () => err(503, 'ANALYSIS_IN_PROGRESS')
const CHANGED = () => err(409, 'DATA_CHANGED')

let scope: EffectScope
let allowed: boolean
let hidden: boolean
let log: string[]
let active: number
let maxActive: number

beforeEach(() => {
  vi.useFakeTimers()
  allowed = true
  hidden = false
  log = []
  active = 0
  maxActive = 0
  vi.spyOn(document, 'visibilityState', 'get').mockImplementation(() => (hidden ? 'hidden' : 'visible'))
  scope = effectScope()
})
afterEach(() => {
  scope.stop()
  vi.restoreAllMocks()
  vi.useRealTimers()
})

const make = () => scope.run(() => useAnalysisWaitCoordinator({ canRequest: () => allowed }))!
type Coordinator = ReturnType<typeof make>

/** reply가 오류를 돌려주면 실패, 그 밖은 성공. latency만큼 걸리고 취소되면 canceled로 끝난다. */
function source(name: string, reply: (n: number) => unknown, latency = 0) {
  let n = 0
  return async (signal: AbortSignal): Promise<never> => {
    n += 1
    const at = n
    log.push(name)
    active += 1
    maxActive = Math.max(maxActive, active)
    try {
      if (latency > 0) {
        await new Promise<void>((resolve, reject) => {
          const t = setTimeout(resolve, latency)
          signal.addEventListener('abort', () => {
            clearTimeout(t)
            reject(new ApiError({ kind: 'canceled' }))
          })
        })
      }
      const r = reply(at)
      if (r instanceof Error) throw r
      return r as never
    } finally {
      active -= 1
    }
  }
}
const add = (c: Coordinator, name: string, reply: (n: number) => unknown, latency = 0): AnalysisResource<unknown> =>
  c.add<unknown>({ key: `/${name}`, load: source(name, reply, latency) })
const addS1 = (c: Coordinator, reply: (n: number) => unknown): AnalysisResource<S1> =>
  c.add<S1>({ key: '/s1', load: source('s1', reply), isPending: (d) => d.analysisPending })
const count = (name: string) => log.filter((x) => x === name).length
const pass = (ms: number) => vi.advanceTimersByTimeAsync(ms)
function setHidden(v: boolean) {
  hidden = v
  document.dispatchEvent(new Event('visibilitychange'))
}

describe('간격과 상한', () => {
  it('3초마다 대기 조회 하나만 순서대로 다시 요청한다', async () => {
    const c = make()
    const a = add(c, 'a', WAIT)
    const b = add(c, 'b', WAIT)
    await Promise.all([a.load(), b.load()])
    expect([a.status, b.status, c.waitingCount.value]).toEqual(['waiting', 'waiting', 2])
    log = []
    await pass(2999)
    expect(log).toEqual([])
    await pass(1)
    expect(log).toEqual(['a'])
    await pass(9000)
    expect(log).toEqual(['a', 'b', 'a', 'b'])
  })

  it('10초에 장기화, 60초에 자동 확인을 끝내고 그 뒤 요청이 없다', async () => {
    const c = make()
    const a = add(c, 'a', WAIT)
    await a.load()
    expect(c.phase.value).toBe('initial')
    await pass(9999)
    expect(c.phase.value).toBe('initial')
    await pass(1)
    expect(c.phase.value).toBe('long')
    await pass(49_999)
    expect(c.phase.value).toBe('long')
    await pass(1)
    expect(c.phase.value).toBe('stopped')
    expect(count('a')).toBe(1 + 19)
    await pass(600_000)
    expect(count('a')).toBe(20)
    expect(a.status).toBe('waiting')
    expect(vi.getTimerCount()).toBe(0)
  })

  it('60초에 진행 중이던 자동 요청을 취소하고 대기 상태를 유지한다', async () => {
    const c = make()
    // 한 번에 4초 걸리므로 확인은 대기 시작 후 3초부터 6초 간격이고, 57초에 보낸 요청이 60초에 진행 중이다.
    const a = add(c, 'a', WAIT, 4000)
    void a.load()
    await pass(4000)
    await pass(59_999)
    expect([active, a.requesting]).toEqual([1, true])
    await pass(1)
    expect([c.phase.value, a.status, a.requesting, active]).toEqual(['stopped', 'waiting', false, 0])
    const sent = count('a')
    await pass(60_000)
    expect(count('a')).toBe(sent)
  })

  it('수동 확인은 그 조회만 한 번 요청하고 경과 시간과 상한을 초기화하지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', WAIT)
    const b = add(c, 'b', WAIT)
    await Promise.all([a.load(), b.load()])
    await pass(59_000)
    log = []
    expect(a.check()).toBe(true)
    await pass(0)
    expect(log).toEqual(['a'])
    await pass(1000)
    expect(c.phase.value).toBe('stopped')
    log = []
    expect(b.check()).toBe(true)
    await pass(600_000)
    expect(log).toEqual(['b'])
    expect(c.phase.value).toBe('stopped')
  })
})

describe('대기 해제', () => {
  it('하나가 풀리면 남은 대기를 바로 한 번씩 확인하고, 다른 조회의 성공을 추정하지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', (n) => (n < 2 ? WAIT() : 'A'))
    const b = add(c, 'b', (n) => (n < 3 ? WAIT() : 'B'))
    const d = add(c, 'd', (n) => (n < 2 ? WAIT() : 'D'))
    await Promise.all([a.load(), b.load(), d.load()])
    log = []
    await pass(3000)
    expect([count('a'), count('b'), count('d')]).toEqual([1, 1, 1])
    expect([a.data, b.status, d.data]).toEqual(['A', 'waiting', 'D'])
    await pass(3000)
    expect(b.data).toBe('B')
    expect(c.phase.value).toBe('idle')
    expect(vi.getTimerCount()).toBe(0)
  })

  it('422도 대기가 풀린 응답이고, 연결 실패는 이어서 확인하지 않고 그 조회만 실패다', async () => {
    const c = make()
    const a = add(c, 'a', (n) => (n < 2 ? WAIT() : err(422, 'INSUFFICIENT_TRANSACTION_DATA')))
    const b = add(c, 'b', (n) => (n < 2 ? WAIT() : 'B'))
    await Promise.all([a.load(), b.load()])
    log = []
    await pass(3000)
    expect(log).toEqual(['a', 'b'])
    expect([a.status, b.status]).toEqual(['error', 'success'])

    const c2 = make()
    const x = add(c2, 'x', (n) => (n < 2 ? WAIT() : new ApiError({ kind: 'network' })))
    const y = add(c2, 'y', WAIT)
    await Promise.all([x.load(), y.load()])
    log = []
    await pass(3000)
    expect(log).toEqual(['x'])
    expect([x.status, y.status]).toEqual(['error', 'waiting'])
    await pass(3000)
    expect(log).toEqual(['x', 'y'])
  })

  it('확인 요청은 동시에 2건을 넘지 않는다', async () => {
    const c = make()
    const rs = ['a', 'b', 'd', 'e'].map((x) => add(c, x, (n) => (n < 2 ? WAIT() : x), 1000))
    const loads = rs.map((r) => r.load())
    await pass(1000)
    await Promise.all(loads)
    maxActive = 0
    expect(c.checkAll()).toBe(true)
    expect(rs.every((r) => r.requesting)).toBe(true)
    await pass(2000)
    expect(maxActive).toBe(2)
    expect(rs.map((r) => r.data)).toEqual(['a', 'b', 'd', 'e'])
  })
})

describe('중복 요청 방지', () => {
  it('같은 키는 조회 하나를 함께 쓰고, 진행 중에는 다시 보내지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', () => 'A', 1000)
    expect(add(c, 'a', () => 'other')).toBe(a)
    void a.load()
    expect(await a.load()).toBe(false)
    expect(a.check()).toBe(false)
    await pass(1000)
    expect([count('a'), a.data]).toEqual([1, 'A'])
  })

  it('확인 중에는 [다시 확인하기]·[분석 결과 확인]이 추가 요청을 만들지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', WAIT)
    const b = add(c, 'b', WAIT, 2000)
    void a.load()
    void b.load()
    await pass(2000)
    log = []
    expect(b.check()).toBe(true)
    expect(b.check()).toBe(false)
    expect(c.checking.value).toBe(true)
    expect(c.checkAll()).toBe(false)
    expect(log).toEqual(['b'])
  })

  it('[다시 시도]는 이전 오류를 지우고 한 번 요청한다', async () => {
    const c = make()
    const a = add(c, 'a', (n) => (n === 1 ? err(500, 'INTERNAL_ERROR') : 'A'))
    await a.load()
    expect(a.status).toBe('error')
    await pass(60_000)
    expect(count('a')).toBe(1)
    const p = a.load()
    expect([a.status, a.error]).toEqual(['loading', null])
    await p
    expect([count('a'), a.data]).toEqual([2, 'A'])
  })
})

describe('409·429·503', () => {
  it('409 DATA_CHANGED는 그 조회만 한 번 다시 받고, 또 409면 멈춘다', async () => {
    const c = make()
    const a = add(c, 'a', (n) => (n === 1 ? CHANGED() : 'A'))
    const b = add(c, 'b', CHANGED)
    await Promise.all([a.load(), b.load()])
    expect([a.data, count('a'), b.status, count('b')]).toEqual(['A', 2, 'error', 2])
    await pass(60_000)
    expect(count('b')).toBe(2)
  })

  it('429는 Retry-After까지 그 조회를 막고 자동 차례도 보류하며, 끝나도 그 조회를 자동 요청하지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', (n) => (n < 2 ? WAIT() : err(429, 'TOO_MANY_REQUESTS', 10)))
    const b = add(c, 'b', WAIT)
    await Promise.all([a.load(), b.load()])
    log = []
    await pass(3000)
    expect([a.status, a.blockedSeconds()]).toEqual(['error', 10])
    expect(await a.load()).toBe(false)
    await pass(9000)
    expect(log).toEqual(['a'])
    await pass(3000)
    expect(log).toEqual(['a', 'b'])
    expect(a.blockedSeconds()).toBe(0)
    await pass(12_000)
    expect(count('a')).toBe(1)
    expect(await a.load()).toBe(true)
  })

  it('Retry-After가 없으면 임의의 제한 시간을 만들지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', () => err(429, 'TOO_MANY_REQUESTS'))
    await a.load()
    expect(a.blockedSeconds()).toBe(0)
    expect(await a.load()).toBe(true)
  })

  it('점검 503은 분석 대기가 아니라 오류이고 자동 확인하지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', () => err(503, 'SERVICE_MAINTENANCE', 600))
    await a.load()
    expect([a.status, c.phase.value, a.blockedSeconds()]).toEqual(['error', 'idle', 600])
    await pass(60_000)
    expect(count('a')).toBe(1)
  })
})

describe('200 + 분석 진행 중', () => {
  it('503 대기가 있으면 자동 확인에 넣지 않고, 모두 풀린 뒤 한 번만 다시 조회한다', async () => {
    const c = make()
    const a = add(c, 'a', (n) => (n < 3 ? WAIT() : 'A'))
    const s = addS1(c, (n) => ({ analysisPending: true, n }))
    await Promise.all([a.load(), s.load()])
    expect([s.status, s.provisional, c.waitingCount.value]).toEqual(['success', true, 1])
    await pass(3000)
    expect(count('s1')).toBe(1)
    await pass(3000)
    expect([a.data, count('s1'), s.data?.n]).toEqual(['A', 2, 2])
    await pass(60_000)
    expect(count('s1')).toBe(2)
    expect(s.check()).toBe(true)
  })

  it.each([
    ['분석 중이던 결과는 한 번', true, 2],
    ['이미 끝난 결과는 0번', false, 1],
  ])('수동 확인으로 풀렸을 때 다시 조회하는 횟수: %s', async (_, pending, expected) => {
    const c = make()
    const a = add(c, 'a', (n) => (n < 2 ? WAIT() : 'A'))
    const s = addS1(c, (n) => ({ analysisPending: pending && n === 1 }))
    await Promise.all([a.load(), s.load()])
    a.check()
    await pass(0)
    expect([a.data, count('s1'), s.provisional]).toEqual(['A', expected, false])
  })

  it('503 대기가 없던 화면에서는 결과를 유지한 채 3초 규칙으로 확인하고 끝나면 멈춘다', async () => {
    const c = make()
    const s = addS1(c, (n) => ({ analysisPending: n < 3, n }))
    await s.load()
    expect([c.phase.value, c.waitingCount.value]).toEqual(['initial', 1])
    await pass(3000)
    expect([s.status, s.data?.n]).toEqual(['success', 2])
    await pass(3000)
    expect([s.data?.n, s.provisional, c.phase.value]).toEqual([3, false, 'idle'])
    await pass(60_000)
    expect(count('s1')).toBe(3)
  })

  it('다시 확인하다 실패하면 받은 결과를 지우지 않고 자동 확인만 멈춘다', async () => {
    const c = make()
    const s = addS1(c, (n) => (n === 1 ? { analysisPending: true, n } : new ApiError({ kind: 'network' })))
    await s.load()
    await pass(3000)
    expect([s.status, s.data?.n, s.error instanceof ApiError, c.phase.value]).toEqual(['success', 1, true, 'idle'])
    await pass(60_000)
    expect(count('s1')).toBe(2)
  })
})

describe('숨김 탭', () => {
  it('숨기면 시간과 요청이 멈추고, 돌아오면 즉시 한 번 확인한 뒤 남은 시간만 쓴다', async () => {
    const c = make()
    const a = add(c, 'a', WAIT)
    await a.load()
    await pass(9000)
    expect(count('a')).toBe(4)
    setHidden(true)
    await pass(600_000)
    expect([count('a'), c.phase.value]).toEqual([4, 'initial'])
    setHidden(false)
    await pass(0)
    expect(count('a')).toBe(5)
    await pass(1000)
    expect(c.phase.value).toBe('long')
    await pass(50_000)
    expect(c.phase.value).toBe('stopped')
  })

  it('자동 확인이 끝난 뒤에는 돌아와도 요청하지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', WAIT)
    await a.load()
    await pass(60_000)
    const sent = count('a')
    setHidden(true)
    setHidden(false)
    await pass(60_000)
    expect(count('a')).toBe(sent)
  })
})

describe('정리와 격리', () => {
  it('화면을 떠나면 타이머·요청을 취소하고 늦은 응답을 버린다', async () => {
    const c = make()
    const a = add(c, 'a', WAIT)
    let finish: (v: unknown) => void = () => {}
    let signal: AbortSignal | undefined
    const b = c.add<unknown>({
      key: '/b',
      load: (s) => {
        signal = s
        return new Promise((r) => (finish = r))
      },
    })
    await a.load()
    void b.load()
    scope.stop()
    expect(signal?.aborted).toBe(true)
    expect(vi.getTimerCount()).toBe(0)
    finish('늦은 응답')
    await pass(60_000)
    expect([b.status, b.data, count('a')]).toEqual(['idle', null, 1])
    expect(await a.load()).toBe(false)
    setHidden(true)
    setHidden(false)
    expect(count('a')).toBe(1)
  })

  it('세션이 바뀌면 이전 계정의 데이터를 지우고 요청을 다시 보내지 않는다', async () => {
    const c = make()
    const a = add(c, 'a', () => '계정 A의 값')
    const b = add(c, 'b', WAIT)
    const s = addS1(c, () => ({ analysisPending: true }))
    await Promise.all([a.load(), b.load(), s.load()])
    advanceEpoch()
    expect([a.data, a.status, s.data, s.provisional, c.phase.value]).toEqual([null, 'idle', null, false, 'idle'])
    log = []
    await pass(60_000)
    expect([a.check(), await b.load(), c.checkAll()]).toEqual([false, false, false])
    expect(log).toEqual([])

    const next = make()
    const a2 = add(next, 'a', () => '계정 B의 값')
    expect(a2.data).toBeNull()
    await a2.load()
    expect(a2.data).toBe('계정 B의 값')
  })

  it('인증이 확인되지 않으면 아무 요청도 보내지 않고, 대기 중에 풀려도 멈춘다', async () => {
    allowed = false
    const c = make()
    const a = add(c, 'a', WAIT)
    expect(await a.load()).toBe(false)
    expect([log, a.status]).toEqual([[], 'idle'])
    allowed = true
    await a.load()
    allowed = false
    await pass(30_000)
    expect(count('a')).toBe(1)
  })
})
