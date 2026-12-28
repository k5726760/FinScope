// 개발 전용 재무 프로필 Mock(FINSCOPE_DEV_MOCK). 실제 백엔드 계약(API §3, ProfileService)의 상태·code·field·ETag를 흉내 낼 뿐이며 실제 연동 검증이 아니다.
// 값은 모두 가짜다. monthlyIncome·staleBalance는 서버 계산값 자리를 채우는 개발용 값이며 화면은 monthlyIncome을 쓰지 않는다.
//
// 화면 확인용 시나리오(window.__FINSCOPE_DEV_MOCK__.setMockScenario({ finance: ... })):
// - normal: 기본. mock.user-a.dev = MONTHLY 등록됨, mock.user-b.dev = 미등록(404), mock.admin.dev = IRREGULAR(잔액 기준일 35일 초과)
// - slow: 조회·저장 2.5초 지연 / loadError: 조회 네트워크 오류 / saveNetwork: 저장 네트워크 오류
// - busy: 저장 503 RESOURCE_BUSY(Retry-After 5) / tooMany: 저장 429(Retry-After 120) / serverError: 저장 500
// - conflict: 다음 저장 직전에 "다른 탭"이 먼저 저장한 것처럼 버전을 올린다(→ 409, 한 번만)
// - serverField: 다음 저장을 서버 400 필드 오류(현재 잔액)로 돌려준다(한 번만)
// - createRace: 미등록 계정의 다음 최초 등록 직전에 "다른 탭"이 먼저 등록한 것처럼 프로필을 만든다(→ 서버 계약대로
//   If-Match 없는 PUT은 400 INVALID_REQUEST + errors[].field "If-Match", 한 번만). 이미 등록된 계정에는 영향 없음
import type { PayCycle, ProfileResponse, WorkDay } from '@/api/types'
import { kstToday } from '@/features/finance/kstDate'

/** Mock 응답 모양(authMocks의 MockReply와 같은 필드). 테스트 타입 검사 범위를 이 파일로 한정하려고 따로 둔다. */
export interface MockReply {
  status: number
  data?: unknown
  headers?: Record<string, string>
  network?: boolean
}

export type MockFinanceScenario = 'normal' | 'slow' | 'loadError' | 'saveNetwork' | 'busy' | 'tooMany' | 'serverError' | 'conflict' | 'serverField' | 'createRace'

interface StoredProfile {
  version: number
  data: Omit<ProfileResponse, 'staleBalance' | 'updatedAt'>
  updatedAt: string
}

const store = new Map<string, StoredProfile>()
let scenario: MockFinanceScenario = 'normal'

const MAX = 999_999_999_999
const CYCLES: PayCycle[] = ['MONTHLY', 'BIWEEKLY', 'WEEKLY', 'DAILY', 'NONE', 'IRREGULAR']
const DAYS: WorkDay[] = ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN']
const FIELDS = ['currentBalance', 'balanceAsOf', 'payCycle', 'payAmount', 'payday', 'payAnchorDate', 'targetSavings', 'workDays', 'expectedMonthlyIncome'] as const
type Field = (typeof FIELDS)[number]
const LABEL: Record<(typeof FIELDS)[number], string> = {
  currentBalance: '현재 잔액',
  balanceAsOf: '잔액 기준일',
  payCycle: '지급 주기',
  payAmount: '회당 지급액',
  payday: '지급일',
  payAnchorDate: '기준 지급일',
  workDays: '근무 요일',
  expectedMonthlyIncome: '예상 월 소득',
  targetSavings: '목표 저축액',
}
const CYCLE_NAME: Record<PayCycle, string> = {
  MONTHLY: '매월 지급',
  BIWEEKLY: '2주마다 지급',
  WEEKLY: '매주 지급',
  DAILY: '근무일마다 지급',
  NONE: '정기 소득 없음',
  IRREGULAR: '비정기 소득',
}

function nowIso(): string {
  return new Date().toISOString().replace('Z', '+00:00')
}

