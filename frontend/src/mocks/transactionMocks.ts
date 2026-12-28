// 개발 전용 거래 내역·소비 요약 S1·카테고리 Mock(FINSCOPE_DEV_MOCK). 실제 백엔드 계약(API §4.4·§4.5·§5.6)의 모양만 흉내 내며
// 실제 연동 검증이 아니다. 거래·금액은 모두 가짜이고, S1 합계는 Mock 안에서 가짜 거래로 만든 개발용 값이다(화면은 계산하지 않는다).
//
// 화면 확인용 시나리오(window.__FINSCOPE_DEV_MOCK__.setMockScenario({ transactions: ... })):
// - normal: mock.user-a.dev = 6개월 가짜 거래 다수(더 보기 확인), mock.user-b.dev = 거래 없음,
//           mock.admin.dev = 긴 거래명·큰 금액·서버 목록에 없는 카테고리 코드·취소·카드 대금·직접 입력 등 표시 확인용
// - slow: 목록·S1 2.5초 지연 / listError: 목록 네트워크 오류 / summaryError: S1 500
// - moreError: 두 번째 페이지부터 500 / tooMany: 목록 429(Retry-After 30, 방어 처리 확인용. 실제 백엔드는 이 화면의 GET에 요청 제한이 없다)
// - statusUnavailable: 실제 백엔드 점검 게이트와 같은 503 SERVICE_STATUS_UNAVAILABLE + Retry-After 30(S1·목록 모두, D5)
// - categoriesError: 카테고리 네트워크 오류
// - kpiMax / kpiMinNegative / kpi12Negative: S1 합계만 안전 정수 경계값(16자리)·12자리 음수로 바꾼다(KPI 표시 확인용)
// - analysisPending: S1 analysisPending = true(분석 대기 보조 안내 확인용)
// P7-5B 쓰기(등록·상세·수정·삭제·지출 유형 확정, API §4.4 모양만 흉내 냄. 백엔드 판정 순서와 문구를 그대로 재현하지 않는다):
// - saveSlow: 쓰기 2.5초 지연 / saveNetworkError: 서버는 처리하고 응답만 잃음(같은 키로 다시 보내면 저장된 201)
// - conflict: 다음 쓰기 1회 직전에 다른 곳에서 바뀐 것처럼 version을 올린다(409 CONCURRENT_MODIFICATION)
// - notFound: 상세·쓰기 404 / notEditable: 수동 거래도 409 TRANSACTION_NOT_EDITABLE / detailError: 상세 조회 500
// - saveTooMany: 쓰기 429(Retry-After 30) / saveValidation: 입력 오류 400(errors[]) / saveServerError: 쓰기 500 / idemReused: 등록 409 IDEMPOTENCY_KEY_REUSED
import { kstToday } from '@/features/finance/kstDate'
import { mockAnalysisPending, mockAnalysisUnresolved } from './analysisState'

export interface TxMockReply {
  status: number
  data?: unknown
  headers?: Record<string, string>
  network?: boolean
  delayMs: number
}

export type MockTransactionScenario =
  | 'normal'
  | 'slow'
  | 'listError'
  | 'summaryError'
  | 'moreError'
  | 'tooMany'
  | 'statusUnavailable'
  | 'categoriesError'
  | 'kpiMax'
  | 'kpiMinNegative'
  | 'kpi12Negative'
  | 'analysisPending'
  | 'saveSlow'
  | 'saveNetworkError'
  | 'conflict'
  | 'notFound'
  | 'notEditable'
  | 'detailError'
  | 'saveTooMany'
  | 'saveValidation'
  | 'saveServerError'
  | 'idemReused'

/** 실제 점검 게이트 응답(MaintenanceGateFilter UNKNOWN)과 같은 모양. */
const STATUS_UNAVAILABLE_MESSAGE = '서비스 상태를 확인할 수 없어 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.'

let scenario: MockTransactionScenario = 'normal'
let conflictArmed = false

export function setMockTransactionScenario(next: MockTransactionScenario): void {
  scenario = next
  conflictArmed = next === 'conflict'
}

