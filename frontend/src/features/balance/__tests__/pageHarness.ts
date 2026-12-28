// 잔액 전망·소득 변화 분석 화면 테스트의 공통 준비. 실제 http 계층을 쓰고 서버 응답만 개발용 Mock으로 바꾼다.
import { mount, type VueWrapper } from '@vue/test-utils'
import { AxiosError, AxiosHeaders, CanceledError, type InternalAxiosRequestConfig } from 'axios'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick, type Component } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { vi } from 'vitest'
import { configureHttp, http } from '@/api/http'
import { handleAnalysisMock, handleOutlookMock } from '@/mocks/analysisMocks'
import { setMockAnalysisScenario, type MockAnalysisScenario } from '@/mocks/analysisState'
import { handleFinanceMock, seedFinanceMocks } from '@/mocks/financeMocks'
import { useAuthStore } from '@/stores/auth'

export type Reply = { status: number; data?: unknown; headers?: Record<string, string>; network?: boolean }
export type Ask = (body: unknown, real: () => Reply) => Reply | Promise<Reply>
export const A = 'mock.user-a.dev'
export const B = 'mock.user-b.dev'
export const IRREGULAR = 'mock.admin.dev'
export const PROFILE = '/me/financial-profile'
export const RUNWAY = '/me/runway'
export const FORECAST = '/me/forecast'
export const SIMULATION = '/me/income-simulations'

export const error = (status: number, code: string, message = '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', extra: Record<string, unknown> = {}, headers?: Record<string, string>): Reply => ({
  status,
  data: { code, message, ...extra },
  headers,
})
export const FAIL = () => error(500, 'INTERNAL_ERROR')

const original = http.defaults.adapter
export const state = {
  calls: [] as { method: string; url: string; body: Record<string, unknown> | null }[],
  override: {} as Record<string, Ask | undefined>,
  wrapper: null as VueWrapper | null,
}
export const count = (url: string) => state.calls.filter((c) => c.url === url).length
export const bodies = () => state.calls.filter((c) => c.url === SIMULATION).map((c) => c.body)

export const pass = async (ms = 0) => {
  await vi.advanceTimersByTimeAsync(ms)
  await nextTick()
}

/** 취소된 요청은 실제 브라우저처럼 거부한다. */
function untilAborted(config: InternalAxiosRequestConfig): Promise<never> {
  return new Promise((_, reject) => {
    const s = config.signal as AbortSignal | undefined
    s?.addEventListener('abort', () => reject(new CanceledError()))
  })
}

export function setup(): void {
  vi.useFakeTimers({ now: new Date('2026-12-24T03:00:00Z') })
  setActivePinia(createPinia())
  seedFinanceMocks()
  state.calls = []
  state.override = {}
  state.wrapper = null
  configureHttp({ getToken: () => useAuthStore().token, onUnauthorized: () => useAuthStore().endSession() })
  http.defaults.adapter = async (config) => {
    const url = config.url ?? ''
    const method = config.method ?? 'get'
    const body = typeof config.data === 'string' && config.data !== '' ? (JSON.parse(config.data) as Record<string, unknown>) : null
    state.calls.push({ method, url, body })
    const token = String(config.headers.Authorization ?? '').slice(7)
    const real = (): Reply =>
      handleFinanceMock(method, url, config.data, {}, token, true, false) ??
      handleAnalysisMock(method, url, token, true, false) ??
      handleOutlookMock(method, url, token, true, false, config.data) ??
      error(404, 'RESOURCE_NOT_FOUND', '')
    const r = await Promise.race([Promise.resolve(state.override[url]?.(body, real) ?? real()), untilAborted(config)])
    if (r.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    const res = { data: r.data, status: r.status, statusText: '', headers: new AxiosHeaders(r.headers ?? {}), config, request: {} }
    if (r.status >= 400) throw new AxiosError(String(r.status), undefined, config, {}, res)
    return res
  }
}

export function teardown(): void {
  state.wrapper?.unmount()
  useAuthStore().endSession()
  http.defaults.adapter = original
  setMockAnalysisScenario('normal')
  vi.useRealTimers()
  document.body.innerHTML = ''
}

export async function open(view: Component, scenario: MockAnalysisScenario = 'normal', token = A): Promise<void> {
  setMockAnalysisScenario(scenario)
  const auth = useAuthStore()
  auth.startSession(token)
  auth.me = { userId: 1, email: 'a@example.test', nickname: null, role: 'ROLE_USER', emailVerified: true, createdAt: '2026-12-01T10:00:00+09:00', hasProfileImage: false, profileImageUpdatedAt: null }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/page', component: view },
      { path: '/:p(.*)*', component: { template: '<i id="other" />' } },
    ],
  })
  await router.push('/page')
  state.wrapper = mount({ template: '<main id="main" tabindex="-1"><RouterView /></main>' }, { global: { plugins: [router] }, attachTo: document.body })
  await settle()
}
export async function settle(): Promise<void> {
  await pass()
  await vi.dynamicImportSettled()
  await pass()
}

export const text = (root: ParentNode = document.body) => (root.textContent ?? '').replace(/\s+/g, ' ').trim()
export const find = (label: string) => Array.from(document.querySelectorAll('button')).find((e) => text(e).endsWith(label))
export function button(label: string): HTMLButtonElement {
  const b = find(label)
  if (!b) throw new Error(`없는 버튼: ${label}`)
  return b
}
/** dl의 이름 → 값 */
export function facts(root: ParentNode = document): Record<string, string> {
  return Object.fromEntries(Array.from(root.querySelectorAll('dt')).map((dt) => [text(dt), text(dt.nextElementSibling!)]))
}
/** 서버 응답의 일부만 바꾼다. */
export const patched =
  (over: Record<string, unknown> | ((data: Record<string, unknown>) => Record<string, unknown>)): Ask =>
  (_, real) => {
    const r = real()
    const data = r.data as Record<string, unknown>
    return { ...r, data: { ...data, ...(typeof over === 'function' ? over(data) : over) } }
  }
