// 개발 전용 Mock 응답(FINSCOPE_DEV_MOCK). main.ts가 import.meta.env.DEV && VITE_USE_MOCK === 'true'일 때만 동적으로 불러온다.
// 운영 빌드에는 포함되지 않는다(빌드 결과에서 표식 문자열 0건으로 확인). 실제 백엔드 연동 검증을 대신하지 않는다.
import { AxiosError, AxiosHeaders, CanceledError, type AxiosAdapter, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios'
import { http } from '@/api/http'
import type { MeResponse, NoticePage, ServiceStatusResponse } from '@/api/types'
import { MOCK_ITEMS, MOCK_MAINTENANCE, MOCK_PINNED } from './publicFixtures'
import { handleAccountMock, mockMe, setMockAccountScenario, setMockPhoto, type MockAccountScenario } from './accountMocks'
import { checkPhoto, drawStoredPreview } from '@/features/mypage/photoFile'
import { handleAdminMock, mockServiceMode, setMockAdminScenario, setMockServiceMode, type MockAdminScenario } from './adminMocks'
import { handleAlertMock, setMockAlertScenario, type MockAlertScenario } from './alertMocks'
import { handleAnalysisMock, handleOutlookMock } from './analysisMocks'
import { setMockAnalysisScenario, type MockAnalysisScenario } from './analysisState'
import { handleAuthMock, mockAccountByToken, registerMockAccount } from './authMocks'
import { handleFinanceMock, setMockFinanceScenario, type MockFinanceScenario } from './financeMocks'
import { handleImportMock, setMockImportHistoryScenario, setMockImportScenario, type MockImportHistoryScenario, type MockImportScenario } from './importMocks'
import { handleSpendingMock, setMockSpendingScenario, type MockSpendingScenario } from './spendingMocks'
import { handleTransactionMock, handleTransactionWriteMock, setMockTransactionScenario, type MockTransactionScenario } from './transactionMocks'

export const DEV_MOCK_MARKER = 'FINSCOPE_DEV_MOCK'

/** 가짜 계정(실제 데이터 아님). 토큰은 JWT 모양만 흉내 낸 고정 문자열이다. */
export const MOCK_ACCOUNTS = {
  'mock.user-a.dev': { userId: 9001, email: 'user-a@example.test', nickname: '사용자A', role: 'ROLE_USER', emailVerified: true },
  'mock.user-b.dev': { userId: 9002, email: 'user-b@example.test', nickname: '사용자B', role: 'ROLE_USER', emailVerified: true },
  'mock.admin.dev': { userId: 9003, email: 'admin@example.test', nickname: '관리자', role: 'ROLE_ADMIN', emailVerified: true },
  'mock.unverified.dev': { userId: 9004, email: 'new@example.test', nickname: null, role: 'ROLE_USER', emailVerified: false },
} as const satisfies Record<string, Pick<MeResponse, 'userId' | 'email' | 'nickname' | 'role' | 'emailVerified'>>

export type MockToken = keyof typeof MOCK_ACCOUNTS

for (const [t, a] of Object.entries(MOCK_ACCOUNTS)) registerMockAccount(t, a)

export type MockServiceScenario = ServiceStatusResponse['mode'] | 'ON_WITH_END' | 'NETWORK_ERROR'
/** 내 정보(GET /me) 응답: 이메일 인증 여부를 확인하지 못하는 상황을 만든다. */
export type MockMeScenario = 'normal' | 'error' | 'network' | 'limit'
export type MockNoticeScenario = 'normal' | 'empty' | 'error' | 'slow'

const mockState = {
  maintenance: 'OFF' as MockServiceScenario,
  notices: 'normal' as MockNoticeScenario,
  me: 'normal' as MockMeScenario,
  meDelayMs: 300,
}

/** 화면이 보낸 요청 기록(메서드·경로만, 본문·토큰은 남기지 않는다). */
const requestLog: string[] = []

/** 개발 서버 브라우저 콘솔에서 상태를 바꾸는 손잡이(개발 전용). */
export function setMockScenario(next: {
  service?: MockServiceScenario
  notices?: MockNoticeScenario
  me?: MockMeScenario
  finance?: MockFinanceScenario
  transactions?: MockTransactionScenario
  imports?: MockImportScenario
  importHistory?: MockImportHistoryScenario
  analysis?: MockAnalysisScenario
  spending?: MockSpendingScenario
  account?: MockAccountScenario
  alerts?: MockAlertScenario
  admin?: MockAdminScenario
}): void {
  if (next.service) setMockMaintenance(next.service)
  if (next.alerts) setMockAlertScenario(next.alerts)
  if (next.admin) setMockAdminScenario(next.admin)
  if (next.notices) mockState.notices = next.notices
  if (next.me) mockState.me = next.me
  if (next.finance) setMockFinanceScenario(next.finance)
  if (next.transactions) setMockTransactionScenario(next.transactions)
  if (next.imports) setMockImportScenario(next.imports)
  if (next.importHistory) setMockImportHistoryScenario(next.importHistory)
  if (next.analysis) setMockAnalysisScenario(next.analysis)
  if (next.account) setMockAccountScenario(next.account)
  if (next.spending) setMockSpendingScenario(next.spending)
}

export function setMockMaintenance(mode: MockServiceScenario): void {
  mockState.maintenance = mode
  const on = mode === 'ON' || mode === 'ON_WITH_END'
  setMockServiceMode({
    enabled: on,
    message: on ? '개발용 점검 안내 문구입니다.\n점검 중에는 거래 등록과 분석 조회를 이용할 수 없습니다.' : null,
    expectedEndAt: mode === 'ON_WITH_END' ? '2026-12-18T23:30:00+09:00' : null,
  })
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

/** 서버처럼 저장할 사진(256×256 JPEG)을 만든다. 화면의 미리보기와 같은 규칙을 쓰므로 실제 서버 결과의 근거로 쓰지 않는다. */
async function storedPhoto(file: Blob): Promise<Blob | null> {
  try {
    const checked = await checkPhoto(file)
    if (!checked.ok) return null
    const canvas = document.createElement('canvas')
    await drawStoredPreview(checked.upright, canvas)
    return await new Promise((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.85))
  } catch {
    return null
  }
}

const adapter: AxiosAdapter = async (config) => {
  const url = config.url ?? ''
  requestLog.push(`${(config.method ?? 'get').toUpperCase()} ${url}`)
  const auth = String(config.headers?.Authorization ?? '')
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : null

  let res: AxiosResponse
  const isNoticeApi = url === '/notices' || url.startsWith('/notices/') || url === '/maintenance'
  if (config.method === 'get' && isNoticeApi && mockState.notices === 'error') {
    await wait(200, config.signal)
    throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
  }
  if (config.method === 'get' && isNoticeApi) await wait(mockState.notices === 'slow' ? 2500 : 120, config.signal)

  const maintenanceOn = mockServiceMode.enabled
  const ifMatchRaw = (config.headers as { get?: (n: string) => unknown } | undefined)?.get?.('If-Match')
  const accountReply = await handleAccountMock(config.method ?? 'get', url, config.data, typeof ifMatchRaw === 'string' ? ifMatchRaw : undefined, token, maintenanceOn, storedPhoto)
  if (accountReply) {
    await wait(accountReply.delayMs, config.signal)
    if (accountReply.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    res = respond(config, accountReply.status, accountReply.data ?? '', accountReply.headers ?? {})
    if (res.status >= 400) throw new AxiosError(`mock ${res.status}`, undefined, config, {}, res)
    return res
  }

  const financeAccount = mockAccountByToken(token)
  const financeReply = handleFinanceMock(
    config.method ?? 'get',
    url,
    config.data,
    { 'If-Match': typeof ifMatchRaw === 'string' ? ifMatchRaw : undefined },
    financeAccount ? token : null,
    financeAccount ? financeAccount.emailVerified : null,
    maintenanceOn,
  )
  if (financeReply) {
    await wait(financeReply.delayMs, config.signal)
    if (financeReply.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    res = respond(config, financeReply.status, financeReply.data ?? '', financeReply.headers ?? {})
    if (res.status >= 400) throw new AxiosError(`mock ${res.status}`, undefined, config, {}, res)
    return res
  }

  const analysisArgs = [config.method ?? 'get', url, financeAccount ? token : null, financeAccount ? financeAccount.emailVerified : null, maintenanceOn] as const
  const analysisReply = handleAnalysisMock(...analysisArgs) ?? handleOutlookMock(...analysisArgs, config.data)
  if (analysisReply) {
    await wait(analysisReply.delayMs, config.signal)
    if (analysisReply.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    res = respond(config, analysisReply.status, analysisReply.data ?? '', analysisReply.headers ?? {})
    if (res.status >= 400) throw new AxiosError(`mock ${res.status}`, undefined, config, {}, res)
    return res
  }

  const idemRaw = (config.headers as { get?: (n: string) => unknown } | undefined)?.get?.('Idempotency-Key')
  const importReply = handleImportMock(
    config.method ?? 'get',
    url,
    config.data,
    typeof idemRaw === 'string' ? idemRaw : undefined,
    financeAccount ? token : null,
    financeAccount ? financeAccount.emailVerified : null,
    maintenanceOn,
    (config.params ?? {}) as Record<string, unknown>,
  )
  if (importReply) {
    if (importReply.upload) {
      const { total, stepMs } = importReply.upload
      for (let i = 1; i <= 10; i++) {
        await wait(stepMs, config.signal)
        config.onUploadProgress?.({ loaded: Math.round((total * i) / 10), total, bytes: Math.round(total / 10), lengthComputable: true })
      }
    }
    await wait(importReply.delayMs, config.signal)
    if (importReply.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    res = respond(config, importReply.status, importReply.data ?? '', importReply.headers ?? {})
    if (res.status >= 400) throw new AxiosError(`mock ${res.status}`, undefined, config, {}, res)
    return res
  }

  const txReply =
    handleAdminMock(config.method ?? 'get', url, config.data, (config.params ?? {}) as Record<string, unknown>, typeof ifMatchRaw === 'string' ? ifMatchRaw : undefined, token) ??
    handleAlertMock(
      config.method ?? 'get',
      url,
      (config.params ?? {}) as Record<string, unknown>,
      financeAccount ? token : null,
      financeAccount ? financeAccount.emailVerified : null,
      maintenanceOn,
    ) ??
    handleTransactionWriteMock(
      config.method ?? 'get',
      url,
      config.data,
      { ifMatch: typeof ifMatchRaw === 'string' ? ifMatchRaw : undefined, idempotencyKey: typeof idemRaw === 'string' ? idemRaw : undefined },
      financeAccount ? token : null,
      financeAccount ? financeAccount.emailVerified : null,
      maintenanceOn,
    ) ??
    handleSpendingMock(
      config.method ?? 'get',
      url,
      (config.params ?? {}) as Record<string, unknown>,
      financeAccount ? token : null,
      financeAccount ? financeAccount.emailVerified : null,
      maintenanceOn,
    ) ??
    handleTransactionMock(
      config.method ?? 'get',
      url,
      (config.params ?? {}) as Record<string, unknown>,
      financeAccount ? token : null,
      financeAccount ? financeAccount.emailVerified : null,
      maintenanceOn,
    )
  if (txReply) {
    await wait(txReply.delayMs, config.signal)
    if (txReply.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    res = respond(config, txReply.status, txReply.data ?? '', txReply.headers ?? {})
    if (res.status >= 400) throw new AxiosError(`mock ${res.status}`, undefined, config, {}, res)
    return res
  }

  const authReply = handleAuthMock(config.method ?? 'get', url, config.data, token, maintenanceOn)
  if (authReply) {
    await wait(350, config.signal)
    if (authReply.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    res = respond(config, authReply.status, authReply.status === 204 ? '' : (authReply.data ?? ''), authReply.headers ?? {})
  } else if (config.method === 'get' && url === '/service-status') {
    await wait(50, config.signal)
    if (mockState.maintenance === 'NETWORK_ERROR') throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    res = respond(config, 200, {
      mode: mockServiceMode.enabled ? 'ON' : mockState.maintenance === 'UNKNOWN' ? 'UNKNOWN' : 'OFF',
      message: mockServiceMode.enabled ? mockServiceMode.message : null,
      expectedEndAt: mockServiceMode.enabled ? mockServiceMode.expectedEndAt : null,
      checkedAt: new Date().toISOString(),
    } satisfies ServiceStatusResponse)
  } else if (config.method === 'get' && url === '/notices') {
    const empty = mockState.notices === 'empty'
    const params = (config.params ?? {}) as { limit?: number; cursor?: string }
    const limit = Math.min(100, Math.max(1, Number(params.limit ?? 50)))
    const offset = params.cursor ? Number(params.cursor.replace('mock-', '')) : 0
    const all = empty ? [] : MOCK_ITEMS
    const slice = all.slice(offset, offset + limit)
    const end = offset + slice.length
    res = respond(config, 200, {
      pinned: params.cursor || empty ? [] : MOCK_PINNED,
      items: slice,
      nextCursor: end < all.length ? `mock-${end}` : null,
      hasNext: end < all.length,
    } satisfies NoticePage)
  } else if (config.method === 'get' && /^\/notices\/\d+$/.test(url)) {
    const id = Number(url.slice('/notices/'.length))
    const found = mockState.notices === 'empty' ? undefined : [...MOCK_PINNED, ...MOCK_ITEMS].find((n) => n.id === id)
    res = found ? respond(config, 200, found) : respond(config, 404, errorBody('RESOURCE_NOT_FOUND', '공지사항을 찾을 수 없습니다.'))
  } else if (config.method === 'get' && url === '/maintenance') {
    res = respond(config, 200, mockState.notices === 'empty' ? { current: [], upcoming: [] } : MOCK_MAINTENANCE)
  } else if (config.method === 'get' && url === '/me') {
    await wait(mockState.meDelayMs, config.signal)
    if (mockState.me === 'network') throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    const account = mockAccountByToken(token)
    if (account && mockState.me !== 'normal') {
      res =
        mockState.me === 'limit'
          ? respond(config, 429, errorBody('TOO_MANY_REQUESTS', '요청이 많아 잠시 처리할 수 없습니다. 잠시 후 다시 시도해 주세요.'), { 'retry-after': '8' })
          : respond(config, 500, errorBody('INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'))
      throw new AxiosError(`mock ${res.status}`, undefined, config, {}, res)
    }
    const reply = mockMe(token)
    res = respond(config, reply.status, reply.data, reply.headers)
  } else {
    await wait(50, config.signal)
    res = respond(config, 404, errorBody('RESOURCE_NOT_FOUND', '개발용 Mock에 없는 요청입니다.'))
  }
  if (res.status >= 400) {
    throw new AxiosError(`mock ${res.status}`, undefined, config, {}, res)
  }
  return res
}

declare global {
  interface Window {
    __FINSCOPE_DEV_MOCK__?: { setMockScenario: typeof setMockScenario; setMockPhoto: typeof setMockPhoto; requests: string[] }
  }
}

export function installDevMocks(): void {
  http.defaults.adapter = adapter
  document.documentElement.dataset.devMock = 'on'
  window.__FINSCOPE_DEV_MOCK__ = { setMockScenario, setMockPhoto, requests: requestLog }
}
