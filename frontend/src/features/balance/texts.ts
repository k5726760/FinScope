// 잔액 전망 화면 문구. [승인] 2026-12-24 P7-8 계획 D3·D8·D10과 추가 조건, [명세] P7_FINAL_UI_SPEC §6.4·§11, [디자인] 04-balance, [P7-8] 구현하며 새로 쓴 짧은 이름.
export const BALANCE_TEXT = {
  // 지표
  kpiRegion: '잔액과 현금 흐름', // 화면에는 보이지 않는 영역 이름(홈과 같음)
  sixMonths: (monthEnd: string) => `${monthEnd} 예상 잔액`, // [명세] §6.4
  sixMonthsUnknown: '6개월 뒤 예상 잔액', // [P7-8] 기준 월을 아직 모를 때
  expectedBasis: (net: string) => `예상 소득 기준 ${net}`, // [명세] §6.4 비정기 소득 보조 값

  // 예상 잔액 차트
  chart: '예상 잔액', // [디자인]
  monthEndOnly: '매월 말 예상 잔액입니다.', // [승인] D3
  savingsNotDeducted: '목표 저축액은 빼지 않았습니다.', // [승인] 추가 조건(목표 저축 미차감 안내)
  rangeGroup: '전망 기간', // 화면에는 보이지 않는 묶음 이름
  range12: '12개월', // [명세]
  range60: '전체 5년', // [승인] D3
  beyondRange: (label: string) => `${label}은 전체 5년에서 확인할 수 있습니다.`, // [승인] D3
  depletionMark: (day: string) => `소진 예상 ${day}`, // [승인] D3
  shortageMark: (day: string) => `부족 예상 ${day}`, // [승인] D3
  midMonth: (day: string, month: string, amount: string) =>
    `${day}에는 잔액이 0원 이하로 내려가지만, 그 뒤 소득이 들어와 ${month} 말에는 ${amount}이 될 것으로 예상됩니다.`, // [승인] D3

  // 전망 요약
  summary: '전망 요약', // [디자인]
  minBalance: '최저 예상 잔액', // [명세]
  longTermExpense: '장기 예상 월 지출', // [명세] D6
  netCashflow: '월 순현금흐름', // [명세]
  shortageDate: '부족 시작일', // [명세]
  recoveryDate: '회복일', // [명세]
  noRecovery: '계산 기간 안에 회복하지 않습니다.', // [명세]
  sameDay: '같은 날 회복', // [P7-8]
  remaining: '남은 기간', // [명세]
  depletionMonth: '소진 예정 월', // [명세]
  days: (n: number) => `${n}일`, // [승인] D4
  months: (n: string) => `${n}개월`, // [명세]

  // 예상 지출 상세
  detail: '예상 지출 상세', // [승인] D10
  detailFailed: '예상 지출을 불러오지 못했습니다.', // [P7-8] 홈 카드와 같은 형식
  predicted: (month: string) => `${month} 예상 지출`, // [P7-8]
  fixedTotal: '월 고정비', // [P7-8]
  fixedList: '고정비 항목', // [P7-8]
  fixedUnknown: '고정비를 구분할 수 없습니다.', // [P7-8] fixedBreakdownAvailable=false
  fixedNone: '고정비가 없습니다.', // [P7-8]
  billingDay: (day: number) => `매월 ${day}일`, // [P7-8]
  variableAverage: '하루 평균 변동 지출', // [P7-8]
  totalAverage: '하루 평균 지출', // [P7-8] 고정비를 포함한 평균
} as const
