// 마이페이지 문구. [디자인] 최종 확정 시안 / [서버] 백엔드 확정 문구와 같은 글자 / [승인] 2026-12-24 P7-9 계획 D9 / [신규] 디자인 확인 대상
export const MYPAGE_TEXT = {
  profile: '프로필', // [디자인]
  account: '계정 관리', // [디자인]
  photo: '프로필 사진', // [디자인]
  photoRegister: '사진 등록', // [디자인]
  photoChange: '사진 변경', // [디자인]
  photoDelete: '사진 삭제', // [디자인]
  photoNeedsVerify: '이메일 인증 후 프로필 사진을 등록하거나 변경할 수 있습니다.', // [디자인]
  photoFailed: '사진을 불러오지 못했습니다.', // [승인]
  photoView: '프로필 사진 크게 보기', // [신규] 사진 버튼의 읽어 주는 이름
  defaultPhoto: '기본 프로필 이미지', // [디자인]
  myPhoto: '내 프로필 사진', // [신규] 이미지 설명
  retry: '다시 시도', // [공통]
  nickname: '닉네임', // [디자인]
  nicknameEmpty: '등록된 닉네임이 없습니다.', // [승인]
  register: '등록', // [디자인]
  change: '변경', // [디자인]
  email: '이메일', // [디자인]
  emailVerified: '인증된 이메일', // [명세] §8.2
  emailVerify: '이메일 인증하기', // [디자인]
  joined: '가입일', // [디자인]
  userId: '회원 번호', // [승인 2026-12-26] P7-10, 읽기 전용(인증 수단으로 쓰지 않는다)
  passwordLabel: '비밀번호', // [디자인]
  passwordChange: '비밀번호 변경', // [디자인]
  devices: '로그인 관리', // [승인 2026-12-24] 모든 기기 로그아웃 줄의 이름
  logoutAll: '모든 기기에서 로그아웃', // [승인]
  accountRow: '계정', // [디자인]
  withdraw: '회원 탈퇴', // [디자인]
  cancel: '취소', // [디자인]
  confirm: '확인', // [디자인]
  close: '닫기', // [디자인]
  leaveConfirm: '처리 중입니다. 화면을 나가면 결과를 확인하지 못할 수 있습니다. 나가시겠습니까?', // [승인]

  // 닉네임·사진 공통
  conflictTitle: '다른 곳에서 내 정보가 변경되었습니다.', // [승인]
  conflictDetail: '최신 정보를 확인한 뒤 다시 시도해 주세요.', // [승인]
  unknownTitle: '처리 결과를 확인할 수 없습니다.', // [승인]
  unknownSaveDetail: '반영되었는지 확인한 뒤 다시 시도해 주세요.', // [신규]
  meFailed: '내 정보를 불러오지 못했습니다.', // [승인] P7-6
  saving: '저장 중…', // [P7-4]

  // 닉네임
  nicknameRegisterTitle: '닉네임 등록', // [신규] 디자인 "닉네임 변경"에 맞춤
  nicknameChangeTitle: '닉네임 변경', // [디자인]
  nicknameRule: '2~12자의 한글, 영문, 숫자, 밑줄(_), 하이픈(-)을 사용할 수 있습니다.', // [승인]
  nicknameClear: '비워 두고 저장하면 닉네임이 삭제됩니다.', // [승인]
  nicknameCurrent: '현재 닉네임', // [신규]
  nicknameSaved: '닉네임이 저장되었습니다.', // [신규] 화면 낭독용
  nicknameDeleted: '닉네임이 삭제되었습니다.', // [신규] 화면 낭독용

  // 사진
  photoRegisterTitle: '프로필 사진 등록', // [디자인]
  photoChangeTitle: '프로필 사진 변경', // [신규] 디자인 "프로필 사진 등록"에 맞춤
  photoLead: '이미지 파일을 선택해 주세요.', // [디자인]
  photoNone: '선택된 파일 없음', // [디자인]
  photoPick: '파일 선택', // [디자인]
  photoFormats: 'JPG, JPEG, PNG · 최대 2MB', // [디자인]
  photoSize: '가로·세로 각각 64~4096px', // [디자인]
  photoPreview: '미리보기', // [신규]
  photoPreviewNote: '가운데를 기준으로 잘려 이 모습으로 저장됩니다.', // [승인]
  photoChecking: '사진을 확인하고 있습니다.', // [신규]
  photoCurrent: '현재 사진', // [신규]
  photoSaved: '프로필 사진이 저장되었습니다.', // [신규] 화면 낭독용
  photoDeleted: '프로필 사진이 삭제되었습니다.', // [신규] 화면 낭독용
  photoDeleteTitle: '프로필 사진을 삭제할까요?', // [디자인]
  photoDeleteDetail: '삭제하면 기본 프로필 이미지로 변경됩니다.', // [디자인]
  delete: '삭제', // [디자인]
  photoErrors: {
    empty: '사진 파일을 선택해 주세요.', // [서버]
    format: 'JPG, JPEG 또는 PNG 형식의 이미지 파일을 선택해 주세요.', // [서버]
    size: '2MB 이하의 이미지 파일을 선택해 주세요.', // [서버]
    dimensions: '지원하지 않는 이미지 크기입니다. 다른 이미지를 선택해 주세요.', // [서버]
    unreadable: '사진을 읽을 수 없습니다. 다른 사진을 선택해 주세요.', // [서버]
  },

  // 비밀번호·모든 기기 로그아웃
  currentPassword: '현재 비밀번호', // [디자인]
  requiredCurrentPassword: '현재 비밀번호를 입력해 주세요.', // [서버]
  passwordNote: '변경하면 모든 기기에서 로그아웃됩니다.', // [승인]
  logoutAllDetail: '현재 기기를 포함해 모든 기기에서 로그아웃됩니다.', // [승인]
  logoutAllAction: '로그아웃', // [공통]
  unknownLoginDetail: '다시 로그인한 뒤 확인해 주세요.', // [승인]

  // 회원 탈퇴
  withdrawAgree: '위 내용을 확인했습니다.', // [디자인]
  withdrawNext: '다음', // [신규] 마지막 확인 단계로
  withdrawLastTitle: '정말 탈퇴할까요?', // [신규] 마지막 확인
  withdrawLastTarget: '탈퇴할 계정', // [신규]
  withdrawing: '처리 중…', // [신규]
  withdrawUnknownTitle: '탈퇴 처리 결과를 확인할 수 없습니다.', // [명세] §11 #10
  withdrawUnknownDetail: '이 창을 닫으면 로그아웃됩니다.\n다시 로그인한 뒤 계정 상태를 확인해 주세요.', // [승인 2026-12-24] 명세 §11 #10에 첫 문장 추가
} as const
