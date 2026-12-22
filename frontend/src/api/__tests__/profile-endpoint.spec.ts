import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/api/http', () => ({
  request: vi.fn<typeof import('@/api/http').request>(),
  getShared: vi.fn<typeof import('@/api/http').getShared>(),
}))
import { getShared, request } from '@/api/http'
import { ProfileContractError, fetchProfile, parseProfile, saveProfile } from '@/api/endpoints/profile'
import type { ProfileRequest } from '@/api/types'

const BODY = {
  currentBalance: 5_000_000,
  balanceAsOf: '2026-12-20',
  payCycle: 'MONTHLY',
  payAmount: 2_500_000,
  payday: 25,
  payAnchorDate: null,
  targetSavings: 0,
  monthlyIncome: 2_500_000,
  staleBalance: false,
  updatedAt: '2026-12-20T10:00:00+09:00',
  workDays: null,
  expectedMonthlyIncome: null,
}

const REQ: ProfileRequest = {
  currentBalance: 5_000_000,
  balanceAsOf: '2026-12-20',
  payCycle: 'MONTHLY',
  payAmount: 2_500_000,
  payday: 25,
  payAnchorDate: null,
  targetSavings: null,
  workDays: null,
  expectedMonthlyIncome: null,
}

beforeEach(() => {
  vi.mocked(request).mockReset()
  vi.mocked(getShared).mockReset()
})

describe('재무 프로필 API 모듈', () => {
  it('조회: 상대 경로 GET, ETag 원문을 그대로 돌려준다', async () => {
    vi.mocked(getShared).mockResolvedValue({ data: BODY, status: 200, headers: { etag: '"7"' } })
    const r = await fetchProfile()
    expect(getShared).toHaveBeenCalledWith('/me/financial-profile')
    expect(r.etag).toBe('"7"')
    expect(r.profile.payCycle).toBe('MONTHLY')
  })

  it('조회 응답에 ETag가 없거나 본문이 계약과 다르면 성공으로 처리하지 않는다', async () => {
    vi.mocked(getShared).mockResolvedValue({ data: BODY, status: 200, headers: {} })
    await expect(fetchProfile()).rejects.toBeInstanceOf(ProfileContractError)
    vi.mocked(getShared).mockResolvedValue({ data: { ...BODY, currentBalance: 1.5 }, status: 200, headers: { etag: '"1"' } })
    await expect(fetchProfile()).rejects.toBeInstanceOf(ProfileContractError)
  })

  it('최초 등록: If-Match 없이 PUT, 201만 성공', async () => {
    vi.mocked(request).mockResolvedValue({ data: BODY, status: 201, headers: { etag: '"0"' } })
    const r = await saveProfile(REQ, null)
    const [method, url, opts] = vi.mocked(request).mock.calls[0]!
    expect(method).toBe('PUT')
    expect(url).toBe('/me/financial-profile')
    expect(opts?.headers).not.toHaveProperty('If-Match')
    expect(opts?.data).toEqual(REQ)
    expect(r.status).toBe(201)
    vi.mocked(request).mockResolvedValue({ data: BODY, status: 200, headers: { etag: '"0"' } })
    await expect(saveProfile(REQ, null)).rejects.toBeInstanceOf(ProfileContractError)
  })

  it('수정: 서버 ETag 원문(따옴표 포함)을 If-Match로 그대로, 200만 성공', async () => {
    vi.mocked(request).mockResolvedValue({ data: BODY, status: 200, headers: { etag: '"8"' } })
    const r = await saveProfile(REQ, '"7"')
    expect(vi.mocked(request).mock.calls[0]![2]?.headers).toMatchObject({ 'If-Match': '"7"' })
    expect(r.etag).toBe('"8"')
    vi.mocked(request).mockResolvedValue({ data: BODY, status: 204, headers: { etag: '"8"' } })
    await expect(saveProfile(REQ, '"7"')).rejects.toBeInstanceOf(ProfileContractError)
  })

  it('보내는 본문은 쓰지 않는 필드도 null로 모두 담는다(9개 필드)', async () => {
    vi.mocked(request).mockResolvedValue({ data: BODY, status: 201, headers: { etag: '"0"' } })
    await saveProfile(REQ, null)
    expect(Object.keys(vi.mocked(request).mock.calls[0]![2]?.data as object).sort()).toEqual(
      ['balanceAsOf', 'currentBalance', 'expectedMonthlyIncome', 'payAmount', 'payAnchorDate', 'payCycle', 'payday', 'targetSavings', 'workDays'],
    )
  })

  it('응답 검사: 알 수 없는 유형·근무 요일·날짜 형식은 거부', () => {
    expect(parseProfile(BODY)).not.toBeNull()
    expect(parseProfile({ ...BODY, payCycle: 'YEARLY' })).toBeNull()
    expect(parseProfile({ ...BODY, payCycle: 'DAILY', workDays: ['MON', 'XXX'] })).toBeNull()
    expect(parseProfile({ ...BODY, balanceAsOf: '2026/12/20' })).toBeNull()
    expect(parseProfile({ ...BODY, expectedMonthlyIncome: '0' })).toBeNull()
    expect(parseProfile(null)).toBeNull()
  })
})
