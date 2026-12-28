// CSV 업로드 화면 문구. 서버 코드별 문구는 API §4.3.1 권장 문구 기준이며 코드가 키다(서버 message로 판별하지 않는다).
import type { ImportSourceType, ImportSummary, ImportWarning } from '@/api/types'

export const SOURCE_LABEL: Record<ImportSourceType, string> = {
  DOMESTIC_CARD: '국내 카드 거래 내역',
  KAGGLE_SAMPLE: '달러 거래 내역',
}

export const IMPORT_TEXT = {
  intro: 'CSV 파일을 업로드하면 거래 내역에 저장합니다.',
  formLabel: 'CSV 업로드',
  sectionType: '데이터 유형',
  sectionFile: 'CSV 파일',
  typeLegend: '데이터 유형 선택',
  // 서버는 첫 줄이 아래 이름·개수·순서와 모두 같을 때만 받는다(CsvText.parse). 두 유형의 규칙은 같다. 이름은 번역하지 않는다.
  columnsTitle: 'CSV 파일 첫 줄의 필수 항목',
  columnsOrder: '필수 항목을 아래 순서대로 입력해 주세요.',
  columnsOnly: '아래 항목만 포함해 주세요.',
  columns: {
    DOMESTIC_CARD: ['이용일자', '카드명', '가맹점명', '이용금액', '업종', '취소여부'],
    KAGGLE_SAMPLE: ['Date', 'Description', 'Amount', 'Transaction Type', 'Category', 'Account Name'],
  } satisfies Record<ImportSourceType, readonly string[]>,
  rate: '적용 환율 (1달러당 원화 금액)',
  rateHelp: '달러 금액을 원화로 환산할 때 사용합니다.',
  rateDisabledHelp: '달러 거래 내역을 업로드할 때 입력합니다.',
  pickFile: '파일 선택',
  changeFile: '다른 파일 선택',
  noFile: '선택한 파일이 없습니다.',
  dragHint: '이곳에 파일을 끌어다 놓아도 됩니다.',
  fileSize: (s: string) => `크기 ${s}`,
  fileHelp: 'CSV 파일 1개, 최대 10MB',
  oneFileOnly: '파일은 한 번에 1개만 올릴 수 있습니다. 1개만 다시 선택해 주세요.',
  submit: '업로드',
  // 환율 표시와 업로드 전 확인(P7-11C2 승인)
  rateNow: (rate: string) => `적용 환율: 1 USD = ${rate}원`,
  exampleNow: (won: string) => `환산 예시: 10 USD = ${won}원`,
  rateValue: (rate: string) => `1 USD = ${rate}원`,
  exampleValue: (won: string) => `10 USD = ${won}원`,
  rateLow: '입력한 환율이 500원보다 낮습니다. 잘못 입력하지 않았는지 확인해 주세요.',
  rateHigh: '입력한 환율이 3,000원보다 높습니다. 잘못 입력하지 않았는지 확인해 주세요.',
  rateAgree: '입력한 환율이 맞습니다.',
  rateAgreeMissing: '환율을 확인한 뒤 선택해 주세요.',
  confirmTitle: '이 내용으로 업로드할까요?',
  confirmFile: '파일',
  confirmRate: '적용 환율',
  confirmExample: '환산 예시',
  confirmLocked: '파일로 가져온 거래는 수정하거나 삭제할 수 없습니다. 단, 지출 유형은 변경할 수 있습니다.',
  cancel: '취소',
  retry: '다시 시도',

  sendingTitle: '파일을 보내고 있습니다.',
  sendingDetail: '전송이 끝날 때까지 이 화면을 닫지 마세요.',
  sentTitle: '파일을 모두 보냈습니다.',
  sentDetail: '서버의 접수 결과를 기다리고 있습니다.',
  progressLabel: '파일 전송',
  leaveConfirm: '파일을 보내는 중입니다. 화면을 나가면 업로드가 중단될 수 있습니다. 나가시겠습니까?',

  pendingTitle: '파일을 접수했습니다.',
  pendingDetail: '서버에서 곧 처리를 시작합니다.',
  processingTitle: '파일을 처리하고 있습니다.',
  processingDetail: '거래를 확인하고 저장하는 중입니다.',
  leaveOk: '이 화면을 나가도 서버의 처리는 계속됩니다. 저장된 거래는 거래 내역에서 확인할 수 있습니다.',
  expiredTitle: '처리에 시간이 걸리고 있습니다.',
  expiredDetail: '5분이 지나 자동 확인을 멈췄습니다.',
  expiredNotFailed: '업로드가 실패한 것은 아닙니다.',
  expiredAction: '지금 상태를 보려면 다시 확인을 눌러 주세요.',
  stoppedTitle: '처리 상태를 확인하지 못했습니다.',
  stoppedDetail: '업로드가 실패했다는 뜻은 아닙니다.',
  notFoundTitle: '업로드 내역을 찾을 수 없습니다.',
  resultFailedTitle: '이전 업로드 결과를 불러오지 못했습니다.',
  recheck: '다시 확인',
  rechecking: '확인하는 중',
  nextCheckLabel: '다음 자동 확인:',
  recheckLabel: '다시 확인 가능:',
  recheckReady: '이제 다시 확인할 수 있습니다.',
  uploadReady: '이제 다시 업로드할 수 있습니다.',
  historyReady: '이제 다시 불러올 수 있습니다.',

  savedTitle: (n: string) => `거래 ${n}건을 저장했습니다.`,
  nothingNewTitle: '새로 저장한 거래가 없습니다.',
  nothingNewDetail: '파일에 있는 거래가 모두 이미 저장되어 있습니다.',
  failedTitle: '거래를 저장하지 못했습니다.',
  duplicateTitle: '이미 가져온 파일입니다.',
  duplicateDetail: '이번에는 새로 저장하지 않았습니다. 아래는 이전에 가져온 결과입니다.',
  failedNotice: (n: string) => `오류로 건너뛴 행 ${n}개`,
  warningNotice: (n: string) => `확인이 필요한 항목 ${n}건`,
  countsLabel: '처리 결과',
  inserted: '저장한 거래',
  skipped: '이미 있는 거래',
  failedRows: '건너뛴 행',
  errorRows: '오류가 있는 행',
  total: '전체 행',
  infoFile: '파일',
  infoType: '데이터 유형',
  infoRate: '적용 환율',
  infoRateValue: (r: string) => `1달러당 ${r}원`,
  infoPeriod: '거래 기간',
  infoCompleted: '처리 완료',

  partialTitle: (n: string) => `오류가 있는 ${n}개 행을 건너뛰었습니다.`,
  partialDetail: '나머지 행은 정상으로 처리했습니다.',
  failedRowsTitle: (n: string) => `오류가 있는 ${n}개 행`,
  warningTitle: (n: string) => `확인이 필요한 항목이 ${n}건 있습니다.`,
  warningDetail: '거래는 저장되었습니다. 내용을 확인해 주세요.',
  rowHeader: '데이터 행',
  reasonHeader: '사유',
  warningHeader: '확인할 내용',
  rowValue: (n: string) => `${n}번째`,
  rowHelp: '행 번호는 첫 줄 머리글을 뺀 데이터 순서입니다. 파일의 줄 번호와 다를 수 있습니다.',
  // 환불 거래의 원거래 연결 조건(P6-7d D10). 서버 규칙(SPEC §2.2, RefundMatching·ImportLedgerWriter)과 같아야 하며 연결을 보장하지 않는다.
  refundTitle: '환불 거래 연결 조건',
  refundIntro: '아래 조건을 모두 충족하는 원거래가 있어야 연결할 수 있습니다.',
  refundRules: [
    '환불 거래와 카드, 가맹점, 금액이 같은 지출',
    '환불일 당일을 포함해 이전 90일 이내의 거래',
    '직접 등록하지 않고 CSV 파일로 저장한 거래',
    '다른 환불 거래와 연결되지 않은 거래',
  ],
  refundUnlinked: '연결되지 않은 환불 거래도 저장되지만 원거래 금액은 지출에서 제외되지 않습니다. 이후 다른 파일을 처리할 때 조건을 다시 확인합니다.',
  firstOnly: (shown: string, total: string) => `전체 ${total}건 중 앞의 ${shown}건만 볼 수 있습니다.`,
  showRest: (n: string) => `나머지 ${n}건 보기`,
  showLess: '접기',

  toTransactions: '거래 내역 보기',
  another: '다른 파일 업로드',
  again: '다시 업로드',

  unknownTitle: '업로드 결과를 확인하지 못했습니다.',
  unknownDetail: '이미 접수되었을 수 있습니다. 다시 시도해도 같은 파일이 두 번 접수되지 않습니다.',
  unknownAction: '계속 실패하면 파일을 다시 선택해 주세요.',
  uploadFailedTitle: '파일을 업로드하지 못했습니다.',
  inProgressTitle: '처리 중인 다른 업로드가 있습니다.',
  inProgressDetail: '먼저 올린 파일의 처리가 끝난 뒤 다시 시도해 주세요.',
  keyReusedDetail: '입력 내용을 확인한 뒤 다시 시도해 주세요.',
  toActive: '처리 상태 보기',

  historyTitle: '업로드 이력',
  historyLoading: '업로드 이력을 불러오고 있습니다.',
  historyEmpty: '업로드 이력이 없습니다.',
  historyEmptyDetail: '파일을 업로드하면 처리 결과가 여기에 표시됩니다.',
  historyUnseen: '방금 접수한 파일이 아직 이력에 없습니다.',
  historyUnseenDetail: '새로고침을 눌러 다시 확인해 주세요.',
  historyFailed: '업로드 이력을 불러오지 못했습니다.',
  historyMoreFailed: '다음 이력을 불러오지 못했습니다.',
  historyCount: (n: string) => `업로드 이력 ${n}건을 표시했습니다.`,
  historyMore: '더 보기',
  historyLoadingMore: '불러오는 중',
  refresh: '새로고침',
  refreshing: '확인하는 중',
  resultLoading: '업로드 결과를 불러오고 있습니다.',
  resultLoadFailed: '업로드 결과를 불러오지 못했습니다.',
  back: '업로드 화면으로',

  serverError: '요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.',
  network: '서버에 연결하지 못했습니다. 네트워크 연결을 확인해 주세요.',
  tooMany: '요청이 많습니다. 잠시 후 다시 시도해 주세요.',
  maintenanceLink: '점검 안내 보기',
  traceId: (id: string) => `오류 확인 번호: ${id}`,
} as const

