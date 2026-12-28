// 개발 전용 관리자 Mock(FINSCOPE_DEV_MOCK, API §9.3·§9.4). 운영 빌드에 포함되지 않는다. 실제 연동 검증이 아니다.
// 회원 확인: 9040 정상, 9041 미인증, 9042 긴 이메일, 9043 확인한 뒤 탈퇴(부여하면 404), 그 밖의 번호는 없는 회원.
import type { AdminMaintenanceWindow, AdminMember, AdminNotice, AdminUser, AuditLog, ServiceModeBody } from '@/api/types'
import { mockAccountByToken, revokeMockTokens } from './authMocks'
import type { TxMockReply } from './transactionMocks'

/**
 * 조회: empty·error·slow·dead(최종 실패 있음)·lookupLimit(회원 확인 429). 쓰기(한 번만 적용): conflict(다른 관리자가 먼저 수정), lost(저장됐지만 응답을 못 받음),
 * network(저장 안 됨), pinLimit(고정 5개 초과), forbidden(권한 회수됨), busy(503 처리 지연)
 */
export type MockAdminScenario = 'normal' | 'empty' | 'error' | 'slow' | 'dead' | 'lookupLimit' | 'oneAdmin' | 'conflict' | 'lost' | 'network' | 'pinLimit' | 'forbidden' | 'busy'
const ONE_SHOT = new Set<MockAdminScenario>(['conflict', 'lost', 'network', 'pinLimit', 'forbidden', 'busy'])
let scenario: MockAdminScenario = 'normal'

export function setMockAdminScenario(next: MockAdminScenario): void {
  scenario = next
}

const now = () => new Date().toISOString()

const members: AdminMember[] = [
  { userId: 9003, email: 'admin@example.test', nickname: '관리자', grantedAt: null },
  { userId: 9021, email: 'operation-manager.with-a-very-long-address@subdomain.example.test', nickname: null, grantedAt: '2026-12-02T09:20:00+09:00' },
  { userId: 9035, email: 'notice@example.test', nickname: '공지담당', grantedAt: '2026-12-10T14:05:00+09:00' },
]

const others: AdminUser[] = [
  { userId: 9040, email: 'new-manager@example.test', role: 'ROLE_USER', emailVerified: true },
  { userId: 9041, email: 'unverified@example.test', role: 'ROLE_USER', emailVerified: false },
  { userId: 9042, email: 'customer-support.manager.with-a-very-long-address@operations.subdomain.example.test', role: 'ROLE_USER', emailVerified: true },
  { userId: 9043, email: 'leaving@example.test', role: 'ROLE_USER', emailVerified: true },
]

function mockUser(userId: number): AdminUser | null {
  const m = members.find((x) => x.userId === userId)
  return m ? { userId, email: m.email, role: 'ROLE_ADMIN', emailVerified: true } : (others.find((x) => x.userId === userId) ?? null)
}

const BODY = '거래 내역을 CSV 파일로 등록할 수 있습니다.\n업로드하기 전에 지원하는 CSV 형식과 필수 항목을 확인해 주세요.'
const notices: AdminNotice[] = Array.from({ length: 24 }, (_, k) => {
  const id = 124 - k
  const published = k !== 0 && k !== 5
  const day = String(24 - k).padStart(2, '0')
  const at = `2026-12-${day === '00' ? '01' : day}T10:00:00+09:00`
  return {
    id,
    title:
      k === 1
        ? '아주 긴 공지 제목이 목록과 수정 화면에서 어떻게 줄바꿈되고 정렬되는지 확인하기 위해 백 글자에 가깝게 작성한 개발용 공지사항 제목입니다. 문장부호와 숫자 2026도 함께 확인합니다.'
        : k === 0
          ? '연말 고객센터 운영 안내'
          : `개발용 공지 ${24 - k}`,
    body: BODY,
    status: published ? 'PUBLISHED' : 'DRAFT',
    pinned: k === 2,
    publishedAt: published ? at : null,
    publishStartsAt: k === 3 ? '2026-12-28T09:00:00+09:00' : null,
    publishEndsAt: k === 3 ? '2027-01-04T18:00:00+09:00' : null,
    createdAt: at,
    updatedAt: at,
    version: 1,
  }
})