/** 백엔드 StandardCategories와 같은 22개(개발용 Mock 데이터, 화면 코드는 이 목록을 쓰지 않고 API 응답을 쓴다). */
const CATEGORIES: [string, string][] = [
  ['Alcohol & Bars', '주류·주점'],
  ['Auto Insurance', '자동차 보험'],
  ['Coffee Shops', '카페'],
  ['Credit Card Payment', '카드 대금'],
  ['Electronics & Software', '전자제품·소프트웨어'],
  ['Entertainment', '공연·여가'],
  ['Fast Food', '패스트푸드'],
  ['Food & Dining', '기타 식비'],
  ['Gas & Fuel', '주유·연료비'],
  ['Groceries', '장보기'],
  ['Haircut', '미용'],
  ['Home Improvement', '인테리어·집수리'],
  ['Internet', '인터넷'],
  ['Mobile Phone', '휴대폰 요금'],
  ['Mortgage & Rent', '주거비'],
  ['Movies & DVDs', '영화·영상'],
  ['Music', '음악'],
  ['Paycheck', '급여'],
  ['Restaurants', '외식'],
  ['Shopping', '쇼핑'],
  ['Television', 'TV·OTT'],
  ['Utilities', '공과금'],
]

export interface MockTx {
  id: number
  transactedOn: string
  description: string
  amount: number
  txType: 'INCOME' | 'EXPENSE'
  entryKind: 'NORMAL' | 'REFUND'
  category: string
  accountName: string | null
  source: 'CSV' | 'MANUAL'
  expenseType: 'FIXED' | 'VARIABLE' | 'UNCLASSIFIED' | null
  classificationReason: string | null
  isUserOverridden: boolean
  isExcluded: boolean
  exclusionReason: string | null
  isAnomaly: boolean
  anomalyScore: string | null
  originalAmount: string | null
  originalCurrency: string | null
  editable: boolean
  version: number
}

function ymd(d: Date): string {
  return d.toISOString().slice(0, 10)
}

function parse(date: string): Date {
  const [y = 0, m = 1, d = 1] = date.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d))
}

function addDays(date: string, n: number): string {
  const d = parse(date)
  d.setUTCDate(d.getUTCDate() + n)
  return ymd(d)
}

function monthStart(date: string, back: number): string {
  const d = parse(date)
  return ymd(new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() - back, 1)))
}

function monthEnd(date: string, back: number): string {
  const d = parse(date)
  return ymd(new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() - back + 1, 0)))
}

function base(id: number, over: Partial<MockTx>): MockTx {
  return {
    id,
    transactedOn: '2026-01-01',
    description: '가짜 거래',
    amount: 10_000,
    txType: 'EXPENSE',
    entryKind: 'NORMAL',
    category: 'Shopping',
    accountName: null,
    source: 'CSV',
    expenseType: 'VARIABLE',
    classificationReason: null,
    isUserOverridden: false,
    isExcluded: false,
    exclusionReason: null,
    isAnomaly: false,
    anomalyScore: null,
    originalAmount: null,
    originalCurrency: null,
    editable: false,
    version: 0,
    ...over,
  }
}

const SHOPS: [string, string, number][] = [
  ['동네 마트', 'Groceries', 38_400],
  ['카페 모먼트', 'Coffee Shops', 5_800],
  ['한식당 소담', 'Restaurants', 14_000],
  ['주유소 한빛', 'Gas & Fuel', 62_000],
  ['온라인 쇼핑몰', 'Shopping', 27_900],
  ['버거 하우스', 'Fast Food', 9_300],
  ['영화관', 'Movies & DVDs', 15_000],
]

function userA(today: string): MockTx[] {
  const list: MockTx[] = []
  let id = 1000
  const start = monthStart(today, 5)
  for (let d = start; d <= today; d = addDays(d, 1)) {
    const day = Number(d.slice(8, 10))
    if (day === 25) list.push(base(++id, { transactedOn: d, description: '급여', amount: 3_200_000, txType: 'INCOME', category: 'Paycheck', expenseType: null }))
    if (day === 1) list.push(base(++id, { transactedOn: d, description: '월세', amount: 650_000, category: 'Mortgage & Rent', expenseType: 'FIXED' }))
    if (day === 10) list.push(base(++id, { transactedOn: d, description: '휴대폰 요금', amount: 55_000, category: 'Mobile Phone', expenseType: 'FIXED' }))
    const n = day % 3 === 0 ? 2 : 1
    for (let k = 0; k < n; k++) {
      const [name, cat, amt] = SHOPS[(day + k * 3) % SHOPS.length]!
      list.push(base(++id, { transactedOn: d, description: name, amount: amt + (day % 7) * 100, category: cat, expenseType: day % 11 === 0 ? 'UNCLASSIFIED' : 'VARIABLE' }))
    }
    if (day === 17) list.push(base(++id, { transactedOn: d, description: '가전 매장', amount: 1_290_000, category: 'Electronics & Software', isAnomaly: true, anomalyScore: '3.120' }))
    if (day === 5) list.push(base(++id, { transactedOn: d, description: '점심 식사(직접 입력)', amount: 12_000, category: 'Restaurants', source: 'MANUAL', editable: true, accountName: '현금' }))
  }
  return list
}