export const IMPORT_VALIDATION = {
  sourceType: '데이터 유형을 선택해 주세요.',
  rateRequired: '원화 환산에 필요한 환율을 입력해 주세요.',
  rateNotAllowed: '국내 카드 거래 내역은 원화이므로 환율을 입력할 수 없습니다.',
  rateInvalid: '환율은 0보다 큰 숫자로, 정수 8자리·소수 4자리 이내로 입력해 주세요.',
  fileRequired: '업로드할 CSV 파일을 선택해 주세요.',
  extension: 'CSV(.csv) 파일만 업로드할 수 있습니다.',
  empty: '빈 파일은 업로드할 수 없습니다.',
  tooLarge: 'CSV 파일은 최대 10MB까지 업로드할 수 있습니다.',
  nameTooLong: '파일 이름은 255자 이하여야 합니다.',
} as const

const BATCH_ERROR: Record<string, string> = {
  FAILURE_RATE_EXCEEDED: '오류가 있는 행이 절반을 넘어 파일 전체를 저장하지 않았습니다. 아래 행을 고친 뒤 다시 업로드해 주세요.',
  NO_DATA_ROWS: '파일에 거래 데이터가 없습니다.',
  INVALID_FILE_FORMAT: '파일 형식을 읽을 수 없습니다. 파일을 확인한 뒤 다시 업로드해 주세요.',
  FILE_UNAVAILABLE: '업로드한 파일을 처리할 수 없습니다. 다시 업로드해 주세요.',
  UNSUPPORTED_SOURCE_TYPE: '지원하지 않는 데이터 유형입니다.',
  MAX_ATTEMPTS_EXCEEDED: '처리 중 문제가 반복되어 중단했습니다. 잠시 후 다시 업로드해 주세요.',
}

