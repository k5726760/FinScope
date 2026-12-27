// 관리자 API (API §9.3·§9.4). 권한은 서버가 요청마다 확인한다. 이메일·공지 내용을 로그에 남기지 않는다.
// 쓰기 요청은 자동으로 다시 보내지 않는다. 계약과 다른 성공 응답은 성공으로 처리하지 않는다(ApiContractError).
import { ApiContractError, isNullable, isNullableString, isOneOf, isRecord, isSafeInt, isTimestamp } from '../contract'
import { request, type HttpResult } from '../http'
import type { AdminMaintenanceWindow, AdminMember, AdminNotice, AdminUser, AuditLog, CursorPage, MaintenanceWindowBody, NoticeBody, OpsSummary, ServiceModeBody, ServiceModeState } from '../types'
import { parseCursorPage } from './alerts'

export const ADMIN_PAGE_SIZE = 20

export interface Versioned<T> {
  item: T
  /** 서버 원문(따옴표 포함). If-Match로 그대로 보낸다 */
  etag: string
}

function versioned<T>(res: HttpResult<unknown>, status: number, parse: (v: unknown) => T | null, what: string): Versioned<T> {
  const item = res.status === status ? parse(res.data) : null
  const etag = res.headers['etag']
  if (item === null || !etag) throw new ApiContractError(what)
  return { item, etag }
}

function itemPath(base: string, id: number): string {
  if (!isSafeInt(id) || id <= 0) throw new ApiContractError('admin id')
  return `${base}/${id}`
}

const pageParams = (cursor: string | null) => ({ limit: ADMIN_PAGE_SIZE, ...(cursor ? { cursor } : {}) })

// ── 관리자 권한·운영 현황·관리 기록 ──

function parseMember(v: unknown): AdminMember | null {
  if (!isRecord(v) || !isSafeInt(v.userId) || typeof v.email !== 'string' || !isNullableString(v.nickname) || !isNullable(v.grantedAt, isTimestamp)) return null
  return { userId: v.userId, email: v.email, nickname: v.nickname, grantedAt: v.grantedAt }
}

export async function fetchAdmins(signal?: AbortSignal): Promise<AdminMember[]> {
  const { data } = await request<unknown>('GET', '/admin/admins', { signal })
  if (!isRecord(data) || !Array.isArray(data.items)) throw new ApiContractError('admins')
  return data.items.map((raw) => {
    const m = parseMember(raw)
    if (!m) throw new ApiContractError('admins')
    return m
  })
}

/** 권한을 부여하기 전에 대상을 확인한다. 다른 회원의 응답이면 쓰지 않는다. */
export async function fetchAdminUser(userId: number, signal?: AbortSignal): Promise<AdminUser> {
  const { data: d } = await request<unknown>('GET', itemPath('/admin/users', userId), { signal })
  if (!isRecord(d) || d.userId !== userId || typeof d.email !== 'string' || !isOneOf(d.role, ['ROLE_ADMIN', 'ROLE_USER'] as const) || typeof d.emailVerified !== 'boolean') throw new ApiContractError('admin user')
  return { userId, email: d.email, role: d.role, emailVerified: d.emailVerified }
}

/** 관리자 권한 부여·회수. 반환값: 실제로 바뀌었는지(이미 그 권한이면 false). */
export const grantAdmin = (userId: number): Promise<boolean> => changeRole(userId, 'ROLE_ADMIN')
export const revokeAdmin = (userId: number): Promise<boolean> => changeRole(userId, 'ROLE_USER')

async function changeRole(userId: number, role: AdminUser['role']): Promise<boolean> {
  const res = await request<unknown>('PUT', `${itemPath('/admin/users', userId)}/role`, { data: { role } })
  const d = res.data
  if (res.status !== 200 || !isRecord(d) || d.userId !== userId || d.role !== role || typeof d.changed !== 'boolean') throw new ApiContractError('role')
  return d.changed
}