function admin(today: string): MockTx[] {
  const d1 = addDays(today, -1)
  const d2 = addDays(today, -2)
  return [
    base(5001, { transactedOn: today, description: '아주 긴 가맹점 이름이 들어간 온라인 결제 대행 서비스 주식회사 강남역점 정기 구독 결제', amount: 49_900, category: 'Electronics & Software' }),
    base(5002, { transactedOn: today, description: '큰 금액 테스트 입금', amount: 999_999_999_999, txType: 'INCOME', category: 'Paycheck', expenseType: null }),
    base(5003, { transactedOn: d1, description: '큰 금액 테스트 지출', amount: 987_654_321_098, category: 'Home Improvement', isAnomaly: true, anomalyScore: '4.800' }),
    base(5004, { transactedOn: d1, description: 'NEWCATEGORYSHOPWITHOUTANYSPACEINNAME_LONGTOKEN_0123456789', amount: 33_000, category: 'Pet Supplies', expenseType: 'UNCLASSIFIED' }),
    base(5005, { transactedOn: d1, description: '카드 대금 납부', amount: 820_000, category: 'Credit Card Payment', expenseType: null, isExcluded: true, exclusionReason: 'CARD_PAYMENT' }),
    base(5006, { transactedOn: d2, description: '온라인 쇼핑몰 결제 취소', amount: 27_900, entryKind: 'REFUND', category: 'Shopping', expenseType: null, isExcluded: true, exclusionReason: 'REFUND_MATCHED' }),
    base(5007, { transactedOn: d2, description: '온라인 쇼핑몰', amount: 27_900, category: 'Shopping', isExcluded: true, exclusionReason: 'REFUND_MATCHED' }),
    base(5008, { transactedOn: d2, description: '경조사비', amount: 100_000, category: 'Food & Dining', source: 'MANUAL', editable: true, accountName: '계좌이체' }),
    base(5009, { transactedOn: d2, description: '해외 결제', amount: 13_450, category: 'Music', originalAmount: '10.00', originalCurrency: 'USD' }),
  ]
}

const STORES = new Map<string, { day: string; list: MockTx[] }>()

export function ledger(token: string): MockTx[] {
  const today = kstToday()
  const cached = STORES.get(token)
  if (cached && cached.day === today) return cached.list
  const list = token === 'mock.user-a.dev' ? userA(today) : token === 'mock.admin.dev' ? admin(today) : []
  // 서버 정렬(transactedOn 내림차순, id 내림차순)과 같게 둔다.
  list.sort((a, b) => (a.transactedOn === b.transactedOn ? b.id - a.id : a.transactedOn < b.transactedOn ? 1 : -1))
  STORES.set(token, { day: today, list })
  return list
}

function err(status: number, code: string, message: string, headers: Record<string, string> = {}, delayMs = 300): TxMockReply {
  return { status, data: { code, message, timestamp: new Date().toISOString(), traceId: 'dev-mock-transactions' }, headers, delayMs }
}

/** 그 날짜의 변동 지출 합계(집계 제외 뺌). 일일 예산 Mock이 같은 가짜 거래를 쓴다. */
export function mockVariableSpent(token: string, date: string): number {
  return ledger(token)
    .filter((t) => t.transactedOn === date && !t.isExcluded && t.txType === 'EXPENSE' && t.expenseType === 'VARIABLE')
    .reduce((sum, t) => sum + t.amount, 0)
}

/** 가짜 거래가 있는 계정인지(없으면 서버처럼 관측 일수 부족). */
export function mockHasTransactions(token: string): boolean {
  return ledger(token).length > 0
}

/** 백분율 문자열(소수 둘째 자리 HALF_UP, 서버 표시 규칙과 같음). */
function share(part: number, total: number): string {
  if (total === 0) return '0.00'
  const hundredths = (BigInt(part) * 20_000n + BigInt(total)) / (2n * BigInt(total))
  return `${hundredths / 100n}.${String(hundredths % 100n).padStart(2, '0')}`
}

/** 카테고리 표시 이름. 목록에 없으면 null */
export function mockCategoryName(code: string): string | null {
  return CATEGORIES.find(([c]) => c === code)?.[1] ?? null
}

