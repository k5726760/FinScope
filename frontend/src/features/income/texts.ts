// 소득 변화 분석 화면 문구. [승인] 2026-12-24 P7-8 계획 D8·D10과 추가 조건, [디자인] 05-income, [서버] 서버 문구와 같음, [P7-8] 구현하며 새로 쓴 문구.
import type { PayCycle } from '@/api/types'
import { FINANCE_TEXT as F } from '@/features/finance/texts'

export const CYCLE_LABEL: Record<PayCycle, string> = {
  MONTHLY: F.cycleMonthly,
  BIWEEKLY: F.cycleBiweekly,
  WEEKLY: F.cycleWeekly,
  DAILY: F.cycleDaily,
  NONE: F.kindNone,
  IRREGULAR: F.kindIrregular,
}

export const INCOME_TEXT = {
  // 소득 조건
  conditions: '소득 조건', // [디자인]
  currentIncome: '현재 월 소득', // [디자인]
  newIncome: '변경 월 소득', // [디자인]
  newIncomeName: '변경할 월 소득', // [서버] 오류 문구에 쓰는 이름
  targetSavings: '목표 저축액 (선택)', // 내 재무정보와 같은 표기
  irregularCurrent: '비정기 소득은 월 소득 0원으로 계산합니다.', // [P7-8] SPEC §3.E 확정 소득 0원
  details: '상세 조건', // [승인] D9
  cycle: '변경 후 소득 유형', // [P7-8]
  cycleSame: (current: string) => `현재와 같음 (${current})`, // [P7-8]
  cycleRequired: '변경할 소득 유형을 함께 입력해 주세요.', // [서버]
  submit: '전망 비교하기', // [디자인]
  submitting: '비교 중…', // [P7-8] 저장 중…과 같은 형식
  notSaved: '계산 결과는 저장되지 않으며 재무정보도 바뀌지 않습니다.', // [승인] D10
  changed: '입력한 조건이 바뀌었습니다. 다시 비교해 주세요.', // [승인] D10

  // 결과
  result: '소득 변화에 따른 잔액 전망', // [디자인]
  idle: '변경 월 소득을 입력하면 기존 전망과 비교할 수 있습니다.', // [P7-8]
  resultFailed: '전망을 비교하지 못했습니다.', // [P7-8]
  applied: '적용한 조건', // [P7-8]
  appliedIncome: (won: string) => `월 소득 ${won}`, // [P7-8]
  appliedSavings: (won: string) => `목표 저축액 ${won}`, // [P7-8]
  adjusted: (won: string) => `지급 주기에 맞춰 월 ${won}으로 계산했습니다.`, // [승인] D10
  expectedOnly: (won: string) => `예상 월 소득 ${won}은 참고용이며 계산에는 0원을 적용했습니다.`, // [P7-8] API §5.4 대상 IRREGULAR
  stopped: '소득이 중단된 경우의 전망입니다.', // [승인] 계획 §2.4 소득 0원 구분
  unchanged: '현재 소득과 같은 조건입니다.', // [P7-8] changeType UNCHANGED
  sustainable: '변경한 소득과 현재 지출이 유지되면 잔액이 줄지 않을 것으로 예상됩니다.', // [P7-8] 명세 §6.4 문장을 변경 후 기준으로
  compareTable: '월말 예상 잔액 비교', // [P7-8] 표 제목
  legend: '범례', // 화면에는 보이지 않는 이름
  checking: '기존 전망과 기준을 확인하고 있습니다.', // [P7-8]
  mismatch: '기존 전망과 계산 기준이 달라 비교 차트를 표시하지 않습니다. 다시 비교해 주세요.', // [P7-8] 추가 조건 5
  baselineFailed: '기존 전망을 불러오지 못해 비교할 수 없습니다.', // [P7-8]

  // 월 순현금흐름
  cashflow: '월 순현금흐름 비교', // [디자인]
  before: '기존', // [디자인]
  after: '변경', // [디자인]
  difference: '차이', // [디자인]

  // 저축과 추가 소비
  savings: '저축과 추가 소비', // [P7-8] 카드 제목
  achievable: '목표 저축이 가능합니다.', // [승인] D10
  shortfall: (won: string) => `목표보다 매달 ${won} 부족합니다.`, // [승인] D10
  noTarget: '저축 목표가 없습니다.', // [승인] D10
  reduce: (won: string) => `목표를 채우려면 매달 지출을 ${won} 줄여야 합니다.`, // [승인] D10
  cannotReduce: '지출을 줄이는 것만으로는 목표를 채울 수 없습니다.', // [승인] D10
  breakEven: (won: string) => `적자를 없애려면 매달 지출을 ${won} 줄여야 합니다.`, // [P7-8] 계획 §2.4 필요한 지출 감소액
  extra: '늘어난 소득으로 더 쓸 수 있는 금액', // [승인] D10
  extraMonthly: '한 달', // [P7-8]
  extraDaily: '하루', // [P7-8]
  extraHelp: '소득이 늘어난 만큼에서 저축과 부족한 생활비를 뺀 금액입니다.', // [승인] D10
  extraCaution: '모두 써도 된다는 뜻은 아닙니다. 예상보다 지출이 늘면 잔액이 줄어들 수 있습니다.', // [P7-8] 추가 조건 4
  riskShortage: '잔액이 부족해질 수 있는 날이 있습니다.', // [승인] D8
} as const