function daysBefore(date: string, days: number): string {
  const [y = 0, m = 0, d = 0] = date.split('-').map(Number)
  const t = new Date(Date.UTC(y, m - 1, d - days))
  return t.toISOString().slice(0, 10)
}

/** 개발용 초기 데이터(가짜 값). */
export function seedFinanceMocks(): void {
  store.clear()
  const today = kstToday()
  store.set('mock.user-a.dev', {
    version: 3,
    updatedAt: nowIso(),
    data: {
      currentBalance: 5_000_000,
      balanceAsOf: daysBefore(today, 2),
      payCycle: 'MONTHLY',
      payAmount: 2_500_000,
      payday: 25,
      payAnchorDate: null,
      targetSavings: 300_000,
      monthlyIncome: 2_500_000,
      workDays: null,
      expectedMonthlyIncome: null,
    },
  })
  store.set('mock.admin.dev', {
    version: 1,
    updatedAt: nowIso(),
    data: {
      currentBalance: 1_200_000,
      balanceAsOf: daysBefore(today, 40),
      payCycle: 'IRREGULAR',
      payAmount: 0,
      payday: null,
      payAnchorDate: null,
      targetSavings: 0,
      monthlyIncome: 0,
      workDays: null,
      expectedMonthlyIncome: 0,
    },
  })
}
seedFinanceMocks()

/** 같은 가짜 계정의 재무 프로필(분석 Mock이 잔액·기준일·소득을 맞춰 쓴다). 미등록이면 null. */
export function mockProfileOf(token: string): ProfileResponse | null {
  const p = store.get(token)
  return p ? view(p) : null
}

export function setMockFinanceScenario(next: MockFinanceScenario): void {
  scenario = next
}

function err(status: number, code: string, message: string, extra: Record<string, unknown> = {}, headers: Record<string, string> = {}): MockReply {
  return { status, data: { code, message, timestamp: nowIso(), traceId: 'dev-mock-finance', ...extra }, headers }
}