const ROW_REASON: Record<string, string> = {
  MISSING_FIELD: '필수 값이 비어 있습니다.',
  COLUMN_COUNT_MISMATCH: '열 개수가 머리글과 다릅니다.',
  INVALID_DATE: '날짜 형식이 올바르지 않습니다.',
  FUTURE_DATE: '업로드한 날짜(한국 시간)보다 뒤의 거래입니다.',
  INVALID_AMOUNT: '금액 형식이 올바르지 않습니다.',
  AMOUNT_OUT_OF_RANGE: '금액이 허용 범위(원화 1원~999,999,999,999원)를 벗어났습니다.',
  UNKNOWN_TRANSACTION_TYPE: '거래 유형(debit/credit)을 알 수 없습니다.',
  UNKNOWN_CATEGORY: '지원하지 않는 카테고리(업종)입니다.',
  INVALID_CANCEL_FLAG: '취소여부 값은 Y 또는 N이어야 합니다.',
  CANCEL_FLAG_CONFLICT: '취소가 아닌 거래(N)인데 금액이 음수입니다.',
  DESCRIPTION_TOO_LONG: '거래 내용이 너무 깁니다(200자 초과).',
  ACCOUNT_NAME_TOO_LONG: '계좌·카드 이름이 너무 깁니다(50자 초과).',
}

