// 서버 응답 타입(API.md 기준). 필드를 추측해 더하지 않는다.

export type Role = 'ROLE_USER' | 'ROLE_ADMIN'

/** GET /api/v1/me (API §2.4, PX X1, PY Y1·Y2) */
export interface MeResponse {
  userId: number
  email: string
  createdAt: string
  role: Role
  emailVerified: boolean
  nickname: string | null
  hasProfileImage: boolean
  profileImageUpdatedAt: string | null
}

export type ServiceMode = 'ON' | 'OFF' | 'UNKNOWN'

/** GET /api/v1/service-status (API §9) */
export interface ServiceStatusResponse {
  mode: ServiceMode
  message: string | null
  expectedEndAt: string | null
  checkedAt: string | null
}

/** GET /api/v1/notices 항목·GET /api/v1/notices/{id} (API §9.4). 시각은 KST 초 단위. title·body는 일반 텍스트 */
export interface NoticeView {
  id: number
  title: string
  body: string
  pinned: boolean
  publishedAt: string
  publishStartsAt: string | null
  publishEndsAt: string | null
  updatedAt: string
}

/** GET /api/v1/notices (API §9.4). pinned는 첫 페이지(cursor 없음)에만 있고 그 밖 페이지는 [] */
export interface NoticePage {
  pinned: NoticeView[]
  items: NoticeView[]
  nextCursor: string | null
  hasNext: boolean
}

/** GET /api/v1/maintenance 항목 (API §9.4) */
export interface MaintenanceWindowView {
  id: number
  title: string
  body: string
  scheduledStartAt: string
  scheduledEndAt: string
}

/** GET /api/v1/maintenance (API §9.4). current: 시작 ≤ 지금 < 종료, upcoming: 시작 > 지금. 둘 다 SCHEDULED, 시작 시각·id 순 */
export interface MaintenanceView {
  current: MaintenanceWindowView[]
  upcoming: MaintenanceWindowView[]
}

/** POST /api/v1/auth/login 200 (API §2.4). accessToken은 로그·화면에 남기지 않는다 */
export interface LoginResponse {
  accessToken: string
  tokenType: string
  expiresIn: number
}

/** POST /api/v1/auth/signup 201 (API §2.4). 응답 3필드 그대로 */
export interface SignupResponse {
  userId: number
  email: string
  createdAt: string
}

/** 202 안내 본문(재설정 요청·인증 메일 재요청, API §9.2). message는 서버 문구 그대로 보여 준다 */
export interface AcceptedMessage {
  message: string
}

/** 소득 유형(payCycle, API §3·§5, PX X11·X12). 요청·응답 값은 영문 그대로 */
export type PayCycle = 'MONTHLY' | 'BIWEEKLY' | 'WEEKLY' | 'DAILY' | 'NONE' | 'IRREGULAR'

/** 근무 요일 코드(DAILY 전용). 서버는 월→일 순서로 돌려준다 */
export type WorkDay = 'MON' | 'TUE' | 'WED' | 'THU' | 'FRI' | 'SAT' | 'SUN'

/** GET·PUT /api/v1/me/financial-profile 응답 (API §3). 금액은 원 단위 정수, 날짜는 "YYYY-MM-DD" */
export interface ProfileResponse {
  currentBalance: number
  balanceAsOf: string
  payCycle: PayCycle
  payAmount: number
  payday: number | null
  payAnchorDate: string | null
  targetSavings: number
  /** 서버 계산값(표시하지 않으면 쓰지 않는다). 화면에서 계산하지 않는다 */
  monthlyIncome: number
  staleBalance: boolean
  updatedAt: string
  workDays: WorkDay[] | null
  expectedMonthlyIncome: number | null
}

/** PUT /api/v1/me/financial-profile 요청 (전체 교체). 쓰지 않는 필드도 null로 명시해 보낸다(API §1.2) */
export interface ProfileRequest {
  currentBalance: number
  balanceAsOf: string
  payCycle: PayCycle
  payAmount: number
  payday: number | null
  payAnchorDate: string | null
  targetSavings: number | null
  workDays: WorkDay[] | null
  expectedMonthlyIncome: number | null
}

