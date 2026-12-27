// 관리 기록 표시. 모르는 작업·항목은 숨기지 않고 서버 값을 그대로 보여 준다. 구조화된 값만 쓰고 문장을 해석하지 않는다.
import type { AuditLog } from '@/api/types'

const ACTION: Record<string, string> = {
  BOOTSTRAP_PROMOTE: '최초 관리자 지정',
  ROLE_GRANT: '관리자 권한 부여',
  ROLE_REVOKE: '관리자 권한 회수',
  NOTICE_CREATE: '공지 작성',
  NOTICE_UPDATE: '공지 수정',
  NOTICE_DELETE: '공지 삭제',
  NOTICE_PUBLISH: '공지 게시',
  NOTICE_UNPUBLISH: '공지 게시 취소',
  MAINTENANCE_WINDOW_CREATE: '점검 일정 등록',
  MAINTENANCE_WINDOW_UPDATE: '점검 일정 수정',
  MAINTENANCE_WINDOW_CANCEL: '점검 일정 취소',
  SERVICE_MODE_ON: '서비스 점검 시작·수정',
  SERVICE_MODE_OFF: '서비스 점검 종료',
  SERVICE_MODE_EMERGENCY_OFF: '서비스 점검 비상 종료',
  ACCOUNT_WITHDRAWAL: '회원 탈퇴',
}

const FIELD: Record<string, string> = {
  title: '제목',
  body: '본문',
  pinned: '고정',
  publishStartsAt: '공개 시작 시각',
  publishEndsAt: '공개 종료 시각',
  scheduledStartAt: '시작 예정 시각',
  scheduledEndAt: '종료 예정 시각',
  status: '상태',
  enabled: '점검 여부',
  message: '안내 문구',
  expectedEndAt: '예상 종료 시각',
}

/** 서버 명령으로 실행한 작업(화면에서 한 일이 아니라 행위자 번호가 없다). */
const COMMANDS = new Set(['BOOTSTRAP_PROMOTE', 'SERVICE_MODE_EMERGENCY_OFF'])

/** 점검이 켜진 채 안내만 바꿔도 서버 작업 이름은 SERVICE_MODE_ON이다. 켜고 끈 값이 있으면 그 값으로 나눈다. */
export function actionLabel(a: AuditLog): string {
  if (a.action === 'SERVICE_MODE_ON' && a.detail?.toEnabled === true) {
    if (a.detail.fromEnabled === false) return '서비스 점검 시작'
    if (a.detail.fromEnabled === true) return '서비스 점검 안내 수정'
  }
  return ACTION[a.action] ?? a.action
}

export function targetLabel(a: AuditLog): string {
  const id = a.targetId
  if (a.targetType === 'SERVICE_MODE') return '서비스 점검'
  const name = a.targetType === 'USER' ? '회원 번호' : a.targetType === 'NOTICE' ? '공지' : a.targetType === 'MAINTENANCE_WINDOW' ? '점검 일정' : a.targetType
  return id === null ? name : `${name} ${id}`
}

export function actorLabel(a: AuditLog): string {
  if (a.actorUserId !== null) return `회원 번호 ${a.actorUserId}`
  return COMMANDS.has(a.action) ? '서버 명령' : '탈퇴한 회원'
}

/** 바뀐 항목 이름. 없으면 null. */
export function changedLabel(a: AuditLog): string | null {
  const fields = a.detail?.changedFields
  if (!Array.isArray(fields)) return null
  const names = fields.filter((f): f is string => typeof f === 'string').map((f) => FIELD[f] ?? f)
  return names.length > 0 ? `변경 항목: ${names.join(', ')}` : null
}
