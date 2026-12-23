// 거래 등록·수정 입력 규칙(API §4.4, 백엔드 CreateTransactionRequest·PatchFields·validateLedgerFields). 화면 검사는 편의이고 서버가 최종 판정한다.
// 금액은 숫자 문자열로 받고 보낼 때만 정수로 바꾼다(계산 없음). 값을 로그에 남기지 않는다.
import type { CreateTransactionBody, TransactionItem, TransactionPatch } from '@/api/types'
import { isRealDate } from '@/features/finance/kstDate'
import { amountToDigits, digitsToAmount } from '@/features/finance/moneyInput'
import { TX_EDIT_TEXT as E } from './texts'

export const TX_FORM_FIELDS = ['transactedOn', 'txType', 'description', 'amount', 'category', 'accountName'] as const
export type TxFormField = (typeof TX_FORM_FIELDS)[number]
export type TxFieldErrors = Partial<Record<TxFormField, string>>

export const DESCRIPTION_MAX = 200
export const ACCOUNT_MAX = 50
const AMOUNT_MAX = 999_999_999_999

export interface TxForm {
  transactedOn: string
  txType: 'INCOME' | 'EXPENSE' | ''
  description: string
  /** 숫자만 남긴 문자열(MoneyInput 값) */
  amount: string
  category: string
  accountName: string
}

export function emptyTxForm(today: string): TxForm {
  return { transactedOn: today, txType: 'EXPENSE', description: '', amount: '', category: '', accountName: '' }
}

export function formFromItem(t: TransactionItem): TxForm {
  return {
    transactedOn: t.transactedOn,
    txType: t.txType === 'INCOME' || t.txType === 'EXPENSE' ? t.txType : '',
    description: t.description,
    amount: amountToDigits(t.amount),
    category: t.category,
    accountName: t.accountName ?? '',
  }
}

/** 글자나 숫자가 하나라도 있는지(서버 DescriptionNormalizer 결과가 비지 않는지의 근사). */
function hasLetterOrDigit(s: string): boolean {
  return /[\p{L}\p{N}]/u.test(s)
}

/** 화면 검사. 카테고리는 서버 목록을 받았을 때만 목록 안의 값인지 본다(목록이 없으면 서버가 판정). */
export function validateTxForm(f: TxForm, today: string, categoryCodes: readonly string[]): TxFieldErrors {
  const e: TxFieldErrors = {}
  if (f.transactedOn === '') e.transactedOn = E.errors.dateRequired
  else if (!isRealDate(f.transactedOn)) e.transactedOn = E.errors.dateInvalid
  else if (f.transactedOn > today) e.transactedOn = E.errors.dateFuture
  if (f.txType !== 'INCOME' && f.txType !== 'EXPENSE') e.txType = E.errors.typeRequired
  const description = f.description.trim()
  if (description === '') e.description = E.errors.descriptionRequired
  else if (description.length > DESCRIPTION_MAX) e.description = E.errors.descriptionLength
  else if (!hasLetterOrDigit(description)) e.description = E.errors.descriptionLetter
  if (f.amount === '') e.amount = E.errors.amountRequired
  else if (!/^\d+$/.test(f.amount)) e.amount = E.errors.amountFormat
  else if (f.amount.replace(/^0+/, '').length > 12 || Number(f.amount) < 1 || Number(f.amount) > AMOUNT_MAX) e.amount = E.errors.amountRange
  if (f.category === '' || (categoryCodes.length > 0 && !categoryCodes.includes(f.category))) e.category = E.errors.categoryRequired
  if (f.accountName.trim().length > ACCOUNT_MAX) e.accountName = E.errors.accountLength
  return e
}

/** 검사를 통과한 입력만 넣는다. 거래 내용·결제 수단은 앞뒤 공백을 지우고, 빈 결제 수단은 null이다. */
export function toCreateBody(f: TxForm): CreateTransactionBody {
  const amount = digitsToAmount(f.amount.replace(/^0+(?=\d)/, ''))
  if (amount === null || (f.txType !== 'INCOME' && f.txType !== 'EXPENSE')) throw new RangeError('검사하지 않은 입력입니다.')
  const account = f.accountName.trim()
  return {
    transactedOn: f.transactedOn,
    description: f.description.trim(),
    amount,
    txType: f.txType,
    category: f.category,
    accountName: account === '' ? null : account,
  }
}

/** 수정: 원래 거래와 다른 필드만 보낸다(API §4.4). 바뀐 것이 없으면 빈 객체. */
export function toPatch(f: TxForm, original: TransactionItem): TransactionPatch {
  const next = toCreateBody(f)
  const patch: TransactionPatch = {}
  if (next.transactedOn !== original.transactedOn) patch.transactedOn = next.transactedOn
  if (next.description !== original.description) patch.description = next.description
  if (next.amount !== original.amount) patch.amount = next.amount
  if (next.txType !== original.txType) patch.txType = next.txType
  if (next.category !== original.category) patch.category = next.category
  if (next.accountName !== (original.accountName ?? null)) patch.accountName = next.accountName
  return patch
}

/** 같은 본문인지 비교하는 값(필드 순서 고정). 멱등성 키 재사용 판단에만 쓴다. */
export function bodyFingerprint(b: CreateTransactionBody): string {
  return JSON.stringify([b.transactedOn, b.description, b.amount, b.txType, b.category, b.accountName])
}

/** 입력이 처음 값과 다른지(닫기 확인용). */
export function formDirty(f: TxForm, initial: TxForm): boolean {
  return TX_FORM_FIELDS.some((k) => (k === 'description' || k === 'accountName' ? f[k].trim() !== initial[k].trim() : f[k] !== initial[k]))
}

/** 분류 확정 대상: 지출·일반 거래·카드 대금 아님(백엔드 LedgerTransaction.isClassifiable과 같은 조건). */
export function isClassifiable(t: TransactionItem): boolean {
  return t.txType === 'EXPENSE' && t.entryKind === 'NORMAL' && t.exclusionReason !== 'CARD_PAYMENT'
}

/** 수정·삭제 가능 여부는 서버의 editable 값만 따른다(source를 해석하지 않는다). */
export function isEditable(t: TransactionItem): boolean {
  return t.editable
}

/** 저장 전 비슷한 거래(U5): 같은 날짜 목록 중 금액·유형이 같은 것. 서버 중복 판정이 아니다. */
export function similarTransactions(found: readonly TransactionItem[], body: CreateTransactionBody): TransactionItem[] {
  return found.filter((t) => t.transactedOn === body.transactedOn && t.amount === body.amount && t.txType === body.txType && t.entryKind === 'NORMAL')
}


/** 상세 대화상자가 부모에 알리는 변경 종류(부모는 목록·합계를 다시 받는다). refreshed = 충돌 뒤 다른 곳에서 바뀐 최신 값을 받음. */
export type DetailChange = 'updated' | 'classified' | 'deleted' | 'missing' | 'refreshed'
