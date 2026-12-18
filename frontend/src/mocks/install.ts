// 개발 전용 Mock 응답(FINSCOPE_DEV_MOCK). main.ts가 import.meta.env.DEV && VITE_USE_MOCK === 'true'일 때만 동적으로 불러온다.
// 운영 빌드에는 포함되지 않는다(빌드 결과에서 표식 문자열 0건으로 확인). 실제 백엔드 연동 검증을 대신하지 않는다.
import { AxiosError, AxiosHeaders, CanceledError, type AxiosAdapter, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios'
import { http } from '@/api/http'
import type { MeResponse, ServiceStatusResponse } from '@/api/types'

export const DEV_MOCK_MARKER = 'FINSCOPE_DEV_MOCK'

/** 가짜 계정(실제 데이터 아님). 토큰은 JWT 모양만 흉내 낸 고정 문자열이다. */
export const MOCK_ACCOUNTS = {
  'mock.user-a.dev': { userId: 9001, email: 'user-a@example.test', nickname: '사용자A', role: 'ROLE_USER', emailVerified: true },
  'mock.user-b.dev': { userId: 9002, email: 'user-b@example.test', nickname: '사용자B', role: 'ROLE_USER', emailVerified: true },
  'mock.admin.dev': { userId: 9003, email: 'admin@example.test', nickname: '관리자', role: 'ROLE_ADMIN', emailVerified: true },
  'mock.unverified.dev': { userId: 9004, email: 'new@example.test', nickname: null, role: 'ROLE_USER', emailVerified: false },
} as const satisfies Record<string, Pick<MeResponse, 'userId' | 'email' | 'nickname' | 'role' | 'emailVerified'>>

export type MockToken = keyof typeof MOCK_ACCOUNTS

const mockState = { maintenance: 'OFF' as ServiceStatusResponse['mode'], meDelayMs: 300 }

export function setMockMaintenance(mode: ServiceStatusResponse['mode']): void {
  mockState.maintenance = mode
}

export function setMockMeDelay(ms: number): void {
  mockState.meDelayMs = ms
}

function wait(ms: number, signal?: AbortSignal | { aborted?: boolean } | null): Promise<void> {
  return new Promise((resolve, reject) => {
    const s = signal as AbortSignal | undefined
    if (s?.aborted) return reject(new CanceledError())
    const t = setTimeout(resolve, ms)
    s?.addEventListener?.('abort', () => {
      clearTimeout(t)
      reject(new CanceledError())
    })
  })
}

function respond(config: InternalAxiosRequestConfig, status: number, data: unknown, headers: Record<string, string> = {}): AxiosResponse {
  return { data, status, statusText: String(status), headers: new AxiosHeaders(headers), config, request: {} }
}

function errorBody(code: string, message: string) {
  return { code, message, timestamp: new Date().toISOString(), traceId: 'dev-mock' }
}

const adapter: AxiosAdapter = async (config) => {
  const url = config.url ?? ''
  const auth = String(config.headers?.Authorization ?? '')
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : null

  let res: AxiosResponse
  if (config.method === 'get' && url === '/service-status') {
    await wait(50, config.signal)
    res = respond(config, 200, {
      mode: mockState.maintenance,
      message: mockState.maintenance === 'ON' ? '개발용 점검 안내' : null,
      expectedEndAt: null,
      checkedAt: new Date().toISOString(),
    } satisfies ServiceStatusResponse)
  } else if (config.method === 'get' && url === '/me') {
    await wait(mockState.meDelayMs, config.signal)
    const account = token && token in MOCK_ACCOUNTS ? MOCK_ACCOUNTS[token as MockToken] : null
    res = account
      ? respond(config, 200, { ...account, createdAt: '2026-12-01T10:00:00+09:00', hasProfileImage: false, profileImageUpdatedAt: null } satisfies MeResponse, { etag: '"0"' })
      : respond(config, 401, errorBody('UNAUTHORIZED', '로그인이 필요합니다.'))
  } else {
    await wait(50, config.signal)
    res = respond(config, 404, errorBody('RESOURCE_NOT_FOUND', '개발용 Mock에 없는 요청입니다.'))
  }
  if (res.status >= 400) {
    throw new AxiosError(`mock ${res.status}`, undefined, config, {}, res)
  }
  return res
}

export function installDevMocks(): void {
  http.defaults.adapter = adapter
  document.documentElement.dataset.devMock = 'on'
}
