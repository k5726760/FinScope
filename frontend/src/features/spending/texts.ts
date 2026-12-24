// 소비 분석 문구. [승인] 2026-12-24 P7-7 계획 D8, [명세] P7_FINAL_UI_SPEC §6.5·§6.7·§11, [시안] 확정 시안 03-spending.
export const SPENDING_TEXT = {
  periodGroup: '조회 기간',
  total: '총 소비 금액', // [시안]
  share: '소비 비중', // [시안]
  others: (n: number) => `그 밖의 ${n}개 카테고리`, // [승인]
  empty: '이 기간에 지출 내역이 없습니다.', // [승인]
  monthly: '월별 소비 비교', // [시안]
  monthlySpent: '소비 금액',
  partial: '집계 중인 달', // [명세] §6.5
  partialMonth: (month: string) => `${month}(집계 중)`,
  anomalies: '이상 지출 내역', // [시안]
  anomaliesFailed: '이상 지출 내역을 불러오지 못했습니다.', // [승인]
  anomaliesEmpty: '이 기간에 이상 지출이 없습니다.', // [명세] §11 #7
  anomaliesPending: '거래 내역을 분석하고 있습니다.', // [명세] §6.7
  baselineUnknown: '평소 지출 금액을 확인할 수 없습니다.', // [명세] §6.7
  baselineShort: '비교할 거래 내역이 부족합니다.', // [명세] §6.7
  excess: '평소 대비', // [명세] §6.7
  more: '더 보기',
  categories: '카테고리별 지출', // [승인]
  toTransactions: '거래 내역 보기',
  count: (n: number) => `${n.toLocaleString('ko-KR')}건`,
} as const
