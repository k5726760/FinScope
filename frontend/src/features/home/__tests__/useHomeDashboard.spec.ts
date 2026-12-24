// 홈 데이터: 조회 순서, 상태 구분, 요청 횟수, 인증 전 0건, 계정 전환. 실제 http 계층을 쓰고 서버 응답만 가짜로 바꾼다.
import { AxiosError, AxiosHeaders } from 'axios'
import { createPinia, setActivePinia } from 'pinia'
import { effectScope, type EffectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { configureHttp, http } from '@/api/http'
import { handleAnalysisMock } from '@/mocks/analysisMocks'
import { setMockAnalysisScenario } from '@/mocks/analysisState'
import { handleFinanceMock, seedFinanceMocks } from '@/mocks/financeMocks'
import { handleTransactionMock } from '@/mocks/transactionMocks'
import { useAuthStore } from '@/stores/auth'
import { useHomeDashboard } from '../useHomeDashboard'

type Reply = { status: number; data?: unknown; headers?: Record<string, string>; network?: boolean }
const A = 'mock.user-a.dev'
const B = 'mock.user-b.dev'
const original = http.defaults.adapter
let calls: string[]
let tokens: string[]
/** 경로별로 응답을 바꾼다. 없으면 개발용 Mock과 같은 응답. */
let override: Record<string, () => Reply | Promise<Reply>>
let scope: EffectScope

const error = (status: number, code: string, headers?: Record<string, string>): Reply => ({ status, data: { code, message: code }, headers })
const count = (path: string) => calls.filter((c) => c === path).length

function mockReply(url: string, params: Record<string, unknown>, token: string): Reply {
  return (
    handleFinanceMock('get', url, undefined, {}, token, true, false) ??
    handleAnalysisMock('get', url, token, true, false) ??
    handleTransactionMock('get', url, params, token, true, false) ??
    error(404, 'RESOURCE_NOT_FOUND')
  )
}

function signIn(token: string, emailVerified: boolean | null = true) {
  const auth = useAuthStore()
  auth.startSession(token)
  if (emailVerified !== null) {
    auth.me = {
      userId: 1,
      email: 'a@example.test',
      nickname: null,
      role: 'ROLE_USER',
      emailVerified,
      createdAt: '2026-12-01T10:00:00+09:00',
      hasProfileImage: false,
      profileImageUpdatedAt: null,
    }
  }
  return auth
}
const open = () => scope.run(() => useHomeDashboard())!
const pass = (ms: number) => vi.advanceTimersByTimeAsync(ms)

beforeEach(() => {
  vi.useFakeTimers({ now: new Date('2026-12-23T03:00:00Z') })
  setActivePinia(createPinia())
  seedFinanceMocks()
  setMockAnalysisScenario('normal')
  calls = []
  tokens = []
  override = {}
  scope = effectScope()
  configureHttp({ getToken: () => useAuthStore().token, onUnauthorized: () => useAuthStore().endSession() })
  http.defaults.adapter = async (config) => {
    const url = config.url ?? ''
    calls.push(url)
    const token = String(config.headers.Authorization ?? '').slice(7)
    tokens.push(token)
    const r = await (override[url]?.() ?? mockReply(url, (config.params ?? {}) as Record<string, unknown>, token))
    if (config.signal?.aborted) throw new AxiosError('aborted', AxiosError.ERR_CANCELED, config)
    if (r.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    const res = { data: r.data, status: r.status, statusText: '', headers: new AxiosHeaders(r.headers ?? {}), config, request: {} }
    if (r.status >= 400) throw new AxiosError(String(r.status), undefined, config, {}, res)
    return res
  }
})
afterEach(() => {
  scope.stop()
  useAuthStore().endSession()
  http.defaults.adapter = original
  setMockAnalysisScenario('normal')
  vi.useRealTimers()
})

describe('홈 데이터', () => {
  it('정상: 여섯 조회를 한 번씩만 보내고 모두 준비된다', async () => {
    signIn(A)
    const h = open()
    h.start()
    expect(h.overall.value).toBe('loading')
    await pass(0)
    expect([...calls].sort()).toEqual([
      '/categories',
      '/me/budget/daily',
      '/me/financial-profile',
      '/me/runway',
      '/me/spending/summary',
      '/me/transactions',
    ])
    expect(h.outcomes.value).toEqual({ profile: 'ready', runway: 'ready', budget: 'ready', spending: 'ready', recent: 'ready' })
    expect([h.overall.value, h.recent.data?.length, h.wait.phase.value]).toEqual(['ready', 5, 'idle'])
    await pass(120_000)
    expect(calls).toHaveLength(6)
  })

  it.each([[null], [false]])('이메일 인증이 확인되지 않으면(%s) 금융 요청이 0건이다', async (verified) => {
    signIn(A, verified)
    const h = open()
    h.start()
    await pass(120_000)
    expect(calls).toEqual([])
    expect(h.overall.value).toBe('loading')
  })

  it('재무정보 미등록: 런웨이·예산을 요청하지 않고 나머지는 정상 조회한다', async () => {
    signIn(B)
    const h = open()
    h.start()
    await pass(0)
    expect([count('/me/runway'), count('/me/budget/daily')]).toEqual([0, 0])
    expect(h.outcomes.value).toEqual({
      profile: 'profileRequired',
      runway: 'profileRequired',
      budget: 'profileRequired',
      spending: 'ready',
      recent: 'ready',
    })
    expect(h.overall.value).toBe('ready')
  })

  it('재무정보 미등록이고 거래를 분석 중이면 소비 요약만 3초마다 확인한다', async () => {
    setMockAnalysisScenario('pendingThenReady')
    signIn(B)
    const h = open()
    h.start()
    await pass(0)
    expect([h.spending.provisional, h.wait.phase.value]).toEqual([true, 'initial'])
    await pass(9000)
    expect([count('/me/spending/summary'), h.spending.provisional, count('/me/runway')]).toEqual([4, false, 0])
    await pass(60_000)
    expect(count('/me/spending/summary')).toBe(4)
  })

  it('분석 대기: 재무정보·소비·최근 거래는 바로 보이고, 끝나면 런웨이·예산과 소비 요약이 갱신된다', async () => {
    setMockAnalysisScenario('pendingThenReady')
    signIn(A)
    const h = open()
    h.start()
    await pass(0)
    expect(h.outcomes.value).toEqual({ profile: 'ready', runway: 'waiting', budget: 'waiting', spending: 'ready', recent: 'ready' })
    expect([h.overall.value, h.spending.provisional, h.wait.waitingCount.value]).toEqual(['ready', true, 2])
    await pass(9000)
    expect(h.outcomes.value).toMatchObject({ runway: 'ready', budget: 'ready' })
    expect(h.spending.provisional).toBe(false)
    // 처음 2건 + 3·6·9초 차례 3건 + 풀린 뒤 남은 조회 1건. 소비 요약은 처음과 풀린 뒤 1건씩.
    expect([count('/me/spending/summary'), count('/me/runway') + count('/me/budget/daily')]).toEqual([2, 6])
    expect([count('/me/financial-profile'), count('/me/transactions'), count('/categories')]).toEqual([1, 1, 1])
  })

  it('거래 부족은 실패가 아니라 별도 상태다', async () => {
    setMockAnalysisScenario('insufficient')
    signIn(A)
    const h = open()
    h.start()
    await pass(0)
    expect(h.outcomes.value).toMatchObject({ profile: 'ready', runway: 'insufficientData', budget: 'insufficientData' })
    expect(h.overall.value).toBe('ready')
  })

  it('한 조회만 실패하면 부분 실패이고, 그 조회만 다시 시도한다', async () => {
    override['/me/runway'] = () => error(500, 'INTERNAL_ERROR')
    signIn(A)
    const h = open()
    h.start()
    await pass(0)
    expect([h.overall.value, h.outcomes.value.runway, h.outcomes.value.budget]).toEqual(['partialFailure', 'failed', 'ready'])
    delete override['/me/runway']
    calls = []
    await h.runway.load()
    expect([calls, h.overall.value]).toEqual([['/me/runway'], 'ready'])
  })

  it('재무정보 조회만 실패하면 런웨이·예산은 유지하고, 다시 시도해도 이미 받은 조회를 반복하지 않는다', async () => {
    override['/me/financial-profile'] = () => ({ status: 0, network: true })
    signIn(A)
    const h = open()
    h.start()
    await pass(0)
    expect(h.outcomes.value).toMatchObject({ profile: 'failed', runway: 'ready', budget: 'ready' })
    delete override['/me/financial-profile']
    calls = []
    await h.retryProfile()
    await pass(0)
    expect(calls).toEqual(['/me/financial-profile'])
  })

  it('전체 실패와 점검을 구분하고, 재무정보가 점검 응답이면 런웨이·예산을 더 요청하지 않는다', async () => {
    const paths = ['/me/financial-profile', '/me/runway', '/me/budget/daily', '/me/spending/summary', '/me/transactions', '/categories']
    for (const p of paths) override[p] = () => ({ status: 0, network: true })
    signIn(A)
    const h = open()
    h.start()
    await pass(0)
    expect([h.overall.value, new Set(Object.values(h.outcomes.value))]).toEqual(['totalFailure', new Set(['failed'])])

    calls = []
    for (const p of paths) override[p] = () => error(503, 'SERVICE_MAINTENANCE', { 'retry-after': '600' })
    const h2 = open()
    h2.start()
    await pass(0)
    expect(new Set(Object.values(h2.outcomes.value))).toEqual(new Set(['maintenance']))
    expect(count('/me/runway') + count('/me/budget/daily')).toBe(0)
    expect(h2.profile.blockedSeconds()).toBe(600)
  })

  it('401이면 세션이 한 번 끝나고 데이터가 지워지며 더 요청하지 않는다', async () => {
    setMockAnalysisScenario('pending')
    const auth = signIn(A)
    const h = open()
    h.start()
    await pass(0)
    expect(h.profile.data).not.toBeNull()
    override['/me/runway'] = override['/me/budget/daily'] = () => error(401, 'UNAUTHORIZED')
    calls = []
    await pass(120_000)
    expect([calls.length, auth.isAuthenticated]).toEqual([1, false])
    expect([h.profile.data, h.spending.data, h.recent.data]).toEqual([null, null, null])
  })

  it('계정을 바꾸면 이전 계정의 늦은 응답이 새 화면에 섞이지 않는다', async () => {
    let finish: (r: Reply) => void = () => {}
    override['/me/transactions'] = () => new Promise<Reply>((r) => (finish = r))
    signIn(A)
    const first = open()
    first.start()
    await pass(0)
    expect(first.profile.data?.profile.currentBalance).toBe(5_000_000)
    const late = mockReply('/me/transactions', { limit: 5 }, A)
    delete override['/me/transactions']
    signIn(B)
    calls = []
    tokens = []
    const second = open()
    second.start()
    finish(late)
    await pass(0)
    expect([first.profile.data, first.recent.data]).toEqual([null, null])
    expect([second.outcomes.value.profile, second.recent.data]).toEqual(['profileRequired', []])
    expect(new Set(tokens)).toEqual(new Set([B]))
  })

  it('화면을 떠나면 대기 확인을 멈춘다', async () => {
    setMockAnalysisScenario('pending')
    signIn(A)
    open().start()
    await pass(3000)
    calls = []
    scope.stop()
    await pass(120_000)
    expect(calls).toEqual([])
    expect(vi.getTimerCount()).toBe(0)
  })
})