/** S1의 지출 구성·카테고리·월별 추이(API §5.6 모양). 합계는 호출자가 정한 값과 맞춘다. */
function summaryBreakdown(all: MockTx[], r: { from: string; to: string }, spent: number, synthetic: boolean) {
  const counted = all.filter((t) => !t.isExcluded && t.txType === 'EXPENSE')
  const inRange = synthetic ? [] : counted.filter((t) => t.transactedOn >= r.from && t.transactedOn <= r.to)
  const sum = (list: MockTx[]) => list.reduce((s, t) => s + t.amount, 0)
  const byCategory = new Map<string, { amount: number; count: number }>()
  for (const t of inRange) {
    const c = byCategory.get(t.category) ?? { amount: 0, count: 0 }
    byCategory.set(t.category, { amount: c.amount + t.amount, count: c.count + 1 })
  }
  // 표시 확인용 고정 합계는 한 카테고리의 변동 지출로 둔다.
  if (synthetic && spent > 0) byCategory.set('Shopping', { amount: spent, count: 1 })
  const names = new Map(CATEGORIES)
  const lastMonth = r.to.slice(0, 7)
  return {
    fixedSpent: sum(inRange.filter((t) => t.expenseType === 'FIXED')),
    variableSpent: synthetic ? spent : sum(inRange.filter((t) => t.expenseType === 'VARIABLE')),
    unclassifiedSpent: sum(inRange.filter((t) => t.expenseType === 'UNCLASSIFIED')),
    anomalySpent: sum(inRange.filter((t) => t.isAnomaly)),
    anomalyCount: inRange.filter((t) => t.isAnomaly).length,
    categories: [...byCategory]
      .sort(([a, x], [b, y]) => y.amount - x.amount || (a < b ? -1 : 1))
      .map(([category, c]) => ({ category, displayName: names.get(category) ?? null, amount: c.amount, share: share(c.amount, spent), count: c.count })),
    monthlyTrend: [5, 4, 3, 2, 1, 0].map((back) => {
      const month = monthStart(r.to, back).slice(0, 7)
      return {
        month,
        totalSpent: synthetic ? (back === 0 ? spent : 0) : sum(counted.filter((t) => t.transactedOn.slice(0, 7) === month && t.transactedOn <= r.to)),
        partial: month === lastMonth && r.to < monthEnd(r.to, 0),
      }
    }),
  }
}

function daysBetween(from: string, to: string): number {
  return Math.round((parse(to).getTime() - parse(from).getTime()) / 86_400_000) + 1
}

export function periodRange(period: string, today: string): { from: string; to: string } | null {
  if (period === 'THIS_MONTH') return { from: monthStart(today, 0), to: today }
  if (period === 'LAST_MONTH') return { from: monthStart(today, 1), to: monthEnd(today, 1) }
  if (period === 'LAST_3_MONTHS') return { from: monthStart(today, 2), to: today }
  if (period === 'LAST_6_MONTHS') return { from: monthStart(today, 5), to: today }
  return null
}

const PAGE_RE = /^mock-tx-(\d+)$/