/** 거래 한 건 (API §4.4, 백엔드 TransactionView). 금액은 원 단위 정수, 날짜는 "YYYY-MM-DD". 상태값은 서버 문자열 그대로 둔다(모르는 값도 추측하지 않음) */
export interface TransactionItem {
  id: number
  transactedOn: string
  description: string
  amount: number
  /** INCOME | EXPENSE (그 밖의 값은 화면이 부호·색을 정하지 않는다) */
  txType: string
  /** NORMAL | REFUND */
  entryKind: string
  category: string
  accountName: string | null
  /** CSV | MANUAL */
  source: string
  /** FIXED | VARIABLE | UNCLASSIFIED, 수입·카드대금·취소 행은 null */
  expenseType: string | null
  isExcluded: boolean
  /** CARD_PAYMENT | REFUND_MATCHED | REFUND_UNMATCHED | null */
  exclusionReason: string | null
  isAnomaly: boolean
  editable: boolean
  version: number
}

/** 커서 페이지 (API §1.6) */
export interface CursorPage<T> {
  items: T[]
  nextCursor: string | null
  hasNext: boolean
}

/** 소비 요약 기간 (API §5.6) */
export type SpendingPeriod = 'THIS_MONTH' | 'LAST_MONTH' | 'LAST_3_MONTHS' | 'LAST_6_MONTHS'

/** GET /api/v1/me/spending/summary 중 거래 내역 화면이 쓰는 필드 (API §5.6). 합계는 서버 값만 */
export interface SpendingSummary {
  period: SpendingPeriod
  from: string
  to: string
  today: string
  incomeTotal: number
  totalSpent: number
  netAmount: number
  analysisPending: boolean
  computedAt: string
}

/** GET /api/v1/categories 항목 (API §4.5). 표시는 displayName, 요청 값은 code */
export interface CategoryItem {
  code: string
  displayName: string | null
}

/** GET /api/v1/me/transactions/{id} 등 거래 한 건 응답 중 상세 화면이 더 쓰는 필드 (API §4.4, 백엔드 TransactionView). 외화 원금액은 10진수 문자열 그대로 */
export interface TransactionDetail extends TransactionItem {
  isUserOverridden: boolean
  originalAmount: string | null
  originalCurrency: string | null
}

/** POST /api/v1/me/transactions 요청 (API §4.4). 원화 원 단위 정수, 날짜 "YYYY-MM-DD" */
export interface CreateTransactionBody {
  transactedOn: string
  description: string
  amount: number
  txType: 'INCOME' | 'EXPENSE'
  category: string
  accountName: string | null
}

/** PATCH /api/v1/me/transactions/{id} 요청: 바꾼 필드만 (API §4.4). accountName만 null로 지울 수 있다 */
export type TransactionPatch = Partial<CreateTransactionBody>

/** CSV 데이터 유형 (API §4.1) */
export type ImportSourceType = 'KAGGLE_SAMPLE' | 'DOMESTIC_CARD'

/** 업로드 처리 상태 (API §4.2). PENDING = 접수됨, PROCESSING = 서버 처리 중 */
export type ImportStatus = 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED'

export interface ImportFailedRow {
  /** 머리글을 뺀 CSV 레코드 순번(1부터). 파일의 물리적인 줄 번호가 아니다 */
  row: number
  reason: string
}

export interface ImportWarning {
  type: string
  row: number
  reason: string | null
}

/** 업로드 이력 항목 GET /api/v1/me/imports (API §4.3). 상세에서 failedRows·warnings를 뺀 요약 */
export interface ImportSummary {
  importId: number
  sourceType: string
  originalFilename: string
  status: ImportStatus
  exchangeRate: string | null
  totalRows: number | null
  insertedCount: number
  skippedDuplicateCount: number
  failedCount: number
  periodStart: string | null
  periodEnd: string | null
  warningCount: number
  errorMessage: string | null
  createdAt: string
  completedAt: string | null
}

