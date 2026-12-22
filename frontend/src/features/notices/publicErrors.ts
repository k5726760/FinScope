// 공개 화면 오류 구분. 서로 다른 상태를 같은 오류로 다루지 않는다(없는 리소스 / 서비스 점검 / 통신·서버 실패).
import { isApiError } from '@/api/errors'

export type PublicErrorKind = 'not-found' | 'maintenance' | 'failed'

export function classifyPublicError(e: unknown): PublicErrorKind {
  if (!isApiError(e)) return 'failed'
  if (e.status === 404) return 'not-found'
  if (e.status === 503 && (e.code === 'SERVICE_MAINTENANCE' || e.code === 'SERVICE_STATUS_UNAVAILABLE')) return 'maintenance'
  return 'failed'
}
