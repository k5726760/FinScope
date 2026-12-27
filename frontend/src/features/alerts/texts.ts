// 알림 화면 문구. [승인 2026-12-26] P7-10 계획에서 확인받은 문구, 나머지는 디자인 확인 대상. 서버 오류 문구는 서버 응답을 그대로 쓴다.
export const ALERT_TEXT = {
  tabsLabel: '읽음 상태',
  all: '전체',
  unreadOnly: '읽지 않음',
  loading: '알림을 불러오고 있습니다.',
  failed: '알림을 불러오지 못했습니다.',
  empty: '알림이 없습니다.', // [승인]
  emptyUnread: '읽지 않은 알림이 없습니다.', // [승인]
  unreadMark: '읽지 않음', // [승인] 점과 함께 보이는 글자
  anomaly: '평소보다 큰 지출이 있습니다.', // [승인]
  budget: '일일 예산을 초과했습니다.', // [승인]
  spent: '지출',
  budgetAmount: '예산',
  over: '초과',
  expectedIncome: '예상 소득 기준', // [승인]
  deleted: '삭제된 거래', // [승인]
  refunded: '취소된 거래', // [승인]
  anomalyDate: '거래일', // [승인] alertDate = 거래일
  budgetDate: '예산 초과일', // [승인] alertDate = 지출 합계가 예산을 넘은 날
  open: '거래 보기', // [승인]
  read: '읽음 처리', // [승인]
  reading: '처리 중',
  readFailed: '알림을 읽음 상태로 변경하지 못했습니다.',
  readDone: '알림을 읽음 상태로 변경했습니다.',
  staleList: '최신 알림을 불러오지 못했습니다.',
  more: '더 보기',
  moreLoading: '불러오는 중',
  moreFailed: '다음 알림을 불러오지 못했습니다.',
  retry: '다시 시도',
} as const
