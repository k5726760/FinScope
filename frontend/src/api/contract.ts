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