/** 거래 목록·S1·카테고리 API면 응답을, 아니면 null. token = 인증된 가짜 계정의 토큰. */
export function handleTransactionMock(
  method: string,
  url: string,
  params: Record<string, unknown>,
  token: string | null,
  emailVerified: boolean | null,
  maintenanceOn: boolean,
): TxMockReply | null {
  const isList = url === '/me/transactions'
  const isSummary = url === '/me/spending/summary'
  const isCategories = url === '/categories'
  if (!isList && !isSummary && !isCategories) return null
  if (method.toLowerCase() !== 'get') return err(405, 'METHOD_NOT_ALLOWED', '지원하지 않는 요청입니다.')
  const delayMs = scenario === 'slow' ? 2500 : 300

  if (isCategories) {
    if (scenario === 'categoriesError') return { status: 0, network: true, delayMs: 200 }
    return { status: 200, data: { items: CATEGORIES.map(([code, displayName]) => ({ code, displayName, fixedByRule: false, recurrenceExcluded: false })) }, delayMs: 120 }
  }
  if (token === null || emailVerified === null) return err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
  if (maintenanceOn) return err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', { 'retry-after': '600' })
  if (!emailVerified) return err(403, 'EMAIL_NOT_VERIFIED', '이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.')
  if (scenario === 'statusUnavailable') return err(503, 'SERVICE_STATUS_UNAVAILABLE', STATUS_UNAVAILABLE_MESSAGE, { 'retry-after': '30' }, delayMs)

  const today = kstToday()
  const all = ledger(token)

  if (isSummary) {
    if (scenario === 'summaryError') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', {}, delayMs)
    const period = String(params.period ?? '')
    const r = periodRange(period, today)
    if (!r) return err(400, 'INVALID_REQUEST', '조회 기간이 올바르지 않습니다.', {}, delayMs)
    let income = 0
    let spent = 0
    for (const t of all) {
      if (t.transactedOn < r.from || t.transactedOn > r.to || t.isExcluded) continue
      if (t.txType === 'INCOME') income += t.amount
      else spent += t.amount
    }
    let synthetic = false
    // 개발용 가짜 합계(안전 정수 범위 밖이면 큰 금액 표시 확인용 고정값).
    if (!Number.isSafeInteger(income) || !Number.isSafeInteger(spent) || !Number.isSafeInteger(income - spent)) {
      income = 999_999_999_999
      spent = 987_654_321_098
      synthetic = true
    }
    // KPI 경계값 확인용(가짜 값, 안전 정수 범위 안).
    if (scenario === 'kpiMax' || scenario === 'kpiMinNegative' || scenario === 'kpi12Negative') synthetic = true
    if (scenario === 'kpiMax') {
      income = Number.MAX_SAFE_INTEGER
      spent = 1_000_000_000_000_000
    } else if (scenario === 'kpiMinNegative') {
      income = 0
      spent = Number.MAX_SAFE_INTEGER
    } else if (scenario === 'kpi12Negative') {
      income = 0
      spent = 987_654_321_098
    }
    return {
      status: 200,
      delayMs,
      data: {
        period,
        from: r.from,
        to: r.to,
        today,
        totalSpent: spent,
        ...summaryBreakdown(all, r, spent, synthetic),
        incomeTotal: income,
        netAmount: income - spent,
        observedDays: all.length > 0 ? daysBetween(r.from, r.to) : 0,
        periodDays: daysBetween(r.from, r.to),
        analysisPending: scenario === 'analysisPending' || mockAnalysisPending(token),
        analysisIntegrity: mockAnalysisUnresolved() ? 'UNRESOLVED' : 'OK',
        computedAt: new Date().toISOString(),
      },
    }
  }

  // 목록
  const cursor = typeof params.cursor === 'string' ? params.cursor : null
  if (scenario === 'listError') return { status: 0, network: true, delayMs }
  if (scenario === 'tooMany') return err(429, 'TOO_MANY_REQUESTS', '요청이 많습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '30' }, delayMs)
  if (scenario === 'moreError' && cursor) return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', {}, delayMs)
  const limit = Math.min(100, Math.max(1, Number(params.limit ?? 50)))
  const from = typeof params.from === 'string' ? params.from : null
  const to = typeof params.to === 'string' ? params.to : null
  const q = typeof params.q === 'string' ? params.q.trim().toLowerCase() : ''
  const filtered = all.filter((t) => {
    if (from && t.transactedOn < from) return false
    if (to && t.transactedOn > to) return false
    if (params.txType && t.txType !== params.txType) return false
    if (params.expenseType && t.expenseType !== params.expenseType) return false
    if (params.category && t.category !== params.category) return false
    if (params.isAnomaly !== undefined && t.isAnomaly !== (params.isAnomaly === true || params.isAnomaly === 'true')) return false
    if (!(params.includeExcluded === true || params.includeExcluded === 'true') && t.isExcluded) return false
    if (q && !t.description.toLowerCase().startsWith(q)) return false
    return true
  })
  const m = cursor ? PAGE_RE.exec(cursor) : null
  if (cursor && !m) return err(400, 'INVALID_REQUEST', '커서가 올바르지 않습니다.', {}, delayMs)
  const offset = m ? Number(m[1]) : 0
  const slice = filtered.slice(offset, offset + limit)
  const end = offset + slice.length
  const hasNext = end < filtered.length
  return { status: 200, delayMs, data: { items: slice, nextCursor: hasNext ? `mock-tx-${end}` : null, hasNext } }
}

// ── P7-5B 쓰기 Mock ──
const ITEM_RE = /^\/me\/transactions\/(\d+)(\/expense-type)?$/
const CREATE_FIELDS = ['transactedOn', 'description', 'amount', 'txType', 'category', 'accountName']
/** 토큰별 처리한 Idempotency-Key(본문 + 저장한 응답). 개발용 메모리 저장. */
const IDEM = new Map<string, { body: string; reply: TxMockReply }>()
const LOST_ONCE = new Set<string>()
let nextId = 90_000

function parseBody(raw: unknown): Record<string, unknown> | null {
  try {
    const v: unknown = typeof raw === 'string' ? JSON.parse(raw) : raw
    return v !== null && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null
  } catch {
    return null
  }
}

function fieldErr(errors: { field: string; reason: string; message: string }[], delayMs: number): TxMockReply {
  return {
    status: 400,
    data: { code: 'INVALID_REQUEST', message: '입력값을 확인해 주세요.', timestamp: new Date().toISOString(), traceId: 'dev-mock-transactions', errors },
    delayMs,
  }
}

function withEtag(t: MockTx, status: number, data: unknown, delayMs: number): TxMockReply {
  return { status, data, headers: { etag: `"${t.version}"` }, delayMs }
}

// 백엔드 DescriptionNormalizer와 같은 규칙: NFKC → 소문자 → 문자·숫자 외는 공백 → 연속 공백 하나 → 앞뒤 공백 제거.
function normalizeDescription(s: string): string {
  return s
    .normalize('NFKC')
    .toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, ' ')
    .trim()
}