const windows: AdminMaintenanceWindow[] = [
  { id: 12, title: '데이터베이스 정기 점검', body: '점검 중에는 거래 등록과 분석 조회를 이용할 수 없습니다.', scheduledStartAt: '2027-01-06T02:00:00+09:00', scheduledEndAt: '2027-01-06T04:00:00+09:00', status: 'SCHEDULED', createdAt: '2026-12-20T11:00:00+09:00', updatedAt: '2026-12-20T11:00:00+09:00', version: 1 },
  { id: 11, title: '서버 이전 작업', body: '서버 이전 작업이 예정되어 있습니다.', scheduledStartAt: '2026-12-24T01:00:00+09:00', scheduledEndAt: '2026-12-24T03:00:00+09:00', status: 'CANCELLED', createdAt: '2026-12-18T11:00:00+09:00', updatedAt: '2026-12-22T16:30:00+09:00', version: 2 },
]

const audits: AuditLog[] = [
  { id: 58, actorUserId: 9003, action: 'NOTICE_UPDATE', targetType: 'NOTICE', targetId: 122, detail: { source: 'API', requestId: 'dev', changedFields: ['title', 'body', 'publishEndsAt'], fromPinned: false, toPinned: false, version: 2 }, createdAt: '2026-12-24T15:12:00+09:00' },
  { id: 57, actorUserId: 9003, action: 'SERVICE_MODE_OFF', targetType: 'SERVICE_MODE', targetId: null, detail: { source: 'API', fromEnabled: true, toEnabled: false, changedFields: ['enabled'], version: 6 }, createdAt: '2026-12-23T04:02:00+09:00' },
  { id: 56, actorUserId: 9003, action: 'SERVICE_MODE_ON', targetType: 'SERVICE_MODE', targetId: null, detail: { source: 'API', fromEnabled: false, toEnabled: true, changedFields: ['enabled', 'message', 'expectedEndAt'], version: 5 }, createdAt: '2026-12-23T02:00:00+09:00' },
  { id: 55, actorUserId: null, action: 'ACCOUNT_WITHDRAWAL', targetType: 'USER', targetId: 9044, detail: { source: 'API', role: 'ROLE_USER' }, createdAt: '2026-12-22T19:40:00+09:00' },
  { id: 54, actorUserId: 9003, action: 'MAINTENANCE_WINDOW_CANCEL', targetType: 'MAINTENANCE_WINDOW', targetId: 11, detail: { source: 'API', changedFields: ['status'], status: 'CANCELLED', version: 2 }, createdAt: '2026-12-22T16:30:00+09:00' },
  { id: 53, actorUserId: 9003, action: 'NOTICE_PUBLISH', targetType: 'NOTICE', targetId: 122, detail: { source: 'API', fromStatus: 'DRAFT', toStatus: 'PUBLISHED', version: 2 }, createdAt: '2026-12-21T10:00:00+09:00' },
  { id: 52, actorUserId: 9003, action: 'ROLE_GRANT', targetType: 'USER', targetId: 9035, detail: { source: 'API', fromRole: 'ROLE_USER', toRole: 'ROLE_ADMIN' }, createdAt: '2026-12-10T14:05:00+09:00' },
  { id: 51, actorUserId: null, action: 'SERVICE_MODE_EMERGENCY_OFF', targetType: 'SERVICE_MODE', targetId: null, detail: { source: 'EMERGENCY_COMMAND', fromEnabled: true, toEnabled: false, changedFields: ['enabled'], version: 4 }, createdAt: '2026-12-05T03:10:00+09:00' },
  ...Array.from({ length: 18 }, (_, k): AuditLog => ({ id: 50 - k, actorUserId: 9003, action: 'NOTICE_CREATE', targetType: 'NOTICE', targetId: 118 - k, detail: { source: 'API', toStatus: 'DRAFT' }, createdAt: '2026-12-04T10:00:00+09:00' })),
  { id: 1, actorUserId: null, action: 'BOOTSTRAP_PROMOTE', targetType: 'USER', targetId: 9003, detail: { source: 'BOOTSTRAP', fromRole: 'ROLE_USER', toRole: 'ROLE_ADMIN' }, createdAt: '2026-12-01T09:00:00+09:00' },
]

