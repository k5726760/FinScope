// 홈 화면 문구. [승인] 2026-12-23 P7-6 계획 D8, [명세] P7_FINAL_UI_SPEC §6.3·§6.4·§7·§11.
import type { RunwayResponse } from '@/api/types'
import { formatLocalDate } from '@/utils/format'

export const HOME_TEXT = {
  unverifiedTitle: '이메일 인증이 필요합니다.', // [승인]
  unverifiedDetail: '인증을 완료하면 거래 내역과 분석 결과를 이용할 수 있습니다.', // [승인]
  unverifiedAction: '이메일 인증하기', // [승인] 명세 §8.1.0
  unverifiedMyPage: '마이페이지로 이동', // [승인 2026-12-28] P7-11C1

  loading: '불러오는 중',
  retry: '다시 시도',
  detail: '자세히 보기',
  maintenanceLink: '점검 안내 보기',
  basisDate: (date: string) => `${formatLocalDate(date) ?? date} 기준`,

  // 핵심 금액
  kpiRegion: '잔액과 현금 흐름', // 화면에는 보이지 않는 영역 이름
  balance: '현재 잔액',
  longTermExpense: '장기 예상 월 지출', // [명세] D6
  longTermExpenseHelp: '평균적인 한 달(30.4375일) 기준 예상 지출입니다.', // [명세]
  netCashflow: '월 순현금흐름',
  kpiWaiting: '분석 중', // [승인]
  kpiUnknown: '확인할 수 없음', // [승인]
  staleBalance: '잔액 기준일이 35일 넘게 지났습니다.', // [승인]
  editProfile: '내 재무정보 수정', // [승인]
  profileFailed: '재무정보를 불러오지 못했습니다.', // 내 재무정보 화면과 같은 문구
  profileRequired: '재무정보를 등록하면 잔액 전망과 예산을 확인할 수 있습니다.', // [명세] §11 #1
  registerProfile: '내 재무정보 등록', // [명세]

  // 카드
  outlook: '잔액 전망',
  outlookFailed: '잔액 전망을 불러오지 못했습니다.', // [승인]
  budget: '일일 예산',
  budgetToday: '오늘의 예산', // [명세] D17
  budgetFailed: '일일 예산을 불러오지 못했습니다.', // [승인]
  budgetRemaining: '남은 예산',
  budgetSpent: '변동 지출',
  budgetUnavailable: '예산을 계산할 수 없습니다.', // [명세] §11 #2
  budgetUnavailableAverage: '분석에 필요한 거래 정보가 부족합니다.', // [명세] §11 #2
  budgetUnavailablePrevious: '이번 달 분석 결과가 아직 없습니다.', // [명세] §11 #2
  budgetAllUsed: '예산을 모두 사용했습니다.', // [명세] §11 #4
  budgetExceeded: '예산 초과', // [명세] §6.2
  spending: '소비 분석',
  spendingFailed: '소비 분석을 불러오지 못했습니다.', // [승인]
  spendingTotal: '이번 달 총 지출',
  spendingEmpty: '이번 달 지출 내역이 없습니다.', // [승인]
  spendingPending: '분석이 끝나면 값이 바뀔 수 있습니다.', // [명세] §7.3
  recent: '최근 거래',
  recentFailed: '거래 내역을 불러오지 못했습니다.', // 거래 내역 화면과 같은 문구
  recentEmpty: '등록된 거래가 없습니다.', // [승인]
  recentAll: '전체 거래 보기',
  register: '거래 등록',

  // 분석 품질 [명세] §11 #5·#6
  unresolved: '일부 거래 분석을 완료하지 못했습니다.',
  lowConfidence: '거래 내역이 충분하지 않아 분석 결과가 실제와 다를 수 있습니다.', // [승인]
  oldResult: '7일 이상 지난 분석 결과입니다.',
  oldResultDetail: (date: string) => `${date}에 만든 분석 결과를 표시하고 있습니다.`,

  // 분석 대기 [명세] §7
  checkAll: '분석 결과 확인',
  waitDone: '분석 결과가 표시되었습니다.',
} as const

/** 잔액 전망 상태 문장([명세] §6.4). 서버 상태와 날짜만 쓴다. */
export function outlookSentence(r: Pick<RunwayResponse, 'status' | 'shortageDate' | 'depletionDate' | 'depletesBeyondHorizon'>): string {
  if (r.status === 'SUSTAINABLE') return '현재 수입과 지출이 유지되면 잔액이 줄지 않을 것으로 예상됩니다.'
  if (r.status === 'CASH_SHORTAGE') return `${formatLocalDate(r.shortageDate) ?? ''}에 잔액이 부족해질 수 있습니다.`
  if (r.depletesBeyondHorizon) return '지출이 수입보다 많지만 앞으로 5년 안에는 잔액이 소진되지 않습니다.'
  return `${formatLocalDate(r.depletionDate) ?? ''}에 잔액이 소진될 것으로 예상됩니다.`
}
