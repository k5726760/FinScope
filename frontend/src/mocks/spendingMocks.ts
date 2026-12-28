// 개발 전용 이상 지출 Mock(FINSCOPE_DEV_MOCK). 거래 내역 Mock과 같은 가짜 거래에서 이상 지출만 골라 API §5.7 모양으로 준다.
//
// 화면 확인용 시나리오(window.__FINSCOPE_DEV_MOCK__.setMockScenario({ spending: ... })):
// - normal / none(0건) / baselines(비교 상태 6가지) / many(23건, 긴 이름과 큰 금액)
// - error(500) / moreError(다음 쪽만 500) / tooMany(429, Retry-After 30) / slow(2.5초)
import { kstToday } from '@/features/finance/kstDate'
import { mockAnalysisPending, mockAnalysisUnresolved } from './analysisState'
import { ledger, mockCategoryName, periodRange, type TxMockReply } from './transactionMocks'

export type MockSpendingScenario = 'normal' | 'none' | 'baselines' | 'many' | 'error' | 'moreError' | 'tooMany' | 'slow'

let scenario: MockSpendingScenario = 'normal'

export function setMockSpendingScenario(next: MockSpendingScenario): void {
  scenario = next
}

const PATH = '/me/spending/anomalies'
const BASELINES = ['AVAILABLE', 'ANALYSIS_PENDING', 'ANALYSIS_UNRESOLVED', 'INSUFFICIENT_BASELINE', 'BASELINE_CHANGED', 'SOMETHING_NEW']
const CURSOR_RE = /^mock-anomaly-(\d+)$/

const err = (status: number, code: string, message: string, headers: Record<string, string> = {}): TxMockReply => ({
  status,
  data: { code, message, timestamp: new Date().toISOString(), traceId: 'dev-mock-spending' },
  headers,
  delayMs: 300,
})

/** 이상 지출 API면 응답을, 아니면 null. */
export function handleSpendingMock(
  method: string,
  url: string,
  params: Record<string, unknown>,
  token: string | null,
  emailVerified: boolean | null,
  maintenanceOn: boolean,
): TxMockReply | null {
  if (url !== PATH) return null
  if (method.toLowerCase() !== 'get') return err(405, 'METHOD_NOT_ALLOWED', '지원하지 않는 요청입니다.')
  if (token === null || emailVerified === null) return err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
  if (maintenanceOn) return err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', { 'retry-after': '600' })
  if (!emailVerified) return err(403, 'EMAIL_NOT_VERIFIED', '이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.')
  if (scenario === 'error' || (scenario === 'moreError' && params.cursor)) return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
  if (scenario === 'tooMany') return err(429, 'TOO_MANY_REQUESTS', '요청이 많습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '30' })

  const period = String(params.period ?? '')
  const range = periodRange(period, kstToday())
  const limit = Number(params.limit ?? 20)
  const cursor = typeof params.cursor === 'string' ? CURSOR_RE.exec(params.cursor) : null
  if (!range || !Number.isInteger(limit) || limit < 1 || limit > 100 || (params.cursor !== undefined && !cursor)) {
    return err(400, 'INVALID_REQUEST', '입력값을 확인해 주세요.')
  }

  const pending = mockAnalysisPending(token)
  const real = ledger(token)
    .filter((t) => t.isAnomaly && !t.isExcluded && t.transactedOn >= range.from && t.transactedOn <= range.to)
    .map((t) => ({ id: t.id, on: t.transactedOn, description: t.description, category: t.category, amount: t.amount }))
  const made = (n: number) =>
    Array.from({ length: n }, (_, i) => ({
      id: 70_000 - i,
      on: range.to,
      description: i % 4 === 1 ? '아주 긴 이름을 가진 온라인 종합 쇼핑몰 프리미엄 멤버십 정기결제 서비스' : `합성 거래 ${i + 1}`,
      category: 'Shopping',
      amount: i % 5 === 2 ? 987_654_321_098 : 300_000 + i * 1_000,
    }))
  const all = scenario === 'none' ? [] : scenario === 'many' ? made(23) : scenario === 'baselines' ? made(BASELINES.length) : real
  const offset = cursor ? Number(cursor[1]) : 0
  const end = Math.min(all.length, offset + limit)
  const hasNext = end < all.length
  return {
    status: 200,
    delayMs: scenario === 'slow' ? 2500 : 300,
    data: {
      period,
      from: range.from,
      to: range.to,
      items: all.slice(offset, end).map((t, i) => {
        const baselineStatus = pending ? 'ANALYSIS_PENDING' : scenario === 'baselines' ? BASELINES[offset + i]! : 'AVAILABLE'
        const available = baselineStatus === 'AVAILABLE'
        return {
          transactionId: t.id,
          transactedOn: t.on,
          description: t.description,
          category: t.category,
          displayName: mockCategoryName(t.category),
          amount: t.amount,
          baselineStatus,
          baselineAverage: available ? '30000.50' : null,
          excessAmount: available ? t.amount - 30_001 : null,
          baselineSize: available ? 12 : null,
        }
      }),
      nextCursor: hasNext ? `mock-anomaly-${end}` : null,
      hasNext,
      analysisPending: pending,
      analysisIntegrity: mockAnalysisUnresolved() ? 'UNRESOLVED' : 'OK',
    },
  }
}
