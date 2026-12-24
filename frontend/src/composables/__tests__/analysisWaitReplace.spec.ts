// 대기 관리자: 조건이 바뀐 조회로 자리 바꾸기(replace)와 결과를 둔 채 다시 받기(refresh). 60초 제한은 기간을 바꿔도 이어진다(P7-7 D5).
import { effectScope, type EffectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@/api/errors'
import { useAnalysisWaitCoordinator } from '../useAnalysisWaitCoordinator'

type S1 = { analysisPending: boolean; n?: number }
const err = (status: number, code: string, retryAfterSeconds: number | null = null) => new ApiError({ kind: 'http', status, code, retryAfterSeconds })
const WAIT = () => err(503, 'ANALYSIS_IN_PROGRESS')

let scope: EffectScope
let log: string[]
beforeEach(() => {
  vi.useFakeTimers()
  log = []
  scope = effectScope()
})
afterEach(() => {
  scope.stop()
  vi.useRealTimers()
})
const make = () => scope.run(() => useAnalysisWaitCoordinator({ canRequest: () => true }))!
const pass = (ms: number) => vi.advanceTimersByTimeAsync(ms)
const count = (name: string) => log.filter((x) => x === name).length

function spec(name: string, reply: (n: number) => unknown, latency = 0) {
  let n = 0
  return {
    key: `/s1?${name}`,
    isPending: (d: S1) => d.analysisPending,
    load: async (signal: AbortSignal): Promise<S1> => {
      n += 1
      const at = n
      log.push(name)
      signal.addEventListener('abort', () => log.push(`${name} 취소`))
      if (latency > 0) await new Promise((r) => setTimeout(r, latency))
      const r = reply(at)
      if (r instanceof Error) throw r
      return r as S1
    },
  }
}
const PENDING = { analysisPending: true }
const DONE = { analysisPending: false }

describe('replace', () => {
  it('이전 요청을 취소하고, 취소를 무시하고 늦게 온 응답도 어디에도 넣지 않는다', async () => {
    const c = make()
    const old = c.add(spec('이번달', () => ({ ...DONE, n: 1 }), 500))
    void old.load()
    const next = c.replace(old, spec('지난달', () => ({ ...DONE, n: 2 }), 100))
    void next.load()
    await pass(1000)
    expect(log).toEqual(['이번달', '이번달 취소', '지난달'])
    expect([old.status, old.data, next.data?.n]).toEqual(['idle', null, 2])
  })

  it('바뀐 뒤에는 새 조회만 3초마다 확인한다', async () => {
    const c = make()
    const old = c.add(spec('이번달', () => PENDING))
    await old.load()
    await pass(3000)
    expect(count('이번달')).toBe(2)
    const next = c.replace(old, spec('지난달', () => PENDING))
    await next.load()
    await pass(9000)
    expect([count('이번달'), count('지난달')]).toEqual([2, 4])
  })

  it('기간을 여러 번 바꿔도 자동 확인은 모두 합쳐 60초까지다', async () => {
    const c = make()
    let r = c.add(spec('p0', () => PENDING))
    await r.load()
    for (let i = 1; i <= 5; i++) {
      await pass(10_000)
      r = c.replace(r, spec(`p${i}`, () => PENDING))
      await r.load()
    }
    expect(c.phase.value).toBe('long')
    await pass(10_000)
    expect(c.phase.value).toBe('stopped')
    const sent = log.length
    const last = c.replace(r, spec('p9', () => PENDING))
    await last.load()
    await pass(30_000)
    expect(c.phase.value).toBe('stopped')
    expect(log.length).toBe(sent + 1) // 새 기간의 처음 조회 한 번뿐
    expect(last.status).toBe('success')
  })

  it('다른 조회의 503 대기는 시간과 순서를 그대로 유지한다', async () => {
    const c = make()
    const s1 = c.add(spec('이번달', () => PENDING))
    const budget = c.add({ key: '/budget', load: async () => { log.push('예산'); throw WAIT() } })
    await Promise.all([s1.load(), budget.load()])
    await pass(9000)
    const next = c.replace(s1, spec('지난달', () => PENDING))
    await next.load()
    await pass(1000)
    expect(c.phase.value).toBe('long')
    expect(count('예산')).toBe(4)
    await pass(50_000)
    expect([c.phase.value, budget.status, next.status]).toEqual(['stopped', 'waiting', 'success'])
  })

  it('서버가 정한 재요청 제한과 그 오류를 이어받아 기간을 바꿔 피해 갈 수 없다', async () => {
    const c = make()
    const old = c.add(spec('이번달', () => err(429, 'TOO_MANY_REQUESTS', 30)))
    await old.load()
    const next = c.replace(old, spec('지난달', () => DONE))
    expect([next.status, next.blockedSeconds()]).toEqual(['error', 30])
    expect(await next.load()).toBe(false)
    expect(count('지난달')).toBe(0)
    await pass(30_000)
    expect(count('지난달')).toBe(0) // 끝나도 자동으로 보내지 않는다
    expect(await next.load()).toBe(true)
    expect(next.status).toBe('success')
  })

  it('같은 키면 그대로 두고, 화면을 떠난 뒤에는 바뀐 조회도 정리된다', async () => {
    const c = make()
    const s = spec('이번달', () => PENDING)
    const old = c.add(s)
    await old.load()
    expect(c.replace(old, s)).toBe(old)
    const next = c.replace(old, spec('지난달', () => PENDING))
    await next.load()
    scope.stop()
    expect([next.status, next.data]).toEqual(['idle', null])
    const sent = log.length
    await pass(10_000)
    expect(log.length).toBe(sent)
  })
})

describe('refresh', () => {
  it('결과를 둔 채 한 번만 다시 받는다', async () => {
    const c = make()
    const r = c.add(spec('목록', (n) => ({ ...DONE, n }), 100))
    void r.load()
    await pass(100)
    expect(r.refresh()).toBe(true)
    expect([r.status, r.data?.n, r.requesting]).toEqual(['success', 1, true])
    expect(r.refresh()).toBe(false)
    await pass(100)
    expect([r.data?.n, count('목록')]).toEqual([2, 2])
    await pass(10_000)
    expect(count('목록')).toBe(2)
  })

  it('실패하면 결과를 남기고 오류만 알린다. 그 뒤 성공하면 오류가 사라진다', async () => {
    const c = make()
    const r = c.add(spec('목록', (n) => (n === 2 ? err(500, 'INTERNAL_ERROR') : { ...DONE, n })))
    await r.load()
    r.refresh()
    await pass(0)
    expect([r.status, r.data?.n, r.error instanceof ApiError]).toEqual(['success', 1, true])
    r.refresh()
    await pass(0)
    expect([r.data?.n, r.error]).toEqual([3, null])
  })

  it('받은 결과가 없으면 보내지 않고, 처음 조회의 실패는 전처럼 오류다', async () => {
    const c = make()
    const r = c.add(spec('목록', () => err(500, 'INTERNAL_ERROR')))
    expect(r.refresh()).toBe(false)
    await r.load()
    expect([r.status, r.refresh()]).toEqual(['error', false])
  })
})
