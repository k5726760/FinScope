// 금액 입력 표시 변환(계산 없음). 화면 값은 천 단위 쉼표가 들어간 문자열, 보낼 값은 숫자만 남긴 문자열이다.
// 소수점·음수·지수 표기는 받지 않는다(자르거나 반올림해 다른 값으로 바꾸지 않는다).

/** 서버 입력 상한 999,999,999,999원(12자리, API §1.2) */
export const MAX_AMOUNT_DIGITS = 12

export type MoneyParse = { ok: true; digits: string } | { ok: false; reason: 'format' | 'range' }

/**
 * 사용자가 입력·붙여넣기한 글자를 숫자 문자열로 바꾼다. 쉼표·공백·"원"은 지운다.
 * 숫자가 아닌 글자(소수점·마이너스 포함)가 있으면 format, 12자리를 넘으면 range. 앞자리 0은 지운다("007" → "7", "000" → "0").
 */
export function parseMoneyInput(raw: string): MoneyParse {
  const cleaned = raw.replace(/[,\s원]/g, '')
  if (cleaned === '') return { ok: true, digits: '' }
  if (!/^\d+$/.test(cleaned)) return { ok: false, reason: 'format' }
  const digits = cleaned.replace(/^0+(?=\d)/, '')
  if (digits.length > MAX_AMOUNT_DIGITS) return { ok: false, reason: 'range' }
  return { ok: true, digits }
}

/** 숫자 문자열에 천 단위 쉼표를 넣는다("1234567" → "1,234,567"). */
export function groupDigits(digits: string): string {
  return digits.replace(/\B(?=(\d{3})+(?!\d))/g, ',')
}

function isDigit(ch: string | undefined): boolean {
  return ch !== undefined && ch >= '0' && ch <= '9'
}

/** 커서 앞 숫자 개수(쉼표 등은 세지 않는다). */
export function digitsBefore(text: string, caret: number): number {
  let n = 0
  for (let i = 0; i < Math.min(caret, text.length); i += 1) if (isDigit(text[i])) n += 1
  return n
}

/** 쉼표를 넣은 문자열에서 숫자 n개 뒤의 커서 위치. */
export function caretAfterDigits(formatted: string, n: number): number {
  if (n <= 0) return 0
  let seen = 0
  for (let i = 0; i < formatted.length; i += 1) {
    if (isDigit(formatted[i])) {
      seen += 1
      if (seen === n) return i + 1
    }
  }
  return formatted.length
}

/** 서버 정수 금액을 입력란 숫자 문자열로(표시용). null은 빈 값. */
export function amountToDigits(amount: number | null): string {
  return amount === null ? '' : String(amount)
}

/** 입력란 숫자 문자열을 보낼 정수로. 빈 값은 null. 12자리 이하만 받으므로 안전한 정수다. */
export function digitsToAmount(digits: string): number | null {
  if (digits === '') return null
  if (!/^\d{1,12}$/.test(digits)) throw new RangeError('금액 입력값이 올바르지 않습니다.')
  return Number(digits)
}
