// 업로드 입력의 사전 검사(API §4.1·§4.3.1). 편의일 뿐이며 서버 검증을 대신하지 않는다. 파일 내용은 읽지 않는다.
import type { ImportSourceType } from '@/api/types'
import { IMPORT_VALIDATION as V } from './texts'

export const MAX_FILE_BYTES = 10 * 1024 * 1024
export const DEFAULT_RATE = '1345'
const NAME_MAX = 255
const RATE_RE = /^\d{1,8}(\.\d{1,4})?$/
const GROUPED_RE = /^\d{1,3}(,\d{3})+(\.\d+)?$/

export type ImportField = 'sourceType' | 'exchangeRate' | 'file'
export type ImportErrors = Partial<Record<ImportField, string>>

export interface ImportForm {
  sourceType: ImportSourceType | null
  exchangeRate: string
  file: File | null
}

export function emptyImportForm(): ImportForm {
  return { sourceType: null, exchangeRate: DEFAULT_RATE, file: null }
}

/** 서버와 같은 순서: 크기 → 확장자 → 빈 파일 → 이름 길이. */
export function fileError(file: Pick<File, 'name' | 'size'>): string | null {
  if (file.size > MAX_FILE_BYTES) return V.tooLarge
  if (!file.name.toLowerCase().endsWith('.csv')) return V.extension
  if (file.size === 0) return V.empty
  if (Array.from(file.name).length > NAME_MAX) return V.nameTooLong
  return null
}

/**
 * 입력한 글자를 보낼 환율 문자열로 바꾼다. 쉼표는 천 단위 자리에 있을 때만 받아 지운다. 올바르지 않으면 null이다.
 * 숫자로 바꾸거나 반올림하지 않으므로 소수 자릿수가 그대로 남는다(정수 8자리·소수 4자리, 0보다 큼).
 */
export function parseRate(text: string): string | null {
  const v = text.trim()
  const plain = GROUPED_RE.test(v) ? v.replace(/,/g, '') : v
  return RATE_RE.test(plain) && /[1-9]/.test(plain) ? plain : null
}

export function rateError(rate: string): string | null {
  if (rate.trim() === '') return V.rateRequired
  return parseRate(rate) === null ? V.rateInvalid : null
}

/** 환율을 1만 배한 정수. 소수 계산 오차 없이 비교하고 환산하는 데 쓴다. */
function scaled(rate: string): bigint {
  const [int, frac = ''] = rate.split('.')
  return BigInt(int! + frac.padEnd(4, '0'))
}

/** 입력 실수를 알아차리게 하는 주의 기준(원). 시장의 정상 범위가 아니며 서버는 제한하지 않는다. */
export const RATE_LOW = 500
export const RATE_HIGH = 3000

/** 500원 미만이면 low, 3,000원 초과면 high. */
export function rateRange(rate: string): 'low' | 'usual' | 'high' {
  const v = scaled(rate)
  if (v < BigInt(RATE_LOW) * 10_000n) return 'low'
  return v > BigInt(RATE_HIGH) * 10_000n ? 'high' : 'usual'
}

/** 환산 예시에 쓰는 달러 금액 */
export const EXAMPLE_USD = 10

/** 10달러의 원화 금액. 서버와 같이 원 단위로 반올림(HALF_UP)하고 천 단위 쉼표를 넣는다. */
export function convertExample(rate: string): string {
  return formatRate(((scaled(rate) * BigInt(EXAMPLE_USD) + 5_000n) / 10_000n).toString())
}

export function validateImport(form: ImportForm): ImportErrors {
  const errors: ImportErrors = {}
  if (form.sourceType === null) errors.sourceType = V.sourceType
  if (form.sourceType === 'KAGGLE_SAMPLE') {
    const e = rateError(form.exchangeRate)
    if (e) errors.exchangeRate = e
  }
  const f = form.file ? fileError(form.file) : V.fileRequired
  if (f) errors.file = f
  return errors
}

/** 보낼 환율: 달러 거래 내역만(쉼표를 뺀 값). 국내 카드는 보내지 않는다. 검사를 통과한 입력에만 쓴다. */
export function rateToSend(form: ImportForm): string | null {
  return form.sourceType === 'KAGGLE_SAMPLE' ? parseRate(form.exchangeRate) : null
}

/** 같은 제출인지 비교하는 값(응답을 못 받은 재시도에만 같은 멱등 키를 쓴다). 파일 내용이 달라졌으면 서버가 409로 구분한다. */
export function importFingerprint(file: File, sourceType: ImportSourceType, rate: string | null): string {
  return JSON.stringify([file.name, file.size, file.lastModified, sourceType, rate])
}

/** 실제로 보낸 바이트의 비율(내림, 0~100). 전체 크기를 모르면 null. */
export function sentPercent(loaded: number, total: number | null): number | null {
  if (total === null || total <= 0) return null
  return Math.min(100, Math.max(0, Math.floor((loaded / total) * 100)))
}

/** 파일 크기 표시: 1KB 미만은 바이트, 1MB 미만은 KB, 그 이상은 MB(소수 1자리, 내림: 10MB를 넘지 않는 파일이 넘는 것처럼 보이지 않게). */
export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes}바이트`
  if (bytes < 1024 * 1024) return `${Math.floor(bytes / 1024)}KB`
  return `${(Math.floor((bytes / 1024 / 1024) * 10) / 10).toFixed(1)}MB`
}

/** 서버의 환율 문자열("1345.0000") 표시: 뒤의 0을 떼고 천 단위 구분. 숫자로 바꾸지 않아 값이 달라지지 않는다. */
export function formatRate(rate: string): string {
  const m = /^(\d+)(?:\.(\d*?)0*)?$/.exec(rate)
  if (!m) return rate
  const int = m[1]!.replace(/\B(?=(\d{3})+$)/g, ',')
  return m[2] ? `${int}.${m[2]}` : int
}

const COUNT = new Intl.NumberFormat('ko-KR')
export function formatCount(n: number): string {
  return COUNT.format(n)
}
