import { describe, expect, it } from 'vitest'
import { amountToDigits, caretAfterDigits, digitsBefore, digitsToAmount, groupDigits, parseMoneyInput } from '../moneyInput'

describe('금액 입력 변환(표시값 ↔ 보낼 값)', () => {
  it('쉼표·공백·"원"을 지우고 숫자만 남기며 앞자리 0을 지운다', () => {
    expect(parseMoneyInput('1,234,567원')).toEqual({ ok: true, digits: '1234567' })
    expect(parseMoneyInput(' 007 ')).toEqual({ ok: true, digits: '7' })
    expect(parseMoneyInput('000')).toEqual({ ok: true, digits: '0' })
    expect(parseMoneyInput('')).toEqual({ ok: true, digits: '' })
  })

  it('소수점·음수·지수 표기·문자는 자르거나 반올림하지 않고 거부한다', () => {
    for (const raw of ['1.5', '-100', '1e3', '12a', '1,000.00', '+5']) expect(parseMoneyInput(raw)).toEqual({ ok: false, reason: 'format' })
  })

  it('999,999,999,999(12자리)까지 받고 13자리는 범위 오류', () => {
    expect(parseMoneyInput('999,999,999,999')).toEqual({ ok: true, digits: '999999999999' })
    expect(parseMoneyInput('1000000000000')).toEqual({ ok: false, reason: 'range' })
  })

  it('천 단위 쉼표를 넣는다', () => {
    expect(groupDigits('0')).toBe('0')
    expect(groupDigits('999')).toBe('999')
    expect(groupDigits('1000')).toBe('1,000')
    expect(groupDigits('999999999999')).toBe('999,999,999,999')
  })

  it('커서 위치는 쉼표를 건너뛰고 숫자 개수로 유지한다', () => {
    // "1,234|" 다음에 5를 넣으면 "12,345|" → 숫자 5개 뒤
    expect(digitsBefore('1,2345', 6)).toBe(5)
    expect(caretAfterDigits('12,345', 5)).toBe(6)
    // 가운데 입력: "1,2|34" → 9 입력 → "1,29|34" → "12,934"에서 숫자 3개 뒤 = "12,9|34"
    expect(digitsBefore('1,2934', 4)).toBe(3)
    expect(caretAfterDigits('12,934', 3)).toBe(4)
    expect(caretAfterDigits('1,000', 0)).toBe(0)
  })

  it('보낼 값은 정수 그대로(빈 값 null), 서버 값은 문자열로 옮긴다', () => {
    expect(digitsToAmount('')).toBeNull()
    expect(digitsToAmount('0')).toBe(0)
    expect(digitsToAmount('999999999999')).toBe(999_999_999_999)
    expect(() => digitsToAmount('1.5')).toThrow(RangeError)
    expect(amountToDigits(null)).toBe('')
    expect(amountToDigits(0)).toBe('0')
    expect(amountToDigits(2_500_000)).toBe('2500000')
  })
})
