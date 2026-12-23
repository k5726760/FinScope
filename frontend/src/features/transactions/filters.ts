// 거래 목록 필터. 목록 요청에만 쓰고 KPI(기간 전체 합계)에는 쓰지 않는다(API §5.6 거래 목록 KPI 규칙).
import type { TransactionQuery } from '@/api/endpoints/transactions'
import type { DateRange } from './period'

export type TypeTab = 'ALL' | 'INCOME' | 'EXPENSE'
export type ExpenseTypeFilter = '' | 'FIXED' | 'VARIABLE' | 'UNCLASSIFIED'
export type AnomalyFilter = '' | 'true' | 'false'

/** 접는 필터 묶음(적용 전 초안과 적용된 값을 따로 둔다). */
export interface AdvancedFilters {
  expenseType: ExpenseTypeFilter
  category: string
  isAnomaly: AnomalyFilter
  q: string
  includeExcluded: boolean
}

export const TYPE_TABS: readonly { value: TypeTab; label: string }[] = [
  { value: 'ALL', label: '전체' },
  { value: 'INCOME', label: '수입' },
  { value: 'EXPENSE', label: '지출' },
]

export function emptyAdvanced(): AdvancedFilters {
  return { expenseType: '', category: '', isAnomaly: '', q: '', includeExcluded: false }
}

/** 검색어는 앞뒤 공백만 지운다(정규화·앞부분 일치는 서버가 한다). */
export function normalizeAdvanced(f: AdvancedFilters): AdvancedFilters {
  return { ...f, q: f.q.trim() }
}

export function sameAdvanced(a: AdvancedFilters, b: AdvancedFilters): boolean {
  const x = normalizeAdvanced(a)
  const y = normalizeAdvanced(b)
  return x.expenseType === y.expenseType && x.category === y.category && x.isAnomaly === y.isAnomaly && x.q === y.q && x.includeExcluded === y.includeExcluded
}

/** 적용된 고급 필터 수(접은 버튼에 표시). */
export function advancedCount(f: AdvancedFilters): number {
  const n = normalizeAdvanced(f)
  return [n.expenseType !== '', n.category !== '', n.isAnomaly !== '', n.q !== '', n.includeExcluded].filter(Boolean).length
}

/** 유형 탭을 포함해 필터가 하나라도 걸렸는지(§11 #9 안내 조건). */
export function hasActiveFilter(type: TypeTab, f: AdvancedFilters): boolean {
  return type !== 'ALL' || advancedCount(f) > 0
}

/** 지출 유형(고정·변동·미분류)은 지출 거래에만 있다. 수입 탭에서는 쓰지 않는다(B4, 2026-12-22 승인). */
export function expenseTypeUsable(type: TypeTab): boolean {
  return type !== 'INCOME'
}

export function toQuery(range: DateRange, type: TypeTab, f: AdvancedFilters): TransactionQuery {
  const n = normalizeAdvanced(f)
  const q: TransactionQuery = { from: range.from, to: range.to }
  if (type !== 'ALL') q.txType = type
  // 수입 탭에 지출 유형 조건이 남으면 결과가 항상 비므로 보내지 않는다.
  if (n.expenseType && expenseTypeUsable(type)) q.expenseType = n.expenseType
  if (n.category) q.category = n.category
  if (n.isAnomaly) q.isAnomaly = n.isAnomaly === 'true'
  if (n.includeExcluded) q.includeExcluded = true
  if (n.q) q.q = n.q
  return q
}
