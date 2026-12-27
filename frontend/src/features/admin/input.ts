// 관리자 입력 변환. 날짜·시각 입력은 한국 시간(KST) 벽시계 값으로 다루고 서버에는 +09:00을 붙여 보낸다.
import { formatKstDateTime } from '@/utils/format'
import { ADMIN_TEXT as T } from './texts'

/** 서버와 같은 기준(유니코드 코드 포인트 수). */
export function charCount(value: string): number {
  return Array.from(value).length
}

/** 서버 시각 → 입력란 값 "YYYY-MM-DDTHH:mm". */
export function toInputTime(iso: string | null): string {
  const text = formatKstDateTime(iso)
  return text ? text.replace(/\./g, '-').replace(' ', 'T') : ''
}

/** 입력란 값 → 서버 시각. 바꾸지 않았으면 서버 원문을 그대로 보내 초 단위를 잃지 않는다. */
export function toServerTime(value: string, original: string | null): string | null {
  if (value === '') return null
  if (original !== null && toInputTime(original) === value) return original
  return `${value}:00+09:00`
}

/** 비었거나(필수일 때) 너무 길면 문구, 괜찮으면 null. label은 조사까지("제목은"). */
export function textError(value: string, label: string, max: number, requiredMessage: string | null): string | null {
  if (value.trim() === '' && requiredMessage !== null) return requiredMessage
  return charCount(value) > max ? T.tooLong(label, max) : null
}

/** 날짜와 시각 사이에서 줄이 나뉘지 않게 한다. */
function unbroken(iso: string | null): string | null {
  return formatKstDateTime(iso)?.replace(' ', '\u00a0') ?? null
}

/** 공개 기간 표시. 비어 있는 쪽은 제한이 없다. */
export function noticePeriod(n: { publishStartsAt: string | null; publishEndsAt: string | null }): string {
  const start = unbroken(n.publishStartsAt)
  const end = unbroken(n.publishEndsAt)
  if (!start && !end) return T.always
  if (!end) return `${start}부터`
  return start ? `${start}\u00a0~ ${end}` : `${end}까지`
}

export function windowPeriod(w: { scheduledStartAt: string; scheduledEndAt: string }): string {
  return `${unbroken(w.scheduledStartAt)}\u00a0~ ${unbroken(w.scheduledEndAt)}`
}

/** 주소의 번호. 숫자가 아니면 서버에 묻지 않는다. */
export function routeId(raw: unknown): number | null {
  return typeof raw === 'string' && /^[1-9]\d{0,14}$/.test(raw) ? Number(raw) : null
}
