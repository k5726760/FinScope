// 개발 전용 CSV 업로드 Mock(FINSCOPE_DEV_MOCK). API §4.1~§4.3의 모양만 흉내 내며 실제 연동 검증이 아니다. 파일 내용은 읽지 않는다.
// 전송 진행은 실제 네트워크가 없어 나눠서 흉내 낸 바이트다(운영 화면은 브라우저가 알려 준 실제 전송 바이트만 쓴다).
//
// 시나리오(window.__FINSCOPE_DEV_MOCK__.setMockScenario({ imports: ... })):
// - normal: 접수 → 처리 중 → 완료. 같은 파일(이름·크기)을 다시 올리면 200 duplicateOf
// - partial / warnings / mixed / manyRows(100건 초과) / allDuplicate / failedRate / noData: 결과 종류
// - stuck: 계속 처리 중(5분 상한 확인용) / slowUpload: 느린 전송 / noAnswer: 다 보낸 뒤 응답 없음(같은 키 재시도는 접수된 202)
// - inProgress·headerMismatch·tooMany·serverError: 접수 오류 / pollError·pollBusy·pollNotFound: 상태 확인 오류
// - pollBusyLong(503)·pollTooMany(429): 대기 60초(5분 상한과 겹치는지 확인용)
// 이력 시나리오({ importHistory: ... }): normal(지난 업로드 45건 + 이번에 올린 것, 20건씩) / empty / error / serverError / busy(503 15초) /
//   tooMany(429 15초) / moreError(다음 쪽만 실패) / moreBusy(다음 쪽만 503) / overlap(다음 쪽에 겹친 항목) / slow(3초)
// 올린 업로드는 메모리에만 두어 새로고침하면 사라진다. 새로고침·재진입 확인에는 첫 이력이 늘 처리 중인 mock.user-b.dev를 쓴다.
// (고정 데이터이므로 실제 업로드 이력이 서버에 남는지는 확인하지 못한다.)
import { kstToday } from '@/features/finance/kstDate'

export type MockImportScenario =
  | 'normal'
  | 'partial'
  | 'warnings'
  | 'mixed'
  | 'manyRows'
  | 'allDuplicate'
  | 'failedRate'
  | 'noData'
  | 'stuck'
  | 'slowUpload'
  | 'noAnswer'
  | 'inProgress'
  | 'headerMismatch'
  | 'tooMany'
  | 'serverError'
  | 'pollError'
  | 'pollBusy'
  | 'pollBusyLong'
  | 'pollTooMany'
  | 'pollNotFound'

export type MockImportHistoryScenario =
  | 'normal'
  | 'empty'
  | 'error'
  | 'serverError'
  | 'busy'
  | 'tooMany'
  | 'moreError'
  | 'moreBusy'
  | 'overlap'
  | 'slow'

export interface ImportMockReply {
  status: number
  data?: unknown
  headers?: Record<string, string>
  network?: boolean
  delayMs: number
  /** 전송 진행을 흉내 낼 때: 전체 바이트와 단계 사이 시간 */
  upload?: { total: number; stepMs: number }
}

interface MockImport {
  id: number
  token: string
  fileKey: string
  name: string
  sourceType: string
  rate: string | null
  scenario: MockImportScenario
  createdAt: number
}

let scenario: MockImportScenario = 'normal'
let historyScenario: MockImportHistoryScenario = 'normal'
let nextId = 101
const imports: MockImport[] = []
const byKey = new Map<string, number>()

export function setMockImportScenario(next: MockImportScenario): void {
  scenario = next
}

export function setMockImportHistoryScenario(next: MockImportHistoryScenario): void {
  historyScenario = next
}

const SEED_KINDS: MockImportScenario[] = ['normal', 'partial', 'warnings', 'failedRate', 'allDuplicate', 'mixed', 'manyRows', 'noData']
const SEED_NAMES = ['11월_카드이용내역.csv', '2026년_10월_우리가족_공동생활비_카드이용내역_최종수정본_statement_export_file.csv', 'personal_transactions.csv']

/** 지난 업로드(계정마다 다름). user-b의 첫 항목만 늘 처리 중이고 나머지는 끝난 상태다. */
function seeds(token: string): MockImport[] {
  const mine = token.includes('user-a')
  return Array.from({ length: mine ? 45 : 2 }, (_, i): MockImport => {
    const kaggle = mine && i % 3 === 2
    return {
      id: 45 - i,
      token,
      fileKey: `seed-${i}`,
      name: mine ? SEED_NAMES[i % 3]! : `다른계정_${i + 1}.csv`,
      sourceType: kaggle ? 'KAGGLE_SAMPLE' : 'DOMESTIC_CARD',
      rate: kaggle ? '1345' : null,
      scenario: mine ? SEED_KINDS[i % SEED_KINDS.length]! : token.includes('user-b') && i === 0 ? 'stuck' : 'normal',
      createdAt: Date.parse('2026-12-20T09:30:00+09:00') - i * 86_400_000,
    }
  })
}