/** 실제 차단 상태(service-status 응답과 점검 503이 함께 본다). */
export const mockServiceMode = { enabled: false, message: null as string | null, expectedEndAt: null as string | null, updatedAt: '2026-12-23T04:02:00+09:00', version: 6 }

export function setMockServiceMode(next: ServiceModeBody): void {
  Object.assign(mockServiceMode, next, { updatedAt: now(), version: mockServiceMode.version + 1 })
}

const reply = (status: number, data?: unknown, version?: number): TxMockReply => ({ status, data, headers: version === undefined ? undefined : { etag: `"${version}"` }, delayMs: scenario === 'slow' ? 2500 : 250 })
const err = (status: number, code: string, message: string, extra: Record<string, unknown> = {}, headers?: Record<string, string>): TxMockReply => ({
  status,
  data: { code, message, timestamp: now(), traceId: 'dev-mock', ...extra },
  headers,
  delayMs: 250,
})
const conflict = () => err(409, 'CONCURRENT_MODIFICATION', '최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.')

function page<T>(source: T[], params: Record<string, unknown>): TxMockReply {
  const all = scenario === 'empty' ? [] : source
  const offset = params.cursor ? Number(String(params.cursor).replace('mock-', '')) : 0
  const items = all.slice(offset, offset + Number(params.limit ?? 50))
  const end = offset + items.length
  return reply(200, { items, nextCursor: end < all.length ? `mock-${end}` : null, hasNext: end < all.length })
}

/** 시작·종료 순서만 서버처럼 확인한다. */
function endError(body: Record<string, unknown>, start: string, end: string, label: string): TxMockReply | null {
  const a = body[start]
  const b = body[end]
  if (typeof a !== 'string' || typeof b !== 'string' || Date.parse(b) > Date.parse(a)) return null
  return err(400, 'INVALID_REQUEST', '입력한 내용을 확인해 주세요.', { errors: [{ field: end, reason: 'must be after start', message: `${label} (초 단위로 비교합니다)` }] })
}

