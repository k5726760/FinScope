// 요청 결과가 확정됐는지 판단한다. 서버가 거부 이유를 분명히 알려 준 응답만 "반영되지 않음"으로 보고, 나머지는 결과를 단정하지 않는다.
import type { AuthFeedback } from '@/features/auth/feedback'

/**
 * 결과를 알 수 없는 실패인지: 연결 오류·시간 초과·500·계약과 다른 성공 응답(200·202 등)·서버 code가 없는 응답.
 * 확정된 거부: 서버 code가 있는 4xx, 429, 503(점검·상태 확인 불가·처리 지연, 서버가 아무것도 반영하지 않는다).
 */
export function isUndetermined(fb: AuthFeedback): boolean {
  if (fb.ignore || fb.wait || fb.maintenance) return false
  return fb.status === null || fb.status >= 500 || fb.status < 400 || fb.code === null
}
