// main.ts를 그대로 실행하는 통합 테스트 도우미. 실제 라우터·가드·HTTP 훅·스토어를 쓰고 Axios 어댑터만 바꾼다(실제 요청 없음).
import { AxiosError, AxiosHeaders, CanceledError, type AxiosAdapter } from 'axios'
import { vi } from 'vitest'
import type { App } from 'vue'
import type { Router } from 'vue-router'
import type { MeResponse } from '@/api/types'

export const TOKEN_KEY = 'finscope.session.v1'

export interface Reply {
  status: number
  data?: unknown
  headers?: Record<string, string>
}
/** 요청마다 응답을 정한다. undefined면 404(점검 상태는 OFF). */
export type Server = (call: { method: string; url: string; token: string | null }) => Reply | Promise<Reply> | undefined

export function okMe(over: Partial<MeResponse> = {}): Reply {
  const data: MeResponse = {
    userId: 1,
    email: 'a@example.test',
    createdAt: '2026-12-01T10:00:00+09:00',
    role: 'ROLE_USER',
    emailVerified: true,
    nickname: null,
    hasProfileImage: false,
    profileImageUpdatedAt: null,
    ...over,
  }
  return { status: 200, data, headers: { etag: '"1"' } }
}

/** 이메일 인증이 필요한 금융 API로 보낸 요청(내 정보 GET /me와 공개 API는 제외). */
export function protectedCalls(calls: readonly string[]): string[] {
  return calls.filter((c) => /^\w+ \/(me\/|categories)/.test(c))
}

export async function bootApp(path: string, server: Server, token: string | null = 'h.p.s') {
  vi.resetModules()
  document.body.innerHTML = '<div id="app"></div>'
  window.history.replaceState(null, '', path)
  window.sessionStorage.clear()
  if (token) window.sessionStorage.setItem(TOKEN_KEY, token)
  vi.spyOn(window, 'scrollTo').mockImplementation(() => {})
  const calls: string[] = []
  const { http } = await import('@/api/http')
  const adapter: AxiosAdapter = async (config) => {
    const url = config.url ?? ''
    const method = (config.method ?? 'get').toUpperCase()
    calls.push(`${method} ${url}`)
    const auth = String(config.headers?.Authorization ?? '')
    // 실제 어댑터처럼 취소 신호가 오면 응답을 기다리지 않고 끝낸다(세션이 끝난 요청).
    const canceled = new Promise<never>((_, reject) => {
      config.signal?.addEventListener?.('abort', () => reject(new CanceledError()))
    })
    const reply =
      (await Promise.race([server({ method, url, token: auth.startsWith('Bearer ') ? auth.slice(7) : null }), canceled])) ??
      (url === '/service-status'
        ? { status: 200, data: { mode: 'OFF', message: null, expectedEndAt: null, checkedAt: '2026-12-23T10:00:00+09:00' }, headers: {} }
        : { status: 404, data: { code: 'RESOURCE_NOT_FOUND', message: 'test' }, headers: {} })
    const res = { data: reply.data ?? '', status: reply.status, statusText: String(reply.status), headers: new AxiosHeaders(reply.headers ?? {}), config, request: {} }
    if (reply.status >= 400) throw new AxiosError(`test ${reply.status}`, undefined, config, {}, res)
    return res
  }
  http.defaults.adapter = adapter
  // vi.importActual: 진입 파일을 타입 검사 대상으로 끌어오지 않고 실행만 한다.
  await vi.importActual('@/main')
  return { calls }
}

function mounted(): App | undefined {
  return (document.querySelector('#app') as (HTMLElement & { __vue_app__?: App }) | null)?.__vue_app__
}

/** 뒤로 가기처럼 화면에 링크가 없는 이동. */
export async function go(path: string): Promise<void> {
  await (mounted()!.config.globalProperties.$router as Router).push(path)
}

export async function until(check: () => unknown): Promise<void> {
  await vi.waitFor(check, { timeout: 8000 })
}

export function q<T extends HTMLElement = HTMLElement>(selector: string): T {
  const el = document.querySelector<T>(selector)
  if (!el) throw new Error(`없는 요소: ${selector}`)
  return el
}

/** 글자로 버튼·링크를 찾는다. */
export function byText(text: string, scope = 'body'): HTMLElement {
  const found = Array.from(q(scope).querySelectorAll<HTMLElement>('a, button')).find((e) => e.textContent?.trim() === text)
  if (!found) throw new Error(`없는 버튼·링크: ${text}`)
  return found
}

export function type(selector: string, value: string): void {
  const el = q<HTMLInputElement>(selector)
  el.value = value
  el.dispatchEvent(new Event('input', { bubbles: true }))
}

export function redirectParam(): string | null {
  return new URLSearchParams(window.location.search).get('redirect')
}

export function cleanUp(): void {
  // 앱을 내려 주소 변경 등을 듣는 처리가 다음 테스트에 남지 않게 한다.
  mounted()?.unmount()
  vi.restoreAllMocks()
  window.sessionStorage.clear()
  document.body.innerHTML = ''
  window.history.replaceState(null, '', '/')
}