function fieldErr(field: string, reason: string, message: string): MockReply {
  return err(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', { errors: [{ field, reason, message }] })
}

function josa(word: string, a: string, b: string): string {
  const last = word.charCodeAt(word.length - 1)
  if (last < 0xac00 || last > 0xd7a3) return word + a
  return word + ((last - 0xac00) % 28 === 0 ? b : a)
}

function view(p: StoredProfile): ProfileResponse {
  const stale = p.data.balanceAsOf < daysBefore(kstToday(), 35)
  return { ...p.data, staleBalance: stale, updatedAt: p.updatedAt }
}

function isAmount(v: unknown): v is number {
  return typeof v === 'number' && Number.isInteger(v) && v >= 0 && v <= MAX
}

/** 서버 ProfileService와 같은 순서로 검사한다(형식·범위 → 필수 → 넣을 수 없는 값 → 0이어야 하는 금액 → 미래 날짜). */
function validate(body: Record<string, unknown>): MockReply | null {
  for (const k of Object.keys(body)) if (!(FIELDS as readonly string[]).includes(k)) return fieldErr(k, 'unsupported field', '이 요청에서 지원하지 않는 입력 항목입니다.')
  for (const k of ['currentBalance', 'payAmount', 'targetSavings', 'expectedMonthlyIncome'] as const) {
    const v = body[k]
    if (v !== null && v !== undefined && !isAmount(v)) {
      return fieldErr(k, 'must be between 0 and 999999999999', `${josa(LABEL[k], '은', '는')} 0원 이상 999,999,999,999원 이하로 입력해 주세요.`)
    }
  }
  for (const k of ['currentBalance', 'balanceAsOf', 'payCycle', 'payAmount'] as const) {
    if (body[k] === null || body[k] === undefined) return fieldErr(k, 'must not be null', `${josa(LABEL[k], '을', '를')} 입력해 주세요.`)
  }
  const cycle = body.payCycle as PayCycle
  if (!CYCLES.includes(cycle)) return fieldErr('payCycle', 'must be MONTHLY or BIWEEKLY', '지급 주기는 매월 지급, 2주마다 지급, 매주 지급, 근무일마다 지급, 정기 소득 없음, 비정기 소득 중 하나를 선택해 주세요.')
  const need = (f: Field) => fieldErr(f, 'required for payCycle', `지급 주기가 ${CYCLE_NAME[cycle]}이면 ${josa(LABEL[f], '을', '를')} 입력해 주세요.`)
  const empty = (f: Field) => fieldErr(f, 'must be null for payCycle', `지급 주기가 ${CYCLE_NAME[cycle]}이면 ${josa(LABEL[f], '을', '를')} 비워 주세요.`)
  if (cycle === 'MONTHLY' && (typeof body.payday !== 'number' || body.payday < 1 || body.payday > 28)) return need('payday')
  if ((cycle === 'BIWEEKLY' || cycle === 'WEEKLY') && typeof body.payAnchorDate !== 'string') return need('payAnchorDate')
  if (cycle === 'DAILY') {
    const wd = body.workDays
    if (!Array.isArray(wd) || wd.length === 0 || wd.length > 7 || new Set(wd).size !== wd.length || !wd.every((d) => DAYS.includes(d as WorkDay))) {
      return fieldErr('workDays', 'invalid work days', '근무 요일은 MON, TUE, WED, THU, FRI, SAT, SUN 중에서 겹치지 않게 1~7개를 선택해 주세요.')
    }
  }
  if (cycle !== 'MONTHLY' && body.payday !== null && body.payday !== undefined) return empty('payday')
  if (cycle !== 'BIWEEKLY' && cycle !== 'WEEKLY' && body.payAnchorDate !== null && body.payAnchorDate !== undefined) return empty('payAnchorDate')
  if (cycle !== 'DAILY' && body.workDays !== null && body.workDays !== undefined) return empty('workDays')
  if (cycle !== 'IRREGULAR' && body.expectedMonthlyIncome !== null && body.expectedMonthlyIncome !== undefined) return empty('expectedMonthlyIncome')
  if ((cycle === 'NONE' || cycle === 'IRREGULAR') && body.payAmount !== 0) {
    return fieldErr('payAmount', 'must be 0 for payCycle', `지급 주기가 ${CYCLE_NAME[cycle]}이면 ${josa(LABEL.payAmount, '을', '를')} 0으로 입력해 주세요.`)
  }
  if (typeof body.balanceAsOf !== 'string' || body.balanceAsOf > kstToday()) {
    return fieldErr('balanceAsOf', 'must not be in the future', '잔액 기준일은 오늘(한국 시간) 또는 그 이전 날짜로 입력해 주세요.')
  }
  return null
}

function sameData(a: StoredProfile['data'], b: StoredProfile['data']): boolean {
  return JSON.stringify(a) === JSON.stringify(b)
}

export interface FinanceMockReply extends MockReply {
  delayMs: number
}

/** 재무 프로필 API면 응답을, 아니면 null. token = 인증 헤더의 가짜 토큰(검증된 계정만). */
export function handleFinanceMock(
  method: string,
  url: string,
  rawData: unknown,
  headers: Record<string, unknown>,
  token: string | null,
  emailVerified: boolean | null,
  maintenanceOn: boolean,
): FinanceMockReply | null {
  if (url !== '/me/financial-profile') return null
  const m = method.toLowerCase()
  const delayMs = scenario === 'slow' ? 2500 : 350
  const reply = (r: MockReply): FinanceMockReply => ({ ...r, delayMs })
  if (token === null || emailVerified === null) return reply(err(401, 'UNAUTHORIZED', '로그인이 필요합니다.'))
  if (maintenanceOn) return reply(err(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', {}, { 'retry-after': '600' }))
  if (!emailVerified) return reply(err(403, 'EMAIL_NOT_VERIFIED', '이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.'))

  if (m === 'get') {
    if (scenario === 'loadError') return reply({ status: 0, network: true })
    const p = store.get(token)
    if (!p) return reply(err(404, 'RESOURCE_NOT_FOUND', '등록된 재무 프로필이 없습니다.'))
    return reply({ status: 200, data: view(p), headers: { etag: `"${p.version}"` } })
  }
  if (m !== 'put') return reply(err(405, 'METHOD_NOT_ALLOWED', '지원하지 않는 요청입니다.'))

  if (scenario === 'saveNetwork') return reply({ status: 0, network: true })
  if (scenario === 'busy') return reply(err(503, 'RESOURCE_BUSY', '다른 작업이 진행 중이라 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', {}, { 'retry-after': '5' }))
  if (scenario === 'tooMany') return reply(err(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', {}, { 'retry-after': '120' }))
  if (scenario === 'serverError') return reply(err(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'))
  if (scenario === 'serverField') {
    scenario = 'normal'
    return reply(fieldErr('currentBalance', 'must be between 0 and 999999999999', '현재 잔액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.'))
  }

  if (scenario === 'createRace' && !store.has(token)) {
    // 다른 탭이 먼저 최초 등록한 상황(가짜 값).
    scenario = 'normal'
    store.set(token, {
      version: 0,
      updatedAt: nowIso(),
      data: {
        currentBalance: 800_000,
        balanceAsOf: daysBefore(kstToday(), 1),
        payCycle: 'NONE',
        payAmount: 0,
        payday: null,
        payAnchorDate: null,
        targetSavings: 0,
        monthlyIncome: 0,
        workDays: null,
        expectedMonthlyIncome: null,
      },
    })
  }
  const existing = store.get(token)
  if (scenario === 'conflict' && existing) {
    // 다른 탭이 먼저 저장한 상황: 값과 버전을 바꿔 둔다.
    scenario = 'normal'
    existing.version += 1
    existing.data = { ...existing.data, currentBalance: existing.data.currentBalance + 100_000 }
    existing.updatedAt = nowIso()
  }
  let body: Record<string, unknown>
  try {
    body = (typeof rawData === 'string' ? JSON.parse(rawData) : rawData) as Record<string, unknown>
  } catch {
    return reply(err(400, 'INVALID_REQUEST', '요청 본문은 JSON 객체({ ... })로 보내 주세요.'))
  }
  if (typeof body !== 'object' || body === null || Array.isArray(body)) return reply(err(400, 'INVALID_REQUEST', '요청 본문은 JSON 객체({ ... })로 보내 주세요.'))
  const invalid = validate(body)
  if (invalid) return reply(invalid)

  const ifMatch = typeof headers['If-Match'] === 'string' ? (headers['If-Match'] as string) : null
  const cycle = body.payCycle as PayCycle
  const next: StoredProfile['data'] = {
    currentBalance: body.currentBalance as number,
    balanceAsOf: body.balanceAsOf as string,
    payCycle: cycle,
    payAmount: body.payAmount as number,
    payday: (body.payday as number | null) ?? null,
    payAnchorDate: (body.payAnchorDate as string | null) ?? null,
    targetSavings: (body.targetSavings as number | null) ?? 0,
    monthlyIncome: cycle === 'MONTHLY' ? (body.payAmount as number) : 0, // 개발용 자리값(서버 계산을 흉내 내지 않음)
    workDays: cycle === 'DAILY' ? DAYS.filter((d) => (body.workDays as WorkDay[]).includes(d)) : null,
    expectedMonthlyIncome: (body.expectedMonthlyIncome as number | null) ?? null,
  }
  if (!existing) {
    if (ifMatch !== null) return reply(err(409, 'CONCURRENT_MODIFICATION', '최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.'))
    const created: StoredProfile = { version: 0, data: next, updatedAt: nowIso() }
    store.set(token, created)
    return reply({ status: 201, data: view(created), headers: { etag: '"0"' } })
  }
  if (ifMatch === null) {
    return reply(err(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', { errors: [{ field: 'If-Match', reason: 'required header is missing' }] }))
  }
  if (ifMatch !== `"${existing.version}"`) return reply(err(409, 'CONCURRENT_MODIFICATION', '최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.'))
  if (!sameData(existing.data, next)) {
    existing.data = next
    existing.version += 1
    existing.updatedAt = nowIso()
  }
  return reply({ status: 200, data: view(existing), headers: { etag: `"${existing.version}"` } })
}