const WARNING: Record<string, string> = {
  POSSIBLE_MANUAL_DUPLICATE: '직접 등록한 거래와 중복일 수 있습니다. 중복이면 직접 등록한 거래를 삭제해 주세요.',
  'REFUND_UNMATCHED/AMOUNT_MISMATCH': '원거래와 환불 금액이 일치하지 않아 연결하지 못했습니다. 부분 환불은 지원하지 않습니다.',
  'REFUND_UNMATCHED/ORIGINAL_NOT_FOUND': '환불에 해당하는 원거래를 찾지 못했습니다. 원거래가 포함된 파일을 올리면 매칭 조건에 따라 자동으로 연결될 수 있습니다.',
  'REFUND_UNMATCHED/ALREADY_REFUNDED': '해당 원거래가 이미 다른 환불 거래와 연결되어 있습니다.',
}

function lookup(map: Record<string, string>, key: string): string | null {
  return Object.prototype.hasOwnProperty.call(map, key) ? map[key]! : null
}

/** 모르는 코드는 뜻을 짐작하지 않고 코드를 함께 보여 준다. */
export function batchErrorText(code: string | null): string {
  if (code === null) return '사유를 확인할 수 없습니다.'
  return lookup(BATCH_ERROR, code) ?? `사유를 확인할 수 없습니다. (${code})`
}

export function rowReasonText(code: string): string {
  return lookup(ROW_REASON, code) ?? `처리할 수 없는 행입니다. (${code})`
}

export function warningText(w: Pick<ImportWarning, 'type' | 'reason'>): string {
  const key = w.reason === null ? w.type : `${w.type}/${w.reason}`
  return lookup(WARNING, key) ?? lookup(WARNING, w.type) ?? `확인이 필요한 거래입니다. (${key})`
}

/** 남은 시간을 따로 보여 줄 때 서버 문구 끝의 "잠시 후 다시 시도해 주세요."를 뺀 이유 부분. 그 문장뿐이면 그대로 둔다. */
export function waitReason(message: string): string {
  return message.replace(/\s*잠시 후 다시 (시도|확인)해 주세요\.\s*$/, '') || message
}

export type HistoryTone = 'plain' | 'active' | 'warn' | 'danger'

/** 이력 한 줄의 상태. 서버 상태와 건수가 0인지 여부만으로 정한다(건수를 더하거나 비율을 만들지 않는다). */
export function historyStatus(s: ImportSummary): { label: string; tone: HistoryTone } {
  if (s.status === 'PENDING') return { label: '처리 대기', tone: 'active' }
  if (s.status === 'PROCESSING') return { label: '처리 중', tone: 'active' }
  if (s.status === 'FAILED') return { label: '실패', tone: 'danger' }
  if (s.failedCount > 0) return { label: '일부 실패', tone: 'warn' }
  if (s.warningCount > 0) return { label: '확인 필요', tone: 'warn' }
  if (s.insertedCount === 0 && s.skippedDuplicateCount > 0) return { label: '모두 중복', tone: 'plain' }
  return { label: '완료', tone: 'plain' }
}

/** 이력 한 줄의 건수(서버 값 그대로). 처리 전에는 아직 센 값이 아니므로 비운다. */
export function historyCounts(s: ImportSummary, format: (n: number) => string): string[] {
  if (s.status === 'PENDING' || s.status === 'PROCESSING') return []
  return [
    `저장 ${format(s.insertedCount)}건`,
    ...(s.skippedDuplicateCount > 0 ? [`중복 ${format(s.skippedDuplicateCount)}건`] : []),
    ...(s.failedCount > 0 ? [`오류 ${format(s.failedCount)}개`] : []),
    ...(s.warningCount > 0 ? [`확인 필요 ${format(s.warningCount)}건`] : []),
  ]
}

export function sourceTypeLabel(v: string): string {
  return v === 'DOMESTIC_CARD' || v === 'KAGGLE_SAMPLE' ? SOURCE_LABEL[v] : v
}
