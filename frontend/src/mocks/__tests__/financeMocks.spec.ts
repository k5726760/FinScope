// 개발용 Mock이 실제 계약(201·200·ETag·If-Match·409·404)을 흉내 내는지(브라우저 Mock 확인의 전제). 실제 백엔드 검증이 아니다.
import { beforeEach, describe, expect, it } from 'vitest'
import { handleFinanceMock, seedFinanceMocks, setMockFinanceScenario } from '../financeMocks'

const URL = '/me/financial-profile'
const body = (over: Record<string, unknown> = {}) => ({
  currentBalance: 1000,
  balanceAsOf: '2026-01-10',
  payCycle: 'NONE',
  payAmount: 0,
  payday: null,
  payAnchorDate: null,
  targetSavings: null,
  workDays: null,
  expectedMonthlyIncome: null,
  ...over,
})
const call = (method: string, token: string, data?: unknown, ifMatch?: string) =>
  handleFinanceMock(method, URL, data === undefined ? undefined : JSON.stringify(data), { 'If-Match': ifMatch }, token, true, false)!

beforeEach(() => {
  seedFinanceMocks()
  setMockFinanceScenario('normal')
})

describe('개발용 재무 프로필 Mock', () => {
  it('미등록 404 → If-Match 없이 201 + ETag "0" → If-Match로 200', () => {
    expect(call('get', 'mock.user-b.dev').status).toBe(404)
    const created = call('put', 'mock.user-b.dev', body())
    expect(created.status).toBe(201)
    expect(created.headers).toEqual({ etag: '"0"' })
    expect(call('put', 'mock.user-b.dev', body({ currentBalance: 2000 }), '"0"')).toMatchObject({ status: 200, headers: { etag: '"1"' } })
  })

  it('같은 값이면 버전 그대로, ETag 불일치 409, 프로필이 있는데 If-Match 없으면 400', () => {
    const cur = call('get', 'mock.user-a.dev')
    const etag = cur.headers!.etag!
    const same = { ...(cur.data as Record<string, unknown>) }
    for (const k of ['monthlyIncome', 'staleBalance', 'updatedAt']) delete same[k]
    expect(call('put', 'mock.user-a.dev', same, etag).headers).toEqual({ etag })
    expect(call('put', 'mock.user-a.dev', same, '"99"')).toMatchObject({ status: 409 })
    expect(call('put', 'mock.user-a.dev', same)).toMatchObject({ status: 400 })
  })

  it('conflict 시나리오는 다음 저장 한 번만 409', () => {
    const etag = call('get', 'mock.user-a.dev').headers!.etag!
    setMockFinanceScenario('conflict')
    expect(call('put', 'mock.user-a.dev', body(), etag).status).toBe(409)
    const fresh = call('get', 'mock.user-a.dev').headers!.etag!
    expect(fresh).not.toBe(etag)
    expect(call('put', 'mock.user-a.dev', body(), fresh).status).toBe(200)
  })

  it('createRace: 미등록 계정의 다음 최초 등록만 400 If-Match(서버 계약과 같은 구조), 한 번만, 등록된 계정에는 영향 없음', () => {
    setMockFinanceScenario('createRace')
    const etagA = call('get', 'mock.user-a.dev').headers!.etag!
    const same = { ...(call('get', 'mock.user-a.dev').data as Record<string, unknown>) }
    for (const k of ['monthlyIncome', 'staleBalance', 'updatedAt']) delete same[k]
    expect(call('put', 'mock.user-a.dev', same, etagA).status).toBe(200)
    const raced = call('put', 'mock.user-b.dev', body())
    expect(raced.status).toBe(400)
    expect(raced.data).toMatchObject({ code: 'INVALID_REQUEST', errors: [{ field: 'If-Match' }] })
    const now = call('get', 'mock.user-b.dev')
    expect(now).toMatchObject({ status: 200, headers: { etag: '"0"' } })
    expect(call('put', 'mock.user-b.dev', body({ currentBalance: 3000 }), '"0"')).toMatchObject({ status: 200, headers: { etag: '"1"' } })
    expect(call('put', 'mock.unregistered.dev', body()).status).toBe(201)
  })

  it('유형 조합 검사: NONE 지급액 0이 아니면 400, 미인증 403, 다른 경로는 처리하지 않음', () => {
    expect(call('put', 'mock.user-b.dev', body({ payAmount: 5 }))).toMatchObject({ status: 400 })
    expect(handleFinanceMock('get', URL, undefined, {}, 'mock.unverified.dev', false, false)).toMatchObject({ status: 403 })
    expect(handleFinanceMock('get', '/other', undefined, {}, 'mock.user-a.dev', true, false)).toBeNull()
  })
})
