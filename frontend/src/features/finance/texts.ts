// 내 재무정보 화면 문구(P7-4). [디자인] 확정 시안 06·21, [명세] P7_FINAL_UI_SPEC·P7_UI_DESIGN의 유효 절, [서버] 서버 문구와 같은 형식, [P7-4] 이번 단계 신규.
// 서버 오류 응답의 message는 이 파일에서 만들지 않고 그대로 보여 준다.

export const FINANCE_TEXT = {
  intro: '잔액 및 소득 정보를 관리합니다.', // [디자인]
  sectionBalance: '잔액 정보', // [디자인]
  sectionIncome: '소득 정보', // [디자인]
  sectionSavings: '저축 목표', // [디자인]
  currentBalance: '현재 잔액', // [디자인]
  balanceAsOf: '잔액 기준일', // [디자인]
  incomeKind: '소득 유형', // [디자인]
  payCycle: '지급 주기', // [P7-4] D3 2단계
  kindRegular: '정기 소득', // [명세] D3
  kindIrregular: '비정기 소득', // [디자인]·[명세] D3
  kindNone: '소득 없음', // [명세] D3
  cycleMonthly: '매월', // [P7-4] 서버 표시 이름 "매월 지급"과 같은 뜻
  cycleBiweekly: '2주마다', // [P7-4] 서버 "2주마다 지급"
  cycleWeekly: '매주', // [P7-4] 서버 "매주 지급"
  cycleDaily: '근무일마다', // [P7-4] 서버 "근무일마다 지급"
  payAmountMonthly: '월 소득', // [디자인]
  payAmountPerPay: '회당 지급액', // [명세] P7_UI_DESIGN §11
  payAmountDaily: '일당', // [명세] P7_UI_DESIGN §11
  payday: '지급일', // [디자인]
  paydayOption: (day: number) => `매월 ${day}일`, // [디자인]
  paydayPlaceholder: '지급일 선택', // [P7-4]
  paydayHelp: '1일부터 28일까지 선택할 수 있습니다.', // [P7-4] 서버 범위 1~28
  payAnchorDate: '기준 지급일', // [서버] 필드 이름과 같음
  payAnchorDateHelp: '실제 급여 지급일 하루를 입력해 주세요.', // [P7-4] 2026-12-22 브라우저 확인에서 마지막 어절 줄바꿈으로 짧게 고침
  workDays: '근무 요일', // [서버]·[명세]
  workDaysHelp: '급여를 받는 근무 요일을 모두 선택해 주세요.', // [P7-4]
  expectedMonthlyIncome: '예상 월 소득', // [서버]·[명세] 오류 문구에 쓰는 이름
  expectedMonthlyIncomeLabel: '예상 월 소득 (선택)', // [P7-4 F7] 화면 라벨. P7-3 '닉네임 (선택)'과 같은 표기
  expectedMonthlyIncomeHelp: '잔액 전망에는 반영되지 않고 일일 예산 안내에만 쓰입니다.', // [P7-4 F7] 라벨과 겹치는 '선택 사항입니다.'만 뺐다
  irregularHelp: '정해진 지급일 없이 소득이 발생하는 경우 선택합니다.', // [디자인]
  noneHelp: '현재 받는 소득이 없는 경우 선택합니다.', // [P7-4]
  targetSavings: '목표 저축액', // [디자인] 오류 문구에 쓰는 이름
  targetSavingsLabel: '목표 저축액 (선택)', // [P7-4 F7] 화면 라벨. 디자인 도움말 '저축 목표는 선택 사항입니다.'는 라벨과 겹쳐 뺐다(2026-12-22 승인)
  staleBalance: '잔액 기준일이 35일 넘게 지났습니다. 현재 잔액과 기준일을 다시 확인해 주세요.', // [P7-4] 서버 staleBalance일 때만
  won: '원', // [디자인] 입력란 단위

  submitCreate: '등록', // [P7-4] 최초 등록
  submitUpdate: '저장', // [디자인]
  submittingCreate: '등록 중…', // [P7-4]
  submittingUpdate: '저장 중…', // [P7-4]

  loading: '재무정보를 불러오는 중입니다.', // [P7-4]
  notRegisteredTitle: '아직 등록된 재무정보가 없습니다.', // [P7-4] 프로필 404
  notRegisteredDetail: '아래 정보를 입력하고 등록해 주세요.', // [P7-4]
  loadFailed: '재무정보를 불러오지 못했습니다.', // [P7-4]
  retry: '다시 시도', // [명세] §12
  created: '재무정보를 등록했습니다.', // [P7-4] 201
  updated: '재무정보를 저장했습니다.', // [P7-4] 200
  noChange: '변경된 내용이 없습니다.', // [P7-4] 수정 화면에서 바뀐 값 없이 저장
  // [명세] P7_UI_DESIGN §13 409 문구 "다른 곳에서 먼저 변경되었습니다. 최신 내용을 불러온 뒤 다시 수정해 주세요."를
  // 원문 그대로 주요(상황)·보조(행동) 두 문장으로 나눠 표시한다(2026-12-22 실제 API 검증 뒤 가독성 보완 승인).
  conflictTitle: '다른 곳에서 먼저 변경되었습니다.',
  conflictGuide: '최신 내용을 불러온 뒤 다시 수정해 주세요.',
  conflictReload: '최신 내용 불러오기', // [명세] P7_UI_DESIGN §13
  conflictConfirm: '지금 입력한 내용은 저장되지 않고 최신 내용으로 바뀝니다.', // [P7-4] 버리기 전 확인(명세 §13)
  conflictConfirmYes: '최신 내용으로 바꾸기', // [P7-4]
  conflictConfirmNo: '취소', // [P7-4]
  // [P7-4] 최신 내용 조회(GET) 성공 뒤에만 표시. 처리 결과(주요)와 다음 행동(보조)을 나눈다(2026-12-22 가독성 보완 승인, 문구 원문 그대로).
  reloadedTitle: '최신 내용을 불러왔습니다.',
  reloadedDetail: '필요한 내용을 다시 수정해 주세요.',
  reloadFailed: '최신 내용을 불러오지 못했습니다. 잠시 후 다시 시도해 주세요.', // [P7-4]
  leaveConfirm: '저장하지 않은 변경 내용이 있습니다. 이 화면을 나가시겠습니까?', // [P7-4]
  network: '네트워크 연결을 확인한 뒤 다시 시도해 주세요.', // [P7-2] 공통
  serverError: '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', // [서버] INTERNAL_ERROR 기본
  traceId: (id: string) => `오류 확인 번호: ${id}`, // [P7-4] 500·알 수 없는 오류의 traceId(명세 §12)
  maintenanceLink: '점검 안내 보기', // [P7-4]
  tooMany: '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', // [서버]·[디자인] Retry-After 없는 429 기본

  selectKind: '소득 유형을 선택해 주세요.', // [P7-4]
  selectCycle: '지급 주기를 선택해 주세요.', // [P7-4]
  selectPayday: '지급일을 선택해 주세요.', // [P7-4]
  selectWorkDays: '근무 요일을 하나 이상 선택해 주세요.', // [P7-4]
} as const

/** 받침이 있으면 a, 없으면 b(서버 InputErrorMessages와 같은 규칙: 마지막 글자가 한글일 때만 판단, 아니면 a). */
function josa(word: string, a: string, b: string): string {
  const last = word.charCodeAt(word.length - 1)
  if (last < 0xac00 || last > 0xd7a3) return word + a
  return word + ((last - 0xac00) % 28 === 0 ? b : a)
}

/** 서버와 같은 형식의 입력 검사 문구(InputErrorMessages.required·amountFormat·amountRange·notFuture). */
export const FINANCE_VALIDATION = {
  required: (label: string) => `${josa(label, '을', '를')} 입력해 주세요.`,
  amountFormat: (label: string) => `${josa(label, '은', '는')} 숫자만 입력해 주세요.`,
  amountRange: (label: string) => `${josa(label, '은', '는')} 0원 이상 999,999,999,999원 이하로 입력해 주세요.`,
  notFuture: (label: string) => `${josa(label, '은', '는')} 오늘(한국 시간) 또는 그 이전 날짜로 입력해 주세요.`,
} as const