/** GET /api/v1/me/imports/{importId} (API §4.2). failedRows·warnings는 최대 100건, 전체 수는 failedCount·warningCount */
export interface ImportDetail extends ImportSummary {
  failedRows: ImportFailedRow[]
  warnings: ImportWarning[]
}

// ── P7-6B 홈 대시보드 조회 (API §5.0·§5.2·§5.6·§5.8). 값은 서버가 준 그대로이고 화면에서 새로 계산하지 않는다 ──

/** 공통 예측 품질 객체 (API §5.0, 백엔드 ForecastQualityView) */
export interface ForecastQuality {
  source: 'ANALYTICS' | 'SNAPSHOT' | 'SIMPLE_AVERAGE'
  /** ANALYTICS면 null */
  fallbackReason: 'ANALYTICS_OUTAGE' | 'INPUT_LIMIT' | null
  degraded: boolean
  lowConfidence: boolean
  dailyAverageScope: 'VARIABLE_ONLY' | 'TOTAL_EXPENSE'
  /** 요청 대상 월(잔액 기준일이 속한 달) "YYYY-MM" */
  targetMonth: string
  resultTargetMonth: string
  /** 직전 달 스냅샷을 썼을 때만 그 달 */
  snapshotMonth: string | null
  dataAsOfDate: string
  /** 스냅샷 생성 시각. SNAPSHOT이 아니면 null */
  generatedAt: string | null
  computedAt: string
  /** UNRESOLVED = 해결되지 않은 분석 실패가 있음(결과는 표시한다) */
  analysisIntegrity: 'OK' | 'UNRESOLVED'
  forecastRefreshFailed: boolean
}

export type RunwayStatus = 'SUSTAINABLE' | 'CASH_SHORTAGE' | 'DEPLETING'

export interface MonthlyBalance {
  month: string
  endBalance: number
}

/** GET /api/v1/me/runway (API §5.2). 상태별 null 규칙은 SPEC §3.D "상태별 반환 값" */
export interface RunwayResponse {
  status: RunwayStatus
  monthlyIncome: number
  longTermMonthlyExpense: number
  netCashflow: number
  startDate: string
  depletionDate: string | null
  depletionMonth: string | null
  depletesBeyondHorizon: boolean
  shortageDate: string | null
  minBalance: number
  recoveryDate: string | null
  runwayDays: number | null
  /** 소수 첫째 자리 10진수 문자열 그대로 */
  runwayMonths: string | null
  /** 잔액 기준일이 속한 달부터 정확히 60개 */
  monthlyBalances: MonthlyBalance[]
  forecast: ForecastQuality
  staleBalance: boolean
  incomeBasis: 'CONFIRMED'
  expectedMonthlyIncome: number | null
  expectedNetCashflow: number | null
}

/** 런웨이 계산 결과만(소득 시뮬레이션의 newRunway, API §5.4). 예측 품질과 예상 소득은 여기에 없다 */
export type RunwayResult = Omit<RunwayResponse, 'forecast' | 'staleBalance' | 'incomeBasis' | 'expectedMonthlyIncome' | 'expectedNetCashflow'>

export interface FixedExpense {
  name: string
  amount: number
  billingDay: number
}

/** GET /api/v1/me/forecast (API §5.1). 화면이 쓰는 필드만 옮긴다. 일평균은 10진수 문자열 그대로 */
export interface ForecastResponse {
  /** 이번 달 결과가 아니면(직전 달 스냅샷) null */
  predictedMonthlyExpense: number | null
  longTermMonthlyExpense: number
  /** false면 고정비를 구분할 수 없다(빈 일정이 0원을 뜻하지 않는다) */
  fixedBreakdownAvailable: boolean
  fixedMonthlyTotal: number | null
  fixedSchedule: FixedExpense[]
  variableDailyAverage: string | null
  totalDailyAverage: string | null
  quality: ForecastQuality
}