function handleWrite(m: string, url: string, body: Record<string, unknown>, ifMatch: string | undefined, token: string): TxMockReply | null {
  const role = /^\/admin\/users\/(\d+)\/role$/.exec(url)
  if (m === 'put' && role) {
    const userId = Number(role[1])
    if (body.role === 'ROLE_ADMIN') {
      const u = mockUser(userId)
      if (!u || userId === 9043) return err(404, 'RESOURCE_NOT_FOUND', '회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요.')
      if (!u.emailVerified) return err(400, 'TARGET_EMAIL_NOT_VERIFIED', '이메일 인증을 완료하지 않은 사용자에게는 관리자 권한을 부여할 수 없습니다.')
      if (u.role === 'ROLE_USER') members.unshift({ userId, email: u.email, nickname: null, grantedAt: now() })
      return reply(200, { userId, role: 'ROLE_ADMIN', changed: u.role === 'ROLE_USER' })
    }
    const i = members.findIndex((x) => x.userId === userId)
    if (i >= 0 && (members.length === 1 || scenario === 'oneAdmin')) return err(409, 'LAST_ADMIN_REQUIRED', '관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 다시 시도해 주세요.')
    if (i >= 0) members.splice(i, 1)
    if (mockAccountByToken(token)?.userId === userId) revokeMockTokens(token)
    return reply(200, { userId, role: 'ROLE_USER', changed: i >= 0 })
  }

  const n = /^\/admin\/notices(?:\/(\d+)(\/publish|\/unpublish)?)?$/.exec(url)
  if (n) {
    if (m === 'post' && !n[1]) {
      const bad = endError(body, 'publishStartsAt', 'publishEndsAt', '공개 종료 시각은 공개 시작 시각보다 뒤여야 합니다.')
      if (bad) return bad
      const item = { id: Math.max(0, ...notices.map((x) => x.id)) + 1, ...body, status: 'DRAFT', publishedAt: null, createdAt: now(), updatedAt: now(), version: 0 } as unknown as AdminNotice
      notices.unshift(item)
      return reply(201, item, item.version)
    }
    const item = notices.find((x) => x.id === Number(n[1]))
    if (!item) return err(404, 'RESOURCE_NOT_FOUND', '요청한 정보를 찾을 수 없습니다.')
    if (scenario === 'conflict') Object.assign(item, { title: `${item.title} (다른 관리자가 수정함)`, updatedAt: now(), version: item.version + 1 })
    if (ifMatch !== `"${item.version}"`) return conflict()
    if (scenario === 'pinLimit') return err(409, 'NOTICE_PIN_LIMIT_EXCEEDED', '고정 공지는 최대 5개까지 게시할 수 있습니다. 다른 공지의 고정을 먼저 해제해 주세요.')
    if (m === 'delete') {
      notices.splice(notices.indexOf(item), 1)
      return { status: 204, delayMs: 250 }
    }
    if (m === 'put') {
      const bad = endError(body, 'publishStartsAt', 'publishEndsAt', '공개 종료 시각은 공개 시작 시각보다 뒤여야 합니다.')
      if (bad) return bad
      Object.assign(item, body)
    } else {
      item.status = n[2] === '/publish' ? 'PUBLISHED' : 'DRAFT'
      if (item.status === 'PUBLISHED') item.publishedAt ??= now()
    }
    Object.assign(item, { updatedAt: now(), version: item.version + 1 })
    return reply(200, { ...item }, item.version)
  }

  const w = /^\/admin\/maintenance-windows(?:\/(\d+)(\/cancel)?)?$/.exec(url)
  if (w) {
    if (m === 'post' && !w[1]) {
      const bad = endError(body, 'scheduledStartAt', 'scheduledEndAt', '점검 종료 예정 시각은 시작 예정 시각보다 뒤여야 합니다.')
      if (bad) return bad
      const item = { id: Math.max(...windows.map((x) => x.id)) + 1, ...body, status: 'SCHEDULED', createdAt: now(), updatedAt: now(), version: 0 } as unknown as AdminMaintenanceWindow
      windows.unshift(item)
      return reply(201, item, item.version)
    }
    const item = windows.find((x) => x.id === Number(w[1]))
    if (!item) return err(404, 'RESOURCE_NOT_FOUND', '요청한 정보를 찾을 수 없습니다.')
    if (scenario === 'conflict') Object.assign(item, { title: `${item.title} (다른 관리자가 수정함)`, updatedAt: now(), version: item.version + 1 })
    if (ifMatch !== `"${item.version}"` || (m === 'put' && item.status === 'CANCELLED')) return conflict()
    if (m === 'put') {
      const bad = endError(body, 'scheduledStartAt', 'scheduledEndAt', '점검 종료 예정 시각은 시작 예정 시각보다 뒤여야 합니다.')
      if (bad) return bad
      Object.assign(item, body)
    } else item.status = 'CANCELLED'
    Object.assign(item, { updatedAt: now(), version: item.version + 1 })
    return reply(200, { ...item }, item.version)
  }

  if (m === 'put' && url === '/admin/service-mode') {
    if (scenario === 'conflict') setMockServiceMode({ ...mockServiceMode, message: '다른 관리자가 입력한 안내 문구입니다.' })
    if (ifMatch !== `"${mockServiceMode.version}"`) return conflict()
    setMockServiceMode(body as unknown as ServiceModeBody)
    return reply(200, modeView(), mockServiceMode.version)
  }
  return null
}

