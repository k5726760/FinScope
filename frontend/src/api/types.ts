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
