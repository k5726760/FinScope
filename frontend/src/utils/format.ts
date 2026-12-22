// 표시 형식 변환만 한다. 금융 계산을 하지 않는다(P7_FINAL_UI_SPEC §6.1).

const WON = new Intl.NumberFormat('ko-KR', { maximumFractionDigits: 0 })

/** 원 단위 정수를 "12,345원" / "−12,345원"(유니코드 마이너스) 형식으로. 정수가 아니면 오류(서버 계약 위반을 숨기지 않음). */
export function formatWon(amount: number, showPlus = false): string {
  if (!Number.isSafeInteger(amount)) {
    throw new RangeError('금액은 안전한 정수여야 합니다.')
  }
  const body = WON.format(Math.abs(amount)) + '원'
  if (amount < 0) return '−' + body
  if (amount > 0 && showPlus) return '+' + body
  return body
}

const KST_DATE = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
})

/** 서버 시각(오프셋 포함 ISO)을 KST "YYYY.MM.DD"로. 해석할 수 없으면 null. */
export function formatKstDate(iso: string | null | undefined): string | null {
  if (!iso) return null
  const t = Date.parse(iso)
  if (Number.isNaN(t)) return null
  const parts = KST_DATE.formatToParts(new Date(t))
  const get = (type: string) => parts.find((p) => p.type === type)?.value ?? ''
  return `${get('year')}.${get('month')}.${get('day')}`
}

/** 서버 날짜("YYYY-MM-DD", 시간대 없음)를 "YYYY.MM.DD"로. 형식이 아니면 null. */
export function formatLocalDate(date: string | null | undefined): string | null {
  if (!date || !/^\d{4}-\d{2}-\d{2}$/.test(date)) return null
  return date.replace(/-/g, '.')
}

const KST_DATE_TIME = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  hourCycle: 'h23',
})

/** 서버 시각(오프셋 포함 ISO)을 KST "YYYY.MM.DD HH:mm"로. 해석할 수 없으면 null. */
export function formatKstDateTime(iso: string | null | undefined): string | null {
  if (!iso) return null
  const t = Date.parse(iso)
  if (Number.isNaN(t)) return null
  const parts = KST_DATE_TIME.formatToParts(new Date(t))
  const get = (type: string) => parts.find((p) => p.type === type)?.value ?? ''
  return `${get('year')}.${get('month')}.${get('day')} ${get('hour')}:${get('minute')}`
}
