// 알림·관리자 API 모듈: 경로·If-Match·본문과 응답 계약 검사. 계약과 다른 응답은 성공으로 처리하지 않는다.
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/api/http', () => ({ request: vi.fn<typeof import('@/api/http').request>() }))
import { ApiContractError } from '@/api/contract'
import * as admin from '@/api/endpoints/admin'
import { fetchAlertPage, hasUnreadAlert, markAlertRead } from '@/api/endpoints/alerts'
import { request } from '@/api/http'
import { maintenanceWindow, notice, serviceMode } from '@/features/admin/__tests__/support'

const req = vi.mocked(request)
const reply = (data: unknown, status = 200, headers: Record<string, string> = { etag: '"2"' }) => req.mockResolvedValue({ data, status, headers } as never)
const page = (...items: unknown[]) => ({ items, nextCursor: null, hasNext: false })
const ALERT = { id: 1, alertType: 'ANOMALY_DETECTED', alertDate: '2026-12-17', isRead: false, createdAt: '2026-12-17T10:00:00+09:00', transactionId: 7, transactionState: 'ACTIVE', payload: { amount: 1000, anomalyScore: '3.120', category: 'Restaurants' }, message: '서버 문장' }

beforeEach(() => void req.mockReset())

describe('알림', () => {
  it('목록·읽지 않음·커서 조건을 보내고, 서버 문장은 받지 않는다', async () => {
    reply(page(ALERT))
    const got = await fetchAlertPage(true, 'c1')
    expect(req.mock.calls[0]).toEqual(['GET', '/me/alerts', { params: { limit: 20, unreadOnly: true, cursor: 'c1' }, signal: undefined }])
    expect(got.items[0]).not.toHaveProperty('message')
    await expect(hasUnreadAlert()).resolves.toBe(true)
    expect(req.mock.calls[1]![2]!.params).toEqual({ limit: 1, unreadOnly: true })
  })

  it.each([
    ['모르는 종류', { alertType: 'OTHER' }],
    ['모르는 거래 상태', { transactionState: 'GONE' }],
    ['금액이 문자열', { payload: { amount: '1000', anomalyScore: null, category: null } }],
    ['예산 알림에 거래가 연결됨', { alertType: 'DAILY_BUDGET_EXCEEDED', payload: { spent: 1, budget: 1, over: 0, budgetBasis: 'CONFIRMED' } }],
  ])('%s이면 계약 위반', async (_n, over) => {
    reply(page({ ...ALERT, ...over }))
    await expect(fetchAlertPage(false, null)).rejects.toBeInstanceOf(ApiContractError)
  })

  it('다음 쪽이 있다면서 커서가 없으면 계약 위반', async () => {
    reply({ items: [], nextCursor: null, hasNext: true })
    await expect(fetchAlertPage(false, null)).rejects.toBeInstanceOf(ApiContractError)
  })

  it('읽음 처리는 204만 성공', async () => {
    reply('', 204)
    await markAlertRead(3)
    expect(req).toHaveBeenCalledWith('PATCH', '/me/alerts/3/read')
    reply({}, 200)
    await expect(markAlertRead(3)).rejects.toBeInstanceOf(ApiContractError)
  })
})