function parseAuditLog(v: unknown): AuditLog | null {
  if (!isRecord(v) || !isSafeInt(v.id) || !isNullable(v.actorUserId, isSafeInt) || typeof v.action !== 'string' || typeof v.targetType !== 'string') return null
  if (!isNullable(v.targetId, isSafeInt) || !isNullable(v.detail, isRecord) || !isTimestamp(v.createdAt)) return null
  return { id: v.id, actorUserId: v.actorUserId, action: v.action, targetType: v.targetType, targetId: v.targetId, detail: v.detail, createdAt: v.createdAt }
}

export async function fetchAuditLogs(cursor: string | null, signal?: AbortSignal): Promise<CursorPage<AuditLog>> {
  return parseCursorPage((await request<unknown>('GET', '/admin/audit-logs', { params: pageParams(cursor), signal })).data, parseAuditLog, 'audit logs')
}

function counts<K extends string>(v: unknown, keys: readonly K[]): Record<K, number> | null {
  if (!isRecord(v)) return null
  const out = {} as Record<K, number>
  for (const k of keys) {
    const n = v[k]
    if (!isSafeInt(n) || n < 0) return null
    out[k] = n
  }
  return out
}

export async function fetchOpsSummary(signal?: AbortSignal): Promise<OpsSummary> {
  const { data: d } = await request<unknown>('GET', '/admin/ops/summary', { signal })
  if (!isRecord(d) || !isSafeInt(d.userCount) || !isSafeInt(d.deadCount) || !isOneOf(d.serviceMode, ['ON', 'OFF', 'UNKNOWN'] as const)) throw new ApiContractError('ops summary')
  const outbox = counts(d.outboxStatusCounts, ['PENDING', 'PROCESSING', 'PUBLISHED', 'DEAD'] as const)
  const imports = counts(d.importStatusCounts, ['PENDING', 'PROCESSING', 'COMPLETED', 'FAILED'] as const)
  if (!outbox || !imports) throw new ApiContractError('ops summary')
  return { userCount: d.userCount, outboxStatusCounts: outbox, deadCount: d.deadCount, importStatusCounts: imports, serviceMode: d.serviceMode }
}

// ── 공지 ──

const NOTICES = '/admin/notices'

function parseNotice(v: unknown): AdminNotice | null {
  if (!isRecord(v) || !isSafeInt(v.id) || typeof v.title !== 'string' || typeof v.body !== 'string' || typeof v.pinned !== 'boolean' || !isSafeInt(v.version)) return null
  if (!isOneOf(v.status, ['DRAFT', 'PUBLISHED'] as const) || !isTimestamp(v.createdAt) || !isTimestamp(v.updatedAt)) return null
  if (!isNullable(v.publishedAt, isTimestamp) || !isNullable(v.publishStartsAt, isTimestamp) || !isNullable(v.publishEndsAt, isTimestamp)) return null
  return {
    id: v.id,
    title: v.title,
    body: v.body,
    status: v.status,
    pinned: v.pinned,
    publishedAt: v.publishedAt,
    publishStartsAt: v.publishStartsAt,
    publishEndsAt: v.publishEndsAt,
    createdAt: v.createdAt,
    updatedAt: v.updatedAt,
    version: v.version,
  }
}

export async function fetchAdminNotices(cursor: string | null, signal?: AbortSignal): Promise<CursorPage<AdminNotice>> {
  return parseCursorPage((await request<unknown>('GET', NOTICES, { params: pageParams(cursor), signal })).data, parseNotice, 'admin notices')
}

export async function fetchAdminNotice(id: number, signal?: AbortSignal): Promise<Versioned<AdminNotice>> {
  return versioned(await request<unknown>('GET', itemPath(NOTICES, id), { signal }), 200, parseNotice, 'admin notice')
}

export async function createNotice(body: NoticeBody): Promise<Versioned<AdminNotice>> {
  return versioned(await request<unknown>('POST', NOTICES, { data: body }), 201, parseNotice, 'notice create')
}

export async function updateNotice(id: number, body: NoticeBody, etag: string): Promise<Versioned<AdminNotice>> {
  return versioned(await request<unknown>('PUT', itemPath(NOTICES, id), { data: body, headers: { 'If-Match': etag } }), 200, parseNotice, 'notice update')
}

