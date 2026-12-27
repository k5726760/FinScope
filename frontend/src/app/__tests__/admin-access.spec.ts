// 관리자 화면 접근: 일반 회원은 화면과 요청 모두 막고, 관리자는 점검 중에도 들어간다. 미인증 회원의 알림은 요청하지 않는다.
import { afterEach, describe, expect, it } from 'vitest'
import { bootApp, cleanUp, okMe, protectedCalls, q, until, type Reply } from './bootApp'

const TIMEOUT = 20000
const server = (me: Reply, extra: Record<string, Reply> = {}) => ({ url }: { url: string }) => (url === '/me' ? me : extra[url])
const ON: Reply = { status: 200, data: { mode: 'ON', message: null, expectedEndAt: null, checkedAt: '2026-12-26T10:00:00+09:00' } }
const adminCalls = (calls: string[]) => calls.filter((c) => c.includes(' /admin/'))
afterEach(cleanUp)

describe('관리자 화면 접근', () => {
  it.each(['/admin', '/admin/members', '/admin/notices/3', '/admin/service-mode'])('일반 회원이 %s를 직접 열면 관리자 요청 없이 홈으로 간다', async (path) => {
    const { calls } = await bootApp(path, server(okMe()))
    await until(() => expect(window.location.pathname).toBe('/home'))
    expect(adminCalls(calls)).toEqual([])
    expect(q('.sidebar').textContent).not.toContain('관리자')
  }, TIMEOUT)

  it('관리자는 점검 중에도 들어가며 현재 점검 상태를 본다. 알림은 요청하지 않는다', async () => {
    const { calls } = await bootApp('/admin/audit-logs', server(okMe({ role: 'ROLE_ADMIN' }), { '/service-status': ON, '/admin/audit-logs': { status: 200, data: { items: [], nextCursor: null, hasNext: false } } }))
    await until(() => expect(q('#main').textContent).toContain('관리 기록이 없습니다.'))
    expect(q('#main').textContent).toContain('서비스 점검 중입니다.')
    expect(calls).not.toContain('GET /me/alerts')
  }, TIMEOUT)

  it('미인증 회원의 마이페이지에서는 알림을 요청하지 않는다', async () => {
    const { calls } = await bootApp('/mypage', server(okMe({ emailVerified: false })))
    await until(() => expect(q('#main').textContent).toContain('회원 번호'))
    expect(protectedCalls(calls)).toEqual([])
  }, TIMEOUT)
})