/** 서버 검사의 모양만 흉내 낸다(개발용). partial = PATCH(보낸 필드만 검사). */
function validateLedger(body: Record<string, unknown>, partial: boolean, today: string): { field: string; reason: string; message: string }[] {
  const out: { field: string; reason: string; message: string }[] = []
  const has = (k: string) => Object.prototype.hasOwnProperty.call(body, k)
  const need = (k: string) => !partial || has(k)
  if (need('transactedOn')) {
    const v = body.transactedOn
    if (typeof v !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(v)) out.push({ field: 'transactedOn', reason: 'invalid', message: '거래일을 올바른 날짜로 입력해 주세요.' })
    else if (v > today) out.push({ field: 'transactedOn', reason: 'future', message: '거래일은 오늘 이후 날짜로 입력할 수 없습니다.' })
  }
  if (need('description')) {
    const v = body.description
    if (typeof v !== 'string' || v.trim() === '') out.push({ field: 'description', reason: 'blank', message: '거래 내용을 입력해 주세요.' })
    else if (v.length > 200) out.push({ field: 'description', reason: 'size', message: '거래 내용은 200자 이하로 입력해 주세요.' })
    else if (!/[\p{L}\p{N}]/u.test(v)) out.push({ field: 'description', reason: 'normalized_blank', message: '거래 내용에 글자나 숫자를 1개 이상 넣어 주세요.' })
  }
  if (need('amount')) {
    const v = body.amount
    if (typeof v !== 'number' || !Number.isSafeInteger(v) || v < 1 || v > 999_999_999_999) {
      out.push({ field: 'amount', reason: 'range', message: '금액은 1원 이상 999,999,999,999원 이하로 입력해 주세요.' })
    }
  }
  if (need('txType') && body.txType !== 'INCOME' && body.txType !== 'EXPENSE') out.push({ field: 'txType', reason: 'invalid', message: '거래 유형을 선택해 주세요.' })
  if (need('category') && !CATEGORIES.some(([c]) => c === body.category)) out.push({ field: 'category', reason: 'invalid', message: '카테고리를 선택해 주세요.' })
  if (has('accountName') && body.accountName !== null && (typeof body.accountName !== 'string' || body.accountName.length > 50)) {
    out.push({ field: 'accountName', reason: 'size', message: '결제 수단은 50자 이하로 입력해 주세요.' })
  }
  return out
}

function classifiable(t: MockTx): boolean {
  return t.txType === 'EXPENSE' && t.entryKind === 'NORMAL' && t.exclusionReason !== 'CARD_PAYMENT'
}

function insertSorted(list: MockTx[], t: MockTx): void {
  list.push(t)
  list.sort((a, b) => (a.transactedOn === b.transactedOn ? b.id - a.id : a.transactedOn < b.transactedOn ? 1 : -1))
}