export async function setNoticePublished(id: number, publish: boolean, etag: string): Promise<Versioned<AdminNotice>> {
  const url = `${itemPath(NOTICES, id)}/${publish ? 'publish' : 'unpublish'}`
  return versioned(await request<unknown>('POST', url, { headers: { 'If-Match': etag } }), 200, parseNotice, 'notice status')
}

export async function deleteNotice(id: number, etag: string): Promise<void> {
  const res = await request<unknown>('DELETE', itemPath(NOTICES, id), { headers: { 'If-Match': etag } })
  if (res.status !== 204) throw new ApiContractError('notice delete')
}

// ── 점검 일정(안내용)과 서비스 점검(실제 차단) ──

const WINDOWS = '/admin/maintenance-windows'

function parseWindow(v: unknown): AdminMaintenanceWindow | null {
  if (!isRecord(v) || !isSafeInt(v.id) || typeof v.title !== 'string' || typeof v.body !== 'string' || !isSafeInt(v.version)) return null
  if (!isOneOf(v.status, ['SCHEDULED', 'CANCELLED'] as const)) return null
  if (!isTimestamp(v.scheduledStartAt) || !isTimestamp(v.scheduledEndAt) || !isTimestamp(v.createdAt) || !isTimestamp(v.updatedAt)) return null
  return {
    id: v.id,
    title: v.title,
    body: v.body,
    scheduledStartAt: v.scheduledStartAt,
    scheduledEndAt: v.scheduledEndAt,
    status: v.status,
    createdAt: v.createdAt,
    updatedAt: v.updatedAt,
    version: v.version,
  }
}

export async function fetchMaintenanceWindows(cursor: string | null, signal?: AbortSignal): Promise<CursorPage<AdminMaintenanceWindow>> {
  return parseCursorPage((await request<unknown>('GET', WINDOWS, { params: pageParams(cursor), signal })).data, parseWindow, 'maintenance windows')
}

export async function fetchMaintenanceWindow(id: number, signal?: AbortSignal): Promise<Versioned<AdminMaintenanceWindow>> {
  return versioned(await request<unknown>('GET', itemPath(WINDOWS, id), { signal }), 200, parseWindow, 'maintenance window')
}

export async function createMaintenanceWindow(body: MaintenanceWindowBody): Promise<Versioned<AdminMaintenanceWindow>> {
  return versioned(await request<unknown>('POST', WINDOWS, { data: body }), 201, parseWindow, 'maintenance create')
}

export async function updateMaintenanceWindow(id: number, body: MaintenanceWindowBody, etag: string): Promise<Versioned<AdminMaintenanceWindow>> {
  return versioned(await request<unknown>('PUT', itemPath(WINDOWS, id), { data: body, headers: { 'If-Match': etag } }), 200, parseWindow, 'maintenance update')
}

export async function cancelMaintenanceWindow(id: number, etag: string): Promise<Versioned<AdminMaintenanceWindow>> {
  return versioned(await request<unknown>('POST', `${itemPath(WINDOWS, id)}/cancel`, { headers: { 'If-Match': etag } }), 200, parseWindow, 'maintenance cancel')
}

const SERVICE_MODE = '/admin/service-mode'

function parseServiceMode(v: unknown): ServiceModeState | null {
  if (!isRecord(v) || typeof v.enabled !== 'boolean' || !isNullableString(v.message) || !isNullable(v.expectedEndAt, isTimestamp) || !isTimestamp(v.updatedAt)) return null
  return { enabled: v.enabled, message: v.message, expectedEndAt: v.expectedEndAt, updatedAt: v.updatedAt }
}

export async function fetchServiceMode(signal?: AbortSignal): Promise<Versioned<ServiceModeState>> {
  return versioned(await request<unknown>('GET', SERVICE_MODE, { signal }), 200, parseServiceMode, 'service mode')
}

/** 전체 교체. 응답의 enabled가 요청과 다르면 성공으로 보지 않는다. */
export async function updateServiceMode(body: ServiceModeBody, etag: string): Promise<Versioned<ServiceModeState>> {
  const next = versioned(await request<unknown>('PUT', SERVICE_MODE, { data: body, headers: { 'If-Match': etag } }), 200, parseServiceMode, 'service mode')
  if (next.item.enabled !== body.enabled) throw new ApiContractError('service mode')
  return next
}
