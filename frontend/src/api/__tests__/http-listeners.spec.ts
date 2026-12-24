// 요청이 끝나면 취소 신호에 붙인 리스너를 남기지 않는다. 세션 신호는 로그인하는 동안 계속 살아 있어, 남으면 요청마다 쌓이고
// 떠난 화면까지 메모리에 붙잡는다(P7-6E 결함 3). 요청 결과·취소 규칙은 그대로인지도 함께 확인한다.
import { AxiosError, AxiosHeaders, CanceledError, type AxiosAdapter, type InternalAxiosRequestConfig } from 'axios'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { advanceEpoch, epochSignal } from '@/app/session'
import { useAuthStore } from '@/stores/auth'
import { configureHttp, http, request } from '../http'

type Reply = { status: number; data?: unknown }
const live = new Map<AbortSignal, Set<unknown>>()
const count = (signal: AbortSignal) => live.get(signal)?.size ?? 0

let original: typeof http.defaults.adapter
let handler: (config: InternalAxiosRequestConfig) => Promise<Reply>
let sent: InternalAxiosRequestConfig[]
let unauthorized: ReturnType<typeof vi.fn<() => void>>

/** 응답이 오지 않는 요청. 취소 신호가 오면 실제 어댑터처럼 끝난다. */
const hang = (config: InternalAxiosRequestConfig) =>
  new Promise<Reply>((_, reject) => {
    const signal = config.signal as AbortSignal
    const stop = () => {
      signal.removeEventListener('abort', stop)
      reject(new CanceledError())
    }
    signal.addEventListener('abort', stop)
  })
const tick = () => new Promise((r) => setTimeout(r))

beforeEach(() => {
  live.clear()
  sent = []
  const add = AbortSignal.prototype.addEventListener
  const remove = AbortSignal.prototype.removeEventListener
  vi.spyOn(AbortSignal.prototype, 'addEventListener').mockImplementation(function (this: AbortSignal, ...args: unknown[]) {
    if (args[0] === 'abort') live.set(this, (live.get(this) ?? new Set()).add(args[1]))
    return Reflect.apply(add, this, args)
  })
  vi.spyOn(AbortSignal.prototype, 'removeEventListener').mockImplementation(function (this: AbortSignal, ...args: unknown[]) {
    live.get(this)?.delete(args[1])
    return Reflect.apply(remove, this, args)
  })
  original = http.defaults.adapter
  const adapter: AxiosAdapter = async (config) => {
    sent.push(config)
    const r = await handler(config)
    const res = { data: r.data ?? {}, status: r.status, statusText: '', headers: new AxiosHeaders({ ETag: '"3"' }), config, request: {} }
    if (r.status >= 400) throw new AxiosError('x', undefined, config, {}, res)
    return res
  }
  http.defaults.adapter = adapter
  unauthorized = vi.fn<() => void>()
  configureHttp({ getToken: () => 'a.b.c', onUnauthorized: unauthorized })
  handler = async () => ({ status: 200, data: { ok: true } })
  window.sessionStorage.clear()
  setActivePinia(createPinia())
  advanceEpoch()
})

afterEach(() => {
  http.defaults.adapter = original
  vi.restoreAllMocks()
  window.sessionStorage.clear()
})

