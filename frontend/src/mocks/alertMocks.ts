// 개발 전용 알림 Mock(FINSCOPE_DEV_MOCK, API §6). 운영 빌드에 포함되지 않는다. 실제 연동 검증이 아니다.
import { kstToday } from '@/features/finance/kstDate'
import { addDays } from '@/api/contract'
import type { AlertItem } from '@/api/types'
import { ledger, type TxMockReply } from './transactionMocks'

/** many: 25건(더 보기 확인용), readError·moreError·error: 조회·읽음 처리 실패 */
export type MockAlertScenario = 'normal' | 'empty' | 'error' | 'moreError' | 'readError' | 'slow'
let scenario: MockAlertScenario = 'normal'

export function setMockAlertScenario(next: MockAlertScenario): void {
  scenario = next
}

const stores = new Map<string, AlertItem[]>()

function budget(id: number, alertDate: string, spent: number, limit: number, isRead: boolean, budgetBasis: 'CONFIRMED' | 'EXPECTED_INCOME' = 'CONFIRMED'): AlertItem {
  return { id, alertType: 'DAILY_BUDGET_EXCEEDED', alertDate, isRead, createdAt: `${alertDate}T21:10:00+09:00`, payload: { spent, budget: limit, over: spent - limit, budgetBasis } }
}

function alertsOf(token: string): AlertItem[] {
  const cached = stores.get(token)
  if (cached) return cached
  const today = kstToday()
  const day = (n: number) => addDays(today, -n) ?? today
  const list: AlertItem[] = []
  const anomalies = ledger(token).filter((t) => t.isAnomaly)
  let id = 700
  const anomaly = (transactionId: number, date: string, amount: number, category: string | null, state: 'ACTIVE' | 'REFUNDED', isRead: boolean): AlertItem => ({
    id: id--,
    alertType: 'ANOMALY_DETECTED',
    alertDate: date,
    isRead,
    createdAt: `${date}T20:30:00+09:00`,
    transactionId,
    transactionState: state,
    payload: { amount, anomalyScore: '3.120', category },
  })
  if (token === 'mock.user-a.dev') {
    list.push(budget(id--, today, 78_200, 45_000, false))
    for (const t of anomalies.slice(0, 2)) list.push(anomaly(t.id, t.transactedOn, t.amount, t.category, 'ACTIVE', false))
    // 목록에 없는 거래 번호는 삭제된 거래로 보인다.
    list.push(anomaly(990_001, day(4), 176_330, 'Restaurants', 'ACTIVE', false))
    const refunded = ledger(token)[3]
    if (refunded) list.push(anomaly(refunded.id, day(5), refunded.amount, null, 'REFUNDED', true))
    list.push(budget(id--, day(6), 61_000, 45_000, true, 'EXPECTED_INCOME'))
    for (let i = 7; i < 26; i++) list.push(budget(id--, day(i), 45_000 + i * 1_100, 45_000, true))
  } else if (token === 'mock.admin.dev') {
    for (const t of anomalies) list.push(anomaly(t.id, t.transactedOn, t.amount, t.category, 'ACTIVE', false))
    list.push(budget(id--, today, 987_654_321_098, 123_456_789, true))
  }
  stores.set(token, list)
  return list
}

const err = (status: number, code: string, message: string, headers?: Record<string, string>): TxMockReply => ({
  status,
  data: { code, message, timestamp: new Date().toISOString(), traceId: 'dev-mock' },
  headers,
  delayMs: 200,
})

export function handleAlertMock(method: string, url: string, params: Record<string, unknown>, token: string | null, emailVerified: boolean | null, maintenanceOn: boolean): TxMockReply | null {
  const m = method.toLowerCase()
  const read = /^\/me\/alerts\/(\d+)\/read$/.exec(url)
  const isList = m === 'get' && url === '/me/alerts'
  if (!isList && !(m === 'patch' && read)) return null
  if (token === null || emailVerified === null) return err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
  if (maintenanceOn) return err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', { 'retry-after': '600' })
  if (!emailVerified) return err(403, 'EMAIL_NOT_VERIFIED', '이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.')
  const all = alertsOf(token)
  if (read) {
    if (scenario === 'readError') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
    const found = all.find((a) => a.id === Number(read[1]))
    if (!found) return err(404, 'RESOURCE_NOT_FOUND', '요청한 정보를 찾을 수 없습니다.')
    found.isRead = true
    return { status: 204, delayMs: 200 }
  }
  if (scenario === 'error' || (scenario === 'moreError' && params.cursor)) return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
  const live = new Set(ledger(token).map((t) => t.id))
  const source = scenario === 'empty' ? [] : all.filter((a) => !params.unreadOnly || !a.isRead)
  const offset = params.cursor ? Number(String(params.cursor).replace('mock-', '')) : 0
  const limit = Number(params.limit ?? 50)
  const items = source.slice(offset, offset + limit).map((a) => {
    if (a.alertType !== 'ANOMALY_DETECTED') return { ...a, message: '', transactionId: null, transactionDeleted: null, transactionState: null }
    const deleted = !live.has(a.transactionId)
    return { ...a, message: '', transactionDeleted: deleted, transactionState: deleted ? 'DELETED' : a.transactionState }
  })
  const end = offset + items.length
  const hasNext = end < source.length
  return { status: 200, data: { items, nextCursor: hasNext ? `mock-${end}` : null, hasNext }, delayMs: scenario === 'slow' ? 2500 : 200 }
}
