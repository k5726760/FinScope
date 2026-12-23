// 거래 한 줄의 표시 규칙. 서버 값을 글자로 바꾸기만 하고, 모르는 값은 추측해서 다른 이름·부호를 붙이지 않는다.
import type { CategoryItem, TransactionItem } from '@/api/types'
import { TX_EDIT_TEXT } from './texts'

export type AmountTone = 'income' | 'expense' | 'plain'

/** 금액 색·부호: 일반 수입 +·블루, 일반 지출 −·레드, 취소 행·모르는 유형은 부호 없이 기본색. */
export function amountTone(t: TransactionItem): AmountTone {
  if (t.entryKind !== 'NORMAL') return 'plain'
  if (t.txType === 'INCOME') return 'income'
  if (t.txType === 'EXPENSE') return 'expense'
  return 'plain'
}

/**
 * (B11) 거래 유형 글자: 금액 색·부호와 같은 기준(amountTone)으로만 정한다.
 * 일반 수입 "수입", 일반 지출 "지출"(카드 대금 행도 서버가 지출로 주므로 "지출"). 취소 행·모르는 유형은 글자를 붙이지 않는다(추측 금지).
 */
export function typeLabel(t: TransactionItem): string | null {
  const tone = amountTone(t)
  if (tone === 'income') return TX_EDIT_TEXT.typeIncome
  if (tone === 'expense') return TX_EDIT_TEXT.typeExpense
  return null
}

/** 부호를 붙인 표시용 금액(원 단위 정수, 계산 아님: 방향만 표시). */
export function signedAmount(t: TransactionItem): { value: number; showPlus: boolean } {
  const tone = amountTone(t)
  if (tone === 'expense') return { value: -t.amount, showPlus: false }
  return { value: t.amount, showPlus: tone === 'income' }
}

/** 카테고리 표시명: 서버 목록의 displayName, 없으면 서버 코드 그대로(다른 분류로 바꾸지 않음). */
export function categoryLabel(code: string, categories: readonly CategoryItem[]): string {
  const found = categories.find((c) => c.code === code)
  return found?.displayName || code
}

const EXCLUSION_LABEL: Record<string, string> = {
  CARD_PAYMENT: '카드 대금',
  REFUND_MATCHED: '취소된 거래',
}

/** 거래명 아래 보조 표시(글자만, 배지·아이콘 없음). */
export function rowTags(t: TransactionItem): string[] {
  const tags: string[] = []
  if (t.source === 'MANUAL') tags.push('직접 입력')
  if (t.entryKind === 'REFUND') tags.push('취소 거래')
  else if (t.isExcluded) {
    const reason = t.exclusionReason ? EXCLUSION_LABEL[t.exclusionReason] : undefined
    tags.push(reason ? `${reason} · 집계 제외` : '집계 제외')
  }
  return tags
}

/**
 * KPI 금액 줄바꿈 조각(A1, 2026-12-22 승인). 표시 문자열을 바꾸지 않고 쉼표 뒤에서만 나눈다.
 * 마지막 두 묶음("740,991원")은 붙여 두어 마지막 숫자 묶음이나 "원"만 다음 줄로 넘어가지 않게 한다.
 * 조각을 이으면 원래 문자열과 정확히 같다(생략·반올림 없음).
 */
export function amountSegments(text: string): string[] {
  const parts = text.match(/[^,]*,|[^,]+$/g) ?? [text]
  if (parts.length < 2) return [text]
  const last = parts.pop()!
  const prev = parts.pop()!
  return [...parts, prev + last]
}

/**
 * (B13) KPI 글자 크기 비율. 크기 = 칸 안쪽 폭 ÷ 이 값(세 값 같은 크기).
 * 기본 10.6은 승인된 A1 값이다(12자리 음수까지 한 줄). 세 값 중 가장 긴 표시 문자열이 18자를 넘을 때만
 * 글자 수에 비례해 키워 넓은 칸에서는 13자리 이상도 한 줄에 들어가게 한다. 최소 글자 크기(20px)는 CSS가 지키고,
 * 그래도 들어가지 않으면 기존 정책대로 쉼표 뒤에서만 줄을 바꾼다. 금액 문자열은 바꾸지 않는다.
 */
export const KPI_FIT_BASE = 10.6
export function kpiFitRatio(texts: readonly string[]): number {
  const longest = Math.max(0, ...texts.map((s) => s.length))
  if (longest <= 18) return KPI_FIT_BASE
  return Math.round(((KPI_FIT_BASE * longest) / 18) * 1000) / 1000
}

/** "YYYY-MM-DD" → "YYYY.MM.DD"(기간이 해를 넘을 수 있어 연도를 남긴다). */
export function rowDate(date: string): string {
  return date.replace(/-/g, '.')
}