function modeView() {
  const { enabled, message, expectedEndAt, updatedAt } = mockServiceMode
  return { enabled, message, expectedEndAt, updatedAt }
}

export function handleAdminMock(method: string, url: string, data: unknown, params: Record<string, unknown>, ifMatch: string | undefined, token: string | null): TxMockReply | null {
  if (!url.startsWith('/admin/')) return null
  const m = method.toLowerCase()
  const account = mockAccountByToken(token)
  if (!token || !account) return err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
  if (account.role !== 'ROLE_ADMIN') return err(403, 'FORBIDDEN', '관리자 권한이 필요한 기능입니다.')

  if (m !== 'get') {
    const used = scenario
    if (used === 'network') {
      scenario = 'normal'
      return { status: 0, network: true, delayMs: 300 }
    }
    if (used === 'forbidden') {
      scenario = 'normal'
      return err(403, 'FORBIDDEN', '관리자 권한이 필요한 기능입니다.')
    }
    if (used === 'busy') {
      scenario = 'normal'
      return err(503, 'RESOURCE_BUSY', '다른 작업을 처리하고 있어 요청을 완료하지 못했습니다. 잠시 후 다시 시도해 주세요.', {}, { 'retry-after': '5' })
    }
    const body = typeof data === 'string' && data ? (JSON.parse(data) as Record<string, unknown>) : ((data ?? {}) as Record<string, unknown>)
    const result = handleWrite(m, url, body, ifMatch, token)
    if (ONE_SHOT.has(used)) scenario = 'normal'
    return used === 'lost' && result ? { status: 0, network: true, delayMs: 300 } : result
  }

  if (scenario === 'error') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
  if (url === '/admin/admins') return reply(200, { items: scenario === 'oneAdmin' ? members.slice(0, 1) : [...members] })
  const user = /^\/admin\/users\/(\d+)$/.exec(url)
  if (user) {
    if (scenario === 'lookupLimit') return err(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', {}, { 'retry-after': '840' })
    const u = mockUser(Number(user[1]))
    return u ? reply(200, u) : err(404, 'RESOURCE_NOT_FOUND', '회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요.')
  }
  if (url === '/admin/audit-logs') return page(audits, params)
  if (url === '/admin/ops/summary') {
    const dead = scenario === 'dead' ? 3 : 0
    return reply(200, {
      userCount: 1284,
      outboxStatusCounts: { PENDING: 4, PROCESSING: 1, PUBLISHED: 58_213, DEAD: dead },
      deadCount: dead,
      importStatusCounts: { PENDING: 0, PROCESSING: 1, COMPLETED: 932, FAILED: 17 },
      serviceMode: mockServiceMode.enabled ? 'ON' : 'OFF',
    })
  }
  if (url === '/admin/service-mode') return reply(200, modeView(), mockServiceMode.version)
  if (url === '/admin/notices') return page(notices, params)
  if (url === '/admin/maintenance-windows') return page(windows, params)
  const one = /^\/admin\/(notices|maintenance-windows)\/(\d+)$/.exec(url)
  const item = one ? (one[1] === 'notices' ? notices : windows).find((x) => x.id === Number(one[2])) : undefined
  return item ? reply(200, { ...item }, item.version) : err(404, 'RESOURCE_NOT_FOUND', one?.[1] === 'notices' ? '공지사항을 찾을 수 없습니다.' : '요청한 정보를 찾을 수 없습니다.')
}
