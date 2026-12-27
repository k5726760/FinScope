// 알림 (API §6). 응답이 계약과 다르면 성공으로 처리하지 않는다. 금액·거래 번호를 로그에 남기지 않는다.
import { ApiContractError, isDate, isNullableString, isOneOf, isRecord, isSafeInt, isTimestamp } from '../contract'
import { request } from '../http'
import type { AlertItem, CursorPage } from '../types'

export const ALERTS_PATH = '/me/alerts'
export const ALERT_PAGE_SIZE = 20

export function parseAlert(v: unknown): AlertItem | null {
  if (!isRecord(v) || !isSafeInt(v.id) || !isDate(v.alertDate) || typeof v.isRead !== 'boolean' || !isTimestamp(v.createdAt) || !isRecord(v.payload)) return null
  const base = { id: v.id, alertDate: v.alertDate, isRead: v.isRead, createdAt: v.createdAt }
  const p = v.payload
  if (v.alertType === 'ANOMALY_DETECTED') {
    if (!isSafeInt(v.transactionId) || !isOneOf(v.transactionState, ['ACTIVE', 'REFUNDED', 'DELETED'] as const)) return null
    if (!isSafeInt(p.amount) || !isNullableString(p.anomalyScore) || !isNullableString(p.category)) return null
    return {
      ...base,
      alertType: v.alertType,
      transactionId: v.transactionId,
      transactionState: v.transactionState,
      payload: { amount: p.amount, anomalyScore: p.anomalyScore, category: p.category },
    }
  }
  if (v.alertType === 'DAILY_BUDGET_EXCEEDED') {
    if (v.transactionId !== null || v.transactionState !== null) return null
    if (!isSafeInt(p.spent) || !isSafeInt(p.budget) || !isSafeInt(p.over) || !isOneOf(p.budgetBasis, ['CONFIRMED', 'EXPECTED_INCOME'] as const)) return null
    return { ...base, alertType: v.alertType, payload: { spent: p.spent, budget: p.budget, over: p.over, budgetBasis: p.budgetBasis } }
  }
  return null
}

/** 커서 목록 공통 검사. 한 항목이라도 계약과 다르면 전체를 오류로 본다. */
export function parseCursorPage<T>(data: unknown, parse: (v: unknown) => T | null, what: string): CursorPage<T> {
  if (!isRecord(data) || !Array.isArray(data.items) || typeof data.hasNext !== 'boolean' || !isNullableString(data.nextCursor)) throw new ApiContractError(what)
  if (data.hasNext && !data.nextCursor) throw new ApiContractError(what)
  const items = data.items.map((raw) => {
    const item = parse(raw)
    if (item === null) throw new ApiContractError(what)
    return item
  })
  return { items, nextCursor: data.hasNext ? data.nextCursor : null, hasNext: data.hasNext }
}

export async function fetchAlertPage(unreadOnly: boolean, cursor: string | null, signal?: AbortSignal, limit: number = ALERT_PAGE_SIZE): Promise<CursorPage<AlertItem>> {
  const params = { limit, ...(unreadOnly ? { unreadOnly: true } : {}), ...(cursor ? { cursor } : {}) }
  return parseCursorPage((await request<unknown>('GET', ALERTS_PATH, { params, signal })).data, parseAlert, 'alerts')
}

/** 읽지 않은 알림이 하나라도 있는지. 개수를 주는 API가 없으므로 한 건만 조회한다. */
export async function hasUnreadAlert(): Promise<boolean> {
  return (await fetchAlertPage(true, null, undefined, 1)).items.length > 0
}

/** 204만 성공. 이미 읽은 알림도 204다. */
export async function markAlertRead(id: number): Promise<void> {
  const res = await request<unknown>('PATCH', `${ALERTS_PATH}/${id}/read`)
  if (res.status !== 204) throw new ApiContractError('alert read')
}
