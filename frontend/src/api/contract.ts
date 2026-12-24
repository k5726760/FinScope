// 서버 응답이 계약(API.md)과 다를 때 던진다. 화면은 조회 성공으로 처리하지 않는다. 내용을 로그에 남기지 않는다.
export class ApiContractError extends Error {
  constructor(what: string) {
    super(`${what} response contract violation`)
    this.name = 'ApiContractError'
  }
}

export const DATE_RE = /^\d{4}-\d{2}-\d{2}$/

export function isRecord(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v)
}

export function isSafeInt(v: unknown): v is number {
  return typeof v === 'number' && Number.isSafeInteger(v)
}

export function isDate(v: unknown): v is string {
  return typeof v === 'string' && DATE_RE.test(v)
}

export function isNullableString(v: unknown): v is string | null {
  return v === null || typeof v === 'string'
}

const MONTH_RE = /^\d{4}-(0[1-9]|1[0-2])$/

export function isMonth(v: unknown): v is string {
  return typeof v === 'string' && MONTH_RE.test(v)
}

/** 오프셋이 있는 ISO 일시(서버 형식 "2026-12-23T10:00:00+09:00" 또는 "...Z"). */
export function isTimestamp(v: unknown): v is string {
  return typeof v === 'string' && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})$/.test(v) && !Number.isNaN(Date.parse(v))
}

export function isNullable<T>(v: unknown, check: (x: unknown) => x is T): v is T | null {
  return v === null || check(v)
}

export function isOneOf<T extends string>(v: unknown, values: readonly T[]): v is T {
  return typeof v === 'string' && (values as readonly string[]).includes(v)
}

/** "YYYY-MM"에서 n개월 뒤. 응답의 달이 이어지는지 확인할 때만 쓴다. */
export function addMonths(month: string, n: number): string {
  const total = Number(month.slice(0, 4)) * 12 + Number(month.slice(5, 7)) - 1 + n
  return `${String(Math.floor(total / 12)).padStart(4, '0')}-${String((total % 12) + 1).padStart(2, '0')}`
}

/** "YYYY-MM-DD"에서 n일 뒤. 없는 날짜면 null. */
export function addDays(date: string, n: number): string | null {
  const [y = 0, m = 0, d = 0] = date.split('-').map(Number)
  const t = new Date(Date.UTC(y, m - 1, d))
  if (t.getUTCMonth() !== m - 1 || t.getUTCDate() !== d) return null
  t.setUTCDate(t.getUTCDate() + n)
  return t.toISOString().slice(0, 10)
}