/** 거래 등록·상세·수정·삭제·지출 유형 확정 API면 응답을, 아니면 null. */
export function handleTransactionWriteMock(
  method: string,
  url: string,
  rawData: unknown,
  headers: { ifMatch?: string; idempotencyKey?: string },
  token: string | null,
  emailVerified: boolean | null,
  maintenanceOn: boolean,
): TxMockReply | null {
  const m = method.toLowerCase()
  const itemMatch = ITEM_RE.exec(url)
  const isCreate = url === '/me/transactions' && m === 'post'
  if (!isCreate && !itemMatch) return null
  const delayMs = scenario === 'saveSlow' ? 2500 : 350
  if (token === null || emailVerified === null) return err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
  if (maintenanceOn) return err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', { 'retry-after': '600' })
  if (!emailVerified) return err(403, 'EMAIL_NOT_VERIFIED', '이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.')
  const today = kstToday()
  const all = ledger(token)
  const isWrite = m !== 'get'

  if (isWrite) {
    if (scenario === 'saveTooMany') return err(429, 'TOO_MANY_REQUESTS', '요청이 많습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '30' }, delayMs)
    if (scenario === 'saveServerError') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', {}, delayMs)
  }

  if (isCreate) {
    const key = headers.idempotencyKey
    if (!key) return err(400, 'INVALID_REQUEST', 'Idempotency-Key 헤더가 필요합니다.', {}, delayMs)
    const body = parseBody(rawData)
    if (!body) return err(400, 'INVALID_REQUEST', '요청 본문이 올바르지 않습니다.', {}, delayMs)
    const bodyText = JSON.stringify(CREATE_FIELDS.map((f) => body[f] ?? null))
    const memo = IDEM.get(`${token}|${key}`)
    if (memo) {
      if (memo.body !== bodyText) return err(409, 'IDEMPOTENCY_KEY_REUSED', '같은 요청 키로 다른 요청을 보낼 수 없습니다.', {}, delayMs)
      return { ...memo.reply, delayMs }
    }
    if (scenario === 'idemReused') return err(409, 'IDEMPOTENCY_KEY_REUSED', '같은 요청 키로 다른 요청을 보낼 수 없습니다.', {}, delayMs)
    if (Object.keys(body).some((k) => !CREATE_FIELDS.includes(k))) return err(400, 'INVALID_REQUEST', '지원하지 않는 입력 항목이 있습니다.', {}, delayMs)
    if (scenario === 'saveValidation') {
      return fieldErr([{ field: 'description', reason: 'normalized_blank', message: '거래 내용에 글자나 숫자를 1개 이상 넣어 주세요.' }], delayMs)
    }
    const errors = validateLedger(body, false, today)
    if (errors.length > 0) return fieldErr(errors, delayMs)
    const t = base(++nextId, {
      transactedOn: body.transactedOn as string,
      description: (body.description as string).trim(),
      amount: body.amount as number,
      txType: body.txType as 'INCOME' | 'EXPENSE',
      category: body.category as string,
      accountName: typeof body.accountName === 'string' && body.accountName.trim() !== '' ? body.accountName.trim() : null,
      source: 'MANUAL',
      editable: true,
      expenseType: body.txType === 'EXPENSE' ? 'UNCLASSIFIED' : null,
    })
    const desc = normalizeDescription(t.description)
    const dup = all.filter((o) => o.transactedOn === t.transactedOn && o.amount === t.amount && o.txType === t.txType && normalizeDescription(o.description) === desc)
    insertSorted(all, t)
    const reply: TxMockReply = { status: 201, data: { transaction: { ...t }, possibleDuplicates: dup.map((o) => o.id) }, headers: { location: `/api/v1/me/transactions/${t.id}` }, delayMs }
    IDEM.set(`${token}|${key}`, { body: bodyText, reply })
    if (scenario === 'saveNetworkError' && !LOST_ONCE.has(`create|${key}`)) {
      LOST_ONCE.add(`create|${key}`)
      return { status: 0, network: true, delayMs }
    }
    return reply
  }

  const id = Number(itemMatch![1])
  const classify = itemMatch![2] === '/expense-type'
  const t = all.find((x) => x.id === id)
  if (scenario === 'notFound') return err(404, 'RESOURCE_NOT_FOUND', '거래 내역을 찾을 수 없습니다.', {}, delayMs)

  if (m === 'get' && !classify) {
    if (scenario === 'detailError') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', {}, delayMs)
    if (!t) return err(404, 'RESOURCE_NOT_FOUND', '거래 내역을 찾을 수 없습니다.', {}, 200)
    return withEtag(t, 200, { ...t }, 200)
  }
  if (m === 'delete' && !t && !classify) return { status: 204, delayMs }
  if (!t) return err(404, 'RESOURCE_NOT_FOUND', '거래 내역을 찾을 수 없습니다.', {}, delayMs)

  // 다른 탭에서 먼저 바뀐 것처럼(1회).
  if (conflictArmed && (m === 'patch' || m === 'delete')) {
    conflictArmed = false
    t.version += 1
    if (t.editable) t.accountName = t.accountName ? `${t.accountName}(다른 곳에서 변경)` : '다른 곳에서 변경'
  }
  const expected = headers.ifMatch ?? null
  const versionMatches = expected === `"${t.version}"` || expected === `W/"${t.version}"`
  const lose = (tag: string): TxMockReply | null => {
    if (scenario !== 'saveNetworkError') return null
    const k = `${tag}|${id}|${t.version}`
    if (LOST_ONCE.has(k)) return null
    LOST_ONCE.add(k)
    return { status: 0, network: true, delayMs }
  }

  if (classify) {
    if (m !== 'patch') return err(405, 'METHOD_NOT_ALLOWED', '지원하지 않는 요청입니다.')
    if (!expected) return err(400, 'INVALID_REQUEST', 'If-Match 헤더가 필요합니다.', {}, delayMs)
    if (!versionMatches) return err(409, 'CONCURRENT_MODIFICATION', '최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 내용을 불러온 뒤 다시 시도해 주세요.', {}, delayMs)
    const body = parseBody(rawData)
    if (!body || (body.expenseType !== 'FIXED' && body.expenseType !== 'VARIABLE') || typeof body.applyToSimilar !== 'boolean') {
      return err(400, 'INVALID_REQUEST', '지출 유형을 확인해 주세요.', {}, delayMs)
    }
    if (!classifiable(t)) return err(400, 'INVALID_REQUEST', '이 거래는 지출 유형을 확정할 수 없습니다.', {}, delayMs)
    const value = body.expenseType
    const targets = body.applyToSimilar ? all.filter((o) => classifiable(o) && normalizeDescription(o.description) === normalizeDescription(t.description)) : [t]
    let updated = 0
    for (const o of targets) {
      if (o.expenseType === value && o.isUserOverridden) continue
      o.expenseType = value
      o.isUserOverridden = true
      o.version += 1
      updated += 1
    }
    return lose('classify') ?? withEtag(t, 200, { updatedCount: updated, transaction: { ...t } }, delayMs)
  }

  if (scenario === 'notEditable' || !t.editable) {
    return err(409, 'TRANSACTION_NOT_EDITABLE', '파일로 가져온 거래는 수정하거나 삭제할 수 없습니다. 지출 유형은 변경할 수 있습니다.', {}, delayMs)
  }

  if (m === 'delete') {
    if (expected && !versionMatches) return err(409, 'CONCURRENT_MODIFICATION', '최신 데이터와 일치하지 않아 삭제할 수 없습니다. 최신 내용을 불러온 뒤 다시 시도해 주세요.', {}, delayMs)
    const failed = lose('delete')
    all.splice(all.indexOf(t), 1)
    return failed ?? { status: 204, delayMs }
  }

  if (m !== 'patch') return err(405, 'METHOD_NOT_ALLOWED', '지원하지 않는 요청입니다.')
  if (!expected) return err(400, 'INVALID_REQUEST', 'If-Match 헤더가 필요합니다.', {}, delayMs)
  const body = parseBody(rawData)
  if (!body || Object.keys(body).some((k) => !CREATE_FIELDS.includes(k))) return err(400, 'INVALID_REQUEST', '지원하지 않는 입력 항목이 있습니다.', {}, delayMs)
  if (!versionMatches) return err(409, 'CONCURRENT_MODIFICATION', '최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 내용을 불러온 뒤 다시 시도해 주세요.', {}, delayMs)
  if (scenario === 'saveValidation') return fieldErr([{ field: 'amount', reason: 'range', message: '금액은 1원 이상 999,999,999,999원 이하로 입력해 주세요.' }], delayMs)
  const errors = validateLedger(body, true, today)
  if (errors.length > 0) return fieldErr(errors, delayMs)
  const next: MockTx = { ...t }
  if ('transactedOn' in body) next.transactedOn = body.transactedOn as string
  if ('description' in body) next.description = (body.description as string).trim()
  if ('amount' in body) next.amount = body.amount as number
  if ('txType' in body) next.txType = body.txType as 'INCOME' | 'EXPENSE'
  if ('category' in body) next.category = body.category as string
  if ('accountName' in body) next.accountName = typeof body.accountName === 'string' && body.accountName.trim() !== '' ? body.accountName.trim() : null
  const changed = CREATE_FIELDS.some((f) => (next as unknown as Record<string, unknown>)[f] !== (t as unknown as Record<string, unknown>)[f])
  if (changed) {
    Object.assign(t, next, {
      version: t.version + 1,
      expenseType: next.txType === 'EXPENSE' ? 'UNCLASSIFIED' : null,
      classificationReason: null,
      isUserOverridden: false,
      isAnomaly: false,
      anomalyScore: null,
    })
    all.sort((a, b) => (a.transactedOn === b.transactedOn ? b.id - a.id : a.transactedOn < b.transactedOn ? 1 : -1))
  }
  return lose('update') ?? withEtag(t, 200, { ...t }, delayMs)
}
