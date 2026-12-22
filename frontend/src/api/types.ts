// 서버 응답 타입(API.md 기준). 필드를 추측해 더하지 않는다.

export type Role = 'ROLE_USER' | 'ROLE_ADMIN'

/** GET /api/v1/me (API §2.4, PX X1, PY Y1·Y2) */
export interface MeResponse {
  userId: number
  email: string
  createdAt: string
  role: Role
  emailVerified: boolean
  nickname: string | null
  hasProfileImage: boolean
  profileImageUpdatedAt: string | null
}

export type ServiceMode = 'ON' | 'OFF' | 'UNKNOWN'

/** GET /api/v1/service-status (API §9) */
export interface ServiceStatusResponse {
  mode: ServiceMode
  message: string | null
  expectedEndAt: string | null
  checkedAt: string | null
}

/** GET /api/v1/notices 항목·GET /api/v1/notices/{id} (API §9.4). 시각은 KST 초 단위. title·body는 일반 텍스트 */
export interface NoticeView {
  id: number
  title: string
  body: string
  pinned: boolean
  publishedAt: string
  publishStartsAt: string | null
  publishEndsAt: string | null
  updatedAt: string
}

/** GET /api/v1/notices (API §9.4). pinned는 첫 페이지(cursor 없음)에만 있고 그 밖 페이지는 [] */
export interface NoticePage {
  pinned: NoticeView[]
  items: NoticeView[]
  nextCursor: string | null
  hasNext: boolean
}

/** GET /api/v1/maintenance 항목 (API §9.4) */
export interface MaintenanceWindowView {
  id: number
  title: string
  body: string
  scheduledStartAt: string
  scheduledEndAt: string
}

/** GET /api/v1/maintenance (API §9.4). current: 시작 ≤ 지금 < 종료, upcoming: 시작 > 지금. 둘 다 SCHEDULED, 시작 시각·id 순 */
export interface MaintenanceView {
  current: MaintenanceWindowView[]
  upcoming: MaintenanceWindowView[]
}

/** POST /api/v1/auth/login 200 (API §2.4). accessToken은 로그·화면에 남기지 않는다 */
export interface LoginResponse {
  accessToken: string
  tokenType: string
  expiresIn: number
}

/** POST /api/v1/auth/signup 201 (API §2.4). 응답 3필드 그대로 */
export interface SignupResponse {
  userId: number
  email: string
  createdAt: string
}

/** 202 안내 본문(재설정 요청·인증 메일 재요청, API §9.2). message는 서버 문구 그대로 보여 준다 */
export interface AcceptedMessage {
  message: string
}