export type IncomeChangeType = 'UNCHANGED' | 'STOPPED' | 'INCREASE' | 'DECREASE'
export type SavingsStatus = 'NO_TARGET' | 'ACHIEVABLE' | 'NOT_ACHIEVABLE'

/** POST /api/v1/me/income-simulations 요청 (API §5.4). 유형을 바꾸지 않으면 지급 일정 필드를 보내지 않는다 */
export interface IncomeSimulationRequest {
  requestedMonthlyIncome: number
  /** null = 0원 */
  targetSavings: number | null
  payCycle?: PayCycle
  payday?: number
  payAnchorDate?: string
  workDays?: WorkDay[]
}

/** POST /api/v1/me/income-simulations 응답 (API §5.4). 저장하지 않는 계산 결과 */
export interface IncomeSimulationResponse {
  currentMonthlyIncome: number
  requestedMonthlyIncome: number
  /** 지급 주기에 맞춰 실제로 적용한 월 소득. 요청 값보다 조금 작을 수 있다 */
  effectiveMonthlyIncome: number
  simulatedPayAmount: number
  changeType: IncomeChangeType
  incomeChange: number
  currentNetCashflow: number
  newNetCashflow: number
  existingDeficit: number
  newMonthlyDeficit: number
  targetSavings: number
  savingsStatus: SavingsStatus
  savingsShortfall: number
  monthlySurplusAfterSavings: number
  requiredExpenseReduction: { toBreakEven: number; toMeetSavings: number }
  /** 소득이 늘어난 부분에서만 나온다. 유지·감소면 0 */
  extraMonthlyBudget: number
  extraDailyBudget: number
  newRunway: RunwayResult
  forecast: ForecastQuality
  staleBalance: boolean
  /** 비정기 소득일 때만. 계산에 쓰지 않는 참고값 */
  expectedMonthlyIncome: number | null
}

export interface DailyBudgetDay {
  date: string
  variableSpent: number
  /** 음수 = 초과액. 예산이 null이면 null */
  remaining: number | null
  exceeded: boolean | null
}

/** GET /api/v1/me/budget/daily (API §5.8) */
export interface DailyBudgetResponse {
  /** 예산 기준일(잔액 기준일). today와 다를 수 있다 */
  analysisDate: string
  today: string
  targetMonth: string
  /** 계산할 수 없으면 null(0원과 다름) */
  dailyBudget: number | null
  budgetBasis: 'CONFIRMED' | 'EXPECTED_INCOME'
  /** analysisDate − 6일부터 analysisDate까지 오름차순 7일 */
  days: DailyBudgetDay[]
  staleBalance: boolean
  forecast: ForecastQuality
}

export interface SpendingCategory {
  category: string
  displayName: string | null
  amount: number
  /** 소수 둘째 자리 백분율 문자열 그대로 */
  share: string
  count: number
}

export interface SpendingMonth {
  month: string
  totalSpent: number
  /** 아직 끝나지 않은 달 */
  partial: boolean
}

/** 이상 지출 1건 (API §5.7). baselineStatus가 AVAILABLE이 아니면 평소 금액과 비교할 값이 null이다(0원이 아님) */
export interface SpendingAnomaly {
  transactionId: number
  transactedOn: string
  description: string
  category: string
  displayName: string | null
  amount: number
  /** 새 값이 생겨도 화면이 멈추지 않게 문자열로 두고, 모르는 값은 "확인할 수 없음"으로 보여 준다(명세 §6.7) */
  baselineStatus: string
  baselineAverage: string | null
  /** 금액 − 평소 평균(원 단위, 서버 계산) */
  excessAmount: number | null
}

/** GET /api/v1/me/spending/anomalies */
export interface SpendingAnomalyPage extends CursorPage<SpendingAnomaly> {
  period: SpendingPeriod
  from: string
  to: string
  analysisPending: boolean
  analysisIntegrity: 'OK' | 'UNRESOLVED'
}