describe('요청이 끝난 뒤 취소 신호 리스너', () => {
  it('정상 응답: 응답 계약은 그대로이고 두 신호 모두 리스너가 남지 않는다', async () => {
    const ctl = new AbortController()
    const session = epochSignal()
    const p = request('GET', '/me/runway', { signal: ctl.signal })
    expect([count(session), count(ctl.signal)]).toEqual([1, 1])
    await expect(p).resolves.toEqual({ data: { ok: true }, status: 200, headers: { etag: '"3"' } })
    expect([count(session), count(ctl.signal)]).toEqual([0, 0])
  })

  it.each([
    [400, 'INVALID_REQUEST'],
    [401, 'UNAUTHORIZED'],
    [409, 'IDEMPOTENCY_KEY_REUSED'],
    [500, 'INTERNAL_ERROR'],
    [503, 'ANALYSIS_IN_PROGRESS'],
  ])('오류 응답 %i: 오류 코드는 그대로이고 리스너가 남지 않는다', async (status, code) => {
    const ctl = new AbortController()
    handler = async () => ({ status, data: { code, message: 'x' } })
    await expect(request('POST', '/me/transactions', { signal: ctl.signal, headers: { 'Idempotency-Key': 'k-1' } })).rejects.toMatchObject({ status, code })
    expect([count(epochSignal()), count(ctl.signal)]).toEqual([0, 0])
    expect(unauthorized).toHaveBeenCalledTimes(status === 401 ? 1 : 0)
    expect(sent.map((c) => c.headers['Idempotency-Key'])).toEqual(['k-1'])
  })

  it.each([
    ['타임아웃', AxiosError.ECONNABORTED, 'timeout'],
    ['연결 실패', AxiosError.ERR_NETWORK, 'network'],
  ])('%s: 리스너가 남지 않고 다시 보내지 않는다', async (_, code, kind) => {
    const ctl = new AbortController()
    handler = (config) => Promise.reject(new AxiosError('x', code, config))
    await expect(request('GET', '/me/runway', { signal: ctl.signal })).rejects.toMatchObject({ kind })
    expect([count(epochSignal()), count(ctl.signal)]).toEqual([0, 0])
    expect(sent).toHaveLength(1)
  })

  it('진행 중에 외부 신호로 취소: 그 요청만 끝나고 세션 신호에 리스너가 남지 않는다', async () => {
    const [a, b] = [new AbortController(), new AbortController()]
    handler = hang
    const first = request('GET', '/me/runway', { signal: a.signal })
    const second = request('GET', '/me/budget/daily', { signal: b.signal })
    await tick()
    a.abort()
    await expect(first).rejects.toMatchObject({ kind: 'canceled' })
    expect(count(epochSignal())).toBe(1)
    expect((sent[1]!.signal as AbortSignal).aborted).toBe(false)
    b.abort()
    await expect(second).rejects.toMatchObject({ kind: 'canceled' })
    expect(count(epochSignal())).toBe(0)
  })

  it('보내기 전에 이미 취소된 외부 신호: 요청하지 않고 리스너도 붙이지 않는다', async () => {
    const ctl = new AbortController()
    ctl.abort()
    await expect(request('GET', '/me/runway', { signal: ctl.signal })).rejects.toMatchObject({ kind: 'canceled' })
    expect(sent).toHaveLength(0)
    expect([count(epochSignal()), count(ctl.signal)]).toEqual([0, 0])
  })

  it('외부 신호 하나로 여러 요청을 보내도 끝난 만큼 줄고, 끝난 뒤 취소해도 결과가 바뀌지 않는다', async () => {
    const ctl = new AbortController()
    const results = await Promise.all(['/a', '/b', '/c'].map((url) => request('GET', url, { signal: ctl.signal })))
    expect([count(epochSignal()), count(ctl.signal)]).toEqual([0, 0])
    ctl.abort()
    expect(results.map((r) => r.status)).toEqual([200, 200, 200])
    expect(sent.map((c) => (c.signal as AbortSignal).aborted)).toEqual([false, false, false])
  })

  it('화면을 30번 드나들어도(완료 1건, 떠날 때 취소 1건) 세션 신호의 리스너가 늘지 않는다', async () => {
    const session = epochSignal()
    for (let i = 0; i < 30; i++) {
      const screen = new AbortController()
      handler = async (c) => (c.url === '/slow' ? hang(c) : { status: 200 })
      const slow = request('GET', '/slow', { signal: screen.signal })
      await request('GET', '/fast', { signal: screen.signal })
      screen.abort()
      await expect(slow).rejects.toMatchObject({ kind: 'canceled' })
    }
    expect(epochSignal()).toBe(session)
    expect(count(session)).toBe(0)
  })
})

describe('세션이 바뀔 때', () => {
  it.each([
    ['로그아웃', () => useAuthStore().endSession()],
    ['계정 전환', () => useAuthStore().startSession('d.e.f')],
  ])('%s: 진행 중 요청을 취소하고 이전 신호와 새 신호 모두 리스너가 남지 않는다', async (_, change) => {
    useAuthStore().startSession('a.b.c')
    const before = epochSignal()
    const ctl = new AbortController()
    handler = hang
    const p = request('GET', '/me/runway', { signal: ctl.signal })
    await tick()
    change()
    await expect(p).rejects.toMatchObject({ kind: 'stale' })
    expect((sent[0]!.signal as AbortSignal).aborted).toBe(true)
    expect(ctl.signal.aborted).toBe(false)
    expect([count(before), count(ctl.signal), count(epochSignal())]).toEqual([0, 0, 0])
  })

  it('취소를 무시하고 늦게 온 이전 세션 응답도 버리고 리스너를 정리한다', async () => {
    const ctl = new AbortController()
    let release = () => {}
    handler = () => new Promise((r) => (release = () => r({ status: 200, data: { userId: 1 } })))
    const p = request('GET', '/me', { signal: ctl.signal })
    await tick()
    const before = epochSignal()
    advanceEpoch()
    release()
    await expect(p).rejects.toMatchObject({ kind: 'stale' })
    expect([count(before), count(ctl.signal)]).toEqual([0, 0])
  })
})