/** 최근 업로드가 먼저 */
function owned(token: string): MockImport[] {
  const mine = imports.filter((m) => m.token === token).sort((a, b) => b.id - a.id)
  return historyScenario === 'empty' ? mine : [...mine, ...seeds(token)]
}

const BUSY = '서비스 상태를 확인할 수 없어 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.'

function historyPage(token: string, params: Record<string, unknown>): ImportMockReply {
  const more = typeof params.cursor === 'string'
  const s = historyScenario
  if (s === 'error' || (s === 'moreError' && more)) return { status: 0, network: true, delayMs: 200 }
  if (s === 'serverError') return err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
  if (s === 'busy' || (s === 'moreBusy' && more)) return err(503, 'SERVICE_STATUS_UNAVAILABLE', BUSY, { 'retry-after': '15' })
  if (s === 'tooMany') return err(429, 'TOO_MANY_REQUESTS', '요청이 많습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '15' })
  const all = owned(token)
  const limit = Number(params.limit ?? 20)
  const at = more ? all.findIndex((m) => m.id === Number(String(params.cursor).slice(5))) + 1 : 0
  const page = all.slice(s === 'overlap' && more ? Math.max(0, at - 3) : at, at + limit)
  const hasNext = at + limit < all.length
  const items = page.map((m) => {
    const v = view(m)
    delete v.failedRows
    delete v.warnings
    return v
  })
  return { status: 200, data: { items, nextCursor: hasNext ? `mock-${page[page.length - 1]!.id}` : null, hasNext }, delayMs: s === 'slow' ? 3000 : 200 }
}

function err(status: number, code: string, message: string, headers: Record<string, string> = {}): ImportMockReply {
  return { status, data: { code, message, timestamp: new Date().toISOString(), traceId: 'dev-mock-imports' }, headers, delayMs: 250 }
}

const REASONS = ['INVALID_DATE', 'INVALID_AMOUNT', 'MISSING_FIELD', 'AMOUNT_OUT_OF_RANGE', 'UNKNOWN_CATEGORY', 'CANCEL_FLAG_CONFLICT', 'NEW_SERVER_REASON']

/** 행 번호는 머리글을 뺀 레코드 순번이므로 전체 행 수를 넘지 않게 간격을 정한다. */
function rows(n: number, step = 7) {
  return Array.from({ length: n }, (_, i) => ({ row: 3 + i * step, reason: REASONS[i % REASONS.length]! }))
}

const WARNINGS = [
  { type: 'POSSIBLE_MANUAL_DUPLICATE', row: 52, transactionId: 901 },
  { type: 'REFUND_UNMATCHED', row: 40, reason: 'AMOUNT_MISMATCH' },
  { type: 'REFUND_UNMATCHED', row: 61, reason: 'ORIGINAL_NOT_FOUND' },
]

function statusOf(m: MockImport): string {
  const age = Date.now() - m.createdAt
  if (age < 1500) return 'PENDING'
  if (m.scenario === 'stuck' || age < 5000) return 'PROCESSING'
  return m.scenario === 'failedRate' || m.scenario === 'noData' ? 'FAILED' : 'COMPLETED'
}

function view(m: MockImport): Record<string, unknown> {
  const status = statusOf(m)
  const base = {
    importId: m.id,
    sourceType: m.sourceType,
    originalFilename: m.name,
    status,
    exchangeRate: m.rate,
    totalRows: null,
    insertedCount: 0,
    skippedDuplicateCount: 0,
    failedCount: 0,
    failedRows: [],
    periodStart: null,
    periodEnd: null,
    warnings: [],
    warningCount: 0,
    errorMessage: null,
    createdAt: new Date(m.createdAt).toISOString(),
    completedAt: null,
  }
  if (status === 'PENDING' || status === 'PROCESSING') return base
  const done = { ...base, completedAt: new Date(m.createdAt + 5000).toISOString() }
  if (m.scenario === 'noData') return { ...done, totalRows: 0, errorMessage: 'NO_DATA_ROWS' }
  if (m.scenario === 'failedRate') return { ...done, totalRows: 40, failedCount: 28, failedRows: rows(28, 1), errorMessage: 'FAILURE_RATE_EXCEEDED' }
  const period = { periodStart: '2026-10-01', periodEnd: kstToday() }
  if (m.scenario === 'allDuplicate') return { ...done, ...period, totalRows: 806, skippedDuplicateCount: 806 }
  const many = m.scenario === 'manyRows'
  const failed = many ? 1_204 : m.scenario === 'partial' ? 12 : m.scenario === 'mixed' ? 3 : 0
  const warned = many ? 130 : m.scenario === 'warnings' || m.scenario === 'mixed' ? 3 : 0
  const inserted = many ? 48_210 : 800 - failed
  return {
    ...done,
    ...period,
    totalRows: inserted + failed + 6,
    insertedCount: inserted,
    skippedDuplicateCount: 6,
    failedCount: failed,
    failedRows: rows(Math.min(100, failed), many ? 487 : 7),
    warnings: Array.from({ length: Math.min(100, warned) }, (_, i) => WARNINGS[i % 3]!),
    warningCount: warned,
  }
}

/** 업로드 접수·상태·이력 요청이면 응답을, 아니면 null. */
export function handleImportMock(
  method: string,
  url: string,
  data: unknown,
  idempotencyKey: string | undefined,
  token: string | null,
  emailVerified: boolean | null,
  maintenanceOn: boolean,
  params: Record<string, unknown> = {},
): ImportMockReply | null {
  const one = /^\/me\/imports\/(\d+)$/.exec(url)
  const isUpload = url === '/me/imports' && method.toLowerCase() === 'post'
  const isHistory = url === '/me/imports' && method.toLowerCase() === 'get'
  if (!one && !isUpload && !isHistory) return null
  if (token === null) return err(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
  if (maintenanceOn) return err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', { 'retry-after': '600' })
  if (!emailVerified) return err(403, 'EMAIL_NOT_VERIFIED', '이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.')

  if (isHistory) return historyPage(token, params)
  if (one) {
    const found = owned(token).find((m) => m.id === Number(one[1]))
    if (!found || scenario === 'pollNotFound') return err(404, 'RESOURCE_NOT_FOUND', '업로드 내역을 찾을 수 없습니다.')
    if (scenario === 'pollError') return { status: 0, network: true, delayMs: 150 }
    if (scenario === 'pollBusy') {
      return err(503, 'SERVICE_STATUS_UNAVAILABLE', '서비스 상태를 확인할 수 없어 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '10' })
    }
    if (scenario === 'pollBusyLong') {
      return err(503, 'SERVICE_STATUS_UNAVAILABLE', '서비스 상태를 확인할 수 없어 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '60' })
    }
    if (scenario === 'pollTooMany') return err(429, 'TOO_MANY_REQUESTS', '요청이 많습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '60' })
    return { status: 200, data: view(found), delayMs: 150 }
  }

  if (!(data instanceof FormData) || !idempotencyKey) return err(400, 'INVALID_REQUEST', '요청 식별 정보가 누락되었습니다. 다시 시도해 주세요.')
  const file = data.get('file')
  if (!(file instanceof File)) return err(400, 'INVALID_REQUEST', '업로드할 CSV 파일을 선택해 주세요.')
  const upload = { total: file.size + 420, stepMs: scenario === 'slowUpload' ? 900 : 90 }
  const accepted = (id: number): ImportMockReply => ({ status: 202, data: { importId: id, status: 'PENDING', duplicateOf: null }, delayMs: 300, upload })
  const replay = byKey.get(`${token}|${idempotencyKey}`)
  if (replay !== undefined) return accepted(replay)
  if (scenario === 'inProgress') return { ...err(409, 'IMPORT_IN_PROGRESS', '현재 다른 CSV 파일을 처리하고 있습니다. 완료 후 다시 시도해 주세요.'), upload }
  if (scenario === 'headerMismatch') return { ...err(400, 'INVALID_FILE_FORMAT', '선택한 데이터 유형과 CSV 파일의 형식이 일치하지 않습니다.'), upload }
  if (scenario === 'tooMany') return { ...err(429, 'TOO_MANY_REQUESTS', '요청이 많습니다. 잠시 후 다시 시도해 주세요.', { 'retry-after': '15' }), upload }
  if (scenario === 'serverError') return { ...err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'), upload }
  const fileKey = `${file.name}|${file.size}`
  const same = imports.find((m) => m.token === token && m.fileKey === fileKey && statusOf(m) === 'COMPLETED')
  if (same) return { status: 200, data: { importId: same.id, status: 'COMPLETED', duplicateOf: same.id }, delayMs: 300, upload }
  const rate = data.get('exchangeRate')
  const id = nextId++
  imports.push({
    id,
    token,
    fileKey,
    name: file.name,
    sourceType: String(data.get('sourceType')),
    rate: typeof rate === 'string' ? rate : null,
    scenario,
    // 접수는 전송이 끝난 때다(응답 지연은 install.ts가 뒤에 넣는다).
    createdAt: Date.now() + upload.stepMs * 10 + 300,
  })
  byKey.set(`${token}|${idempotencyKey}`, id)
  if (scenario === 'noAnswer') return { status: 0, network: true, delayMs: 400, upload }
  return accepted(id)
}