/** GET /api/v1/me/spending/summary 전체 (API §5.6). 거래 내역 화면은 위 SpendingSummary만 쓴다 */
export interface SpendingOverview extends SpendingSummary {
  fixedSpent: number
  variableSpent: number
  unclassifiedSpent: number
  anomalySpent: number
  anomalyCount: number
  /** 서버 정렬(금액 내림차순) 그대로 */
  categories: SpendingCategory[]
  /** 종료 월을 포함한 최근 6개월 */
  monthlyTrend: SpendingMonth[]
  observedDays: number
  periodDays: number
  analysisIntegrity: 'OK' | 'UNRESOLVED'
}

/** 알림 종류 (API §6). 모르는 값은 계약 위반으로 본다 */
export type AlertType = 'ANOMALY_DETECTED' | 'DAILY_BUDGET_EXCEEDED'

interface AlertBase {
  id: number
  alertDate: string
  isRead: boolean
  createdAt: string
}

/** 이상 지출 알림. message는 화면에서 쓰지 않으므로 받지 않는다(문장은 category·amount로 만든다, API §6) */
export interface AnomalyAlert extends AlertBase {
  alertType: 'ANOMALY_DETECTED'
  transactionId: number
  payload: { amount: number; anomalyScore: string | null; category: string | null }
  transactionState: 'ACTIVE' | 'REFUNDED' | 'DELETED'
}

/** 일일 예산 초과 알림. 연결된 거래가 없다 */
export interface BudgetAlert extends AlertBase {
  alertType: 'DAILY_BUDGET_EXCEEDED'
  payload: { spent: number; budget: number; over: number; budgetBasis: 'CONFIRMED' | 'EXPECTED_INCOME' }
}

/** GET /api/v1/me/alerts 항목 */
export type AlertItem = AnomalyAlert | BudgetAlert

/** GET /api/v1/admin/users/{userId}: 권한 부여 전 확인하는 네 값 */
export interface AdminUser {
  userId: number
  email: string
  role: 'ROLE_ADMIN' | 'ROLE_USER'
  emailVerified: boolean
}

/** GET /api/v1/admin/admins 항목 (API §9.3) */
export interface AdminMember {
  userId: number
  email: string
  nickname: string | null
  grantedAt: string | null
}

/** GET /api/v1/admin/audit-logs 항목. action·targetType은 서버 문자열 그대로 둔다(모르는 값도 숨기지 않음) */
export interface AuditLog {
  id: number
  actorUserId: number | null
  action: string
  targetType: string
  targetId: number | null
  detail: Record<string, unknown> | null
  createdAt: string
}

/** GET /api/v1/admin/ops/summary */
export interface OpsSummary {
  userCount: number
  outboxStatusCounts: Record<'PENDING' | 'PROCESSING' | 'PUBLISHED' | 'DEAD', number>
  deadCount: number
  importStatusCounts: Record<'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED', number>
  serviceMode: ServiceMode
}

/** 관리자 공지 (API §9.4) */
export interface AdminNotice {
  id: number
  title: string
  body: string
  status: 'DRAFT' | 'PUBLISHED'
  pinned: boolean
  publishedAt: string | null
  publishStartsAt: string | null
  publishEndsAt: string | null
  createdAt: string
  updatedAt: string
  version: number
}

export interface NoticeBody {
  title: string
  body: string
  pinned: boolean
  publishStartsAt: string | null
  publishEndsAt: string | null
}

/** 관리자 점검 일정 (API §9.4). 안내용이며 서비스를 막지 않는다 */
export interface AdminMaintenanceWindow {
  id: number
  title: string
  body: string
  scheduledStartAt: string
  scheduledEndAt: string
  status: 'SCHEDULED' | 'CANCELLED'
  createdAt: string
  updatedAt: string
  version: number
}

export interface MaintenanceWindowBody {
  title: string
  body: string
  scheduledStartAt: string
  scheduledEndAt: string
}

/** GET·PUT /api/v1/admin/service-mode. 요청은 전체 교체다 */
export interface ServiceModeBody {
  enabled: boolean
  message: string | null
  expectedEndAt: string | null
}

export interface ServiceModeState extends ServiceModeBody {
  updatedAt: string
}