describe('관리자', () => {
  it('권한 부여와 회수는 응답의 대상과 역할을 확인한다', async () => {
    reply({ userId: 5, role: 'ROLE_USER', changed: true })
    await expect(admin.revokeAdmin(5)).resolves.toBe(true)
    expect(req).toHaveBeenCalledWith('PUT', '/admin/users/5/role', { data: { role: 'ROLE_USER' } })
    reply({ userId: 6, role: 'ROLE_USER', changed: true })
    await expect(admin.revokeAdmin(5)).rejects.toBeInstanceOf(ApiContractError)
    await expect(admin.revokeAdmin(0)).rejects.toBeInstanceOf(ApiContractError)
    reply({ userId: 5, role: 'ROLE_ADMIN', changed: false })
    await expect(admin.grantAdmin(5)).resolves.toBe(false)
    expect(req).toHaveBeenLastCalledWith('PUT', '/admin/users/5/role', { data: { role: 'ROLE_ADMIN' } })
    reply({ userId: 5, role: 'ROLE_USER', changed: true })
    await expect(admin.grantAdmin(5)).rejects.toBeInstanceOf(ApiContractError)
    await expect(admin.grantAdmin(-1)).rejects.toBeInstanceOf(ApiContractError)
  })

  it('회원 확인은 네 값만 받고, 다른 회원이나 계약과 다른 응답은 쓰지 않는다', async () => {
    const user = { userId: 5, email: 'a@example.test', role: 'ROLE_USER', emailVerified: true }
    reply({ ...user, nickname: '쓰지 않음' })
    await expect(admin.fetchAdminUser(5)).resolves.toEqual(user)
    expect(req).toHaveBeenCalledWith('GET', '/admin/users/5', { signal: undefined })
    for (const bad of [{ ...user, userId: 6 }, { ...user, role: 'OWNER' }, { ...user, emailVerified: null }, { ...user, email: null }]) {
      reply(bad)
      await expect(admin.fetchAdminUser(5)).rejects.toBeInstanceOf(ApiContractError)
    }
    await expect(admin.fetchAdminUser(0)).rejects.toBeInstanceOf(ApiContractError)
  })

  it.each<[string, () => Promise<unknown>, unknown, number, string, string]>([
    ['공지 수정', () => admin.updateNotice(5, {} as never, '"1"'), notice(), 200, 'PUT', '/admin/notices/5'],
    ['공지 게시', () => admin.setNoticePublished(5, true, '"1"'), notice(), 200, 'POST', '/admin/notices/5/publish'],
    ['공지 게시 취소', () => admin.setNoticePublished(5, false, '"1"'), notice(), 200, 'POST', '/admin/notices/5/unpublish'],
    ['공지 삭제', () => admin.deleteNotice(5, '"1"'), '', 204, 'DELETE', '/admin/notices/5'],
    ['점검 일정 수정', () => admin.updateMaintenanceWindow(7, {} as never, '"1"'), maintenanceWindow(), 200, 'PUT', '/admin/maintenance-windows/7'],
    ['점검 일정 취소', () => admin.cancelMaintenanceWindow(7, '"1"'), maintenanceWindow(), 200, 'POST', '/admin/maintenance-windows/7/cancel'],
    ['서비스 점검', () => admin.updateServiceMode({ enabled: false, message: null, expectedEndAt: null }, '"1"'), serviceMode(), 200, 'PUT', '/admin/service-mode'],
  ])('%s: If-Match를 그대로 보낸다', async (_n, call, data, status, method, url) => {
    reply(data, status)
    await call()
    expect(req.mock.calls[0]!.slice(0, 2)).toEqual([method, url])
    expect(req.mock.calls[0]![2]!.headers).toEqual({ 'If-Match': '"1"' })
  })

  it('ETag가 없거나 상태 코드·값이 다르면 계약 위반', async () => {
    reply(notice(), 200, {})
    await expect(admin.fetchAdminNotice(5)).rejects.toBeInstanceOf(ApiContractError)
    reply(notice(), 200)
    await expect(admin.createNotice({} as never)).rejects.toBeInstanceOf(ApiContractError)
    reply(notice({ status: 'HIDDEN' as never }))
    await expect(admin.fetchAdminNotice(5)).rejects.toBeInstanceOf(ApiContractError)
    reply(serviceMode({ enabled: false }))
    await expect(admin.updateServiceMode({ enabled: true, message: null, expectedEndAt: null }, '"1"')).rejects.toBeInstanceOf(ApiContractError)
  })

  it('운영 현황은 상태별 건수가 모두 있어야 한다', async () => {
    const ok = { userCount: 3, deadCount: 0, serviceMode: 'OFF', outboxStatusCounts: { PENDING: 1, PROCESSING: 0, PUBLISHED: 2, DEAD: 0 }, importStatusCounts: { PENDING: 0, PROCESSING: 0, COMPLETED: 1, FAILED: 0 } }
    reply(ok)
    await expect(admin.fetchOpsSummary()).resolves.toEqual(ok)
    reply({ ...ok, outboxStatusCounts: { PENDING: 1 } })
    await expect(admin.fetchOpsSummary()).rejects.toBeInstanceOf(ApiContractError)
  })
})
