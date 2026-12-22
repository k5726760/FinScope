// 재무 프로필 API (API §3). 금액·날짜를 계산하지 않고 서버 값을 그대로 주고받는다. 내용을 로그에 남기지 않는다.
// 응답 모양이 계약과 다르면 성공으로 처리하지 않는다(ProfileContractError).
import { getShared, request } from '../http'
import type { PayCycle, ProfileRequest, ProfileResponse, WorkDay } from '../types'

export const PROFILE_PATH = '/me/financial-profile'

const PAY_CYCLES: readonly PayCycle[] = ['MONTHLY', 'BIWEEKLY', 'WEEKLY', 'DAILY', 'NONE', 'IRREGULAR']
const WORK_DAYS: readonly WorkDay[] = ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN']
const DATE_RE = /^\d{4}-\d{2}-\d{2}$/

/** 서버 응답이 계약(API §3)과 다를 때. 화면은 저장 성공·조회 성공으로 처리하지 않는다. */
export class ProfileContractError extends Error {
  constructor() {
    super('profile response contract violation')
    this.name = 'ProfileContractError'
  }
}

export interface ProfileResult {
  profile: ProfileResponse
  /** 서버 ETag 원문(따옴표 포함). If-Match에 그대로 보낸다 */
  etag: string
  status: number
}

function isAmount(v: unknown): v is number {
  return typeof v === 'number' && Number.isSafeInteger(v)
}

function isNullableAmount(v: unknown): v is number | null {
  return v === null || isAmount(v)
}

function isNullableDate(v: unknown): v is string | null {
  return v === null || (typeof v === 'string' && DATE_RE.test(v))
}

/** 응답 본문 검사. 필드를 만들거나 고치지 않고, 맞지 않으면 null. */
export function parseProfile(data: unknown): ProfileResponse | null {
  if (typeof data !== 'object' || data === null) return null
  const r = data as Record<string, unknown>
  if (!isAmount(r.currentBalance) || !isAmount(r.payAmount) || !isAmount(r.targetSavings) || !isAmount(r.monthlyIncome)) return null
  if (typeof r.balanceAsOf !== 'string' || !DATE_RE.test(r.balanceAsOf)) return null
  if (typeof r.payCycle !== 'string' || !PAY_CYCLES.includes(r.payCycle as PayCycle)) return null
  if (!(r.payday === null || (typeof r.payday === 'number' && Number.isInteger(r.payday)))) return null
  if (!isNullableDate(r.payAnchorDate)) return null
  if (typeof r.staleBalance !== 'boolean' || typeof r.updatedAt !== 'string') return null
  if (!isNullableAmount(r.expectedMonthlyIncome)) return null
  if (!(r.workDays === null || (Array.isArray(r.workDays) && r.workDays.every((d) => WORK_DAYS.includes(d as WorkDay))))) return null
  return {
    currentBalance: r.currentBalance,
    balanceAsOf: r.balanceAsOf,
    payCycle: r.payCycle as PayCycle,
    payAmount: r.payAmount,
    payday: r.payday as number | null,
    payAnchorDate: r.payAnchorDate,
    targetSavings: r.targetSavings,
    monthlyIncome: r.monthlyIncome,
    staleBalance: r.staleBalance,
    updatedAt: r.updatedAt,
    workDays: r.workDays === null ? null : [...(r.workDays as WorkDay[])],
    expectedMonthlyIncome: r.expectedMonthlyIncome,
  }
}

function toResult(data: unknown, headers: Record<string, string>, status: number): ProfileResult {
  const profile = parseProfile(data)
  const etag = headers['etag']
  if (!profile || typeof etag !== 'string' || etag === '') throw new ProfileContractError()
  return { profile, etag, status }
}

/** 200 = 등록됨. 404 RESOURCE_NOT_FOUND = 아직 등록하지 않음(ApiError로 던진다, 화면이 판정). */
export async function fetchProfile(): Promise<ProfileResult> {
  const res = await getShared<unknown>(PROFILE_PATH)
  if (res.status !== 200) throw new ProfileContractError()
  return toResult(res.data, res.headers, res.status)
}

/**
 * 최초 등록(etag = null, If-Match 없음 → 201)과 수정(If-Match = 서버 ETag 원문 → 200).
 * 201·200만 성공이다. 그 밖 상태는 ApiError로 던진다.
 */
export async function saveProfile(body: ProfileRequest, etag: string | null): Promise<ProfileResult> {
  const headers: Record<string, string> = { 'Content-Type': 'application/json' }
  if (etag !== null) headers['If-Match'] = etag
  const res = await request<unknown>('PUT', PROFILE_PATH, { data: body, headers })
  const expected = etag === null ? 201 : 200
  if (res.status !== expected) throw new ProfileContractError()
  return toResult(res.data, res.headers, res.status)
}
