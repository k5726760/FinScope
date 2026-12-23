// 거래 내역 조회 오류 표시. 분기는 상태·code로만 하고 message로 판별하지 않는다(API §1.5). 로그를 남기지 않는다.
import { ApiContractError } from '@/api/contract'
import { isApiError } from '@/api/errors'
import { TX_TEXT } from './texts'

export type TxFeedback =
  | { kind: 'ignore' }
  | { kind: 'wait'; message: string; seconds: number | null }
  | { kind: 'maintenance'; message: string }
  | { kind: 'message'; message: string; traceId: string | null }

const WAIT_CODES = new Set(['RESOURCE_BUSY', 'SERVICE_STATUS_UNAVAILABLE'])

export function toTxFeedback(e: unknown): TxFeedback {
  if (e instanceof ApiContractError) return { kind: 'message', message: TX_TEXT.serverError, traceId: null }
  if (!isApiError(e)) return { kind: 'message', message: TX_TEXT.network, traceId: null }
  if (e.isIgnorable) return { kind: 'ignore' }
  if (e.kind !== 'http') return { kind: 'message', message: TX_TEXT.network, traceId: null }
  // 401·미인증 403은 공통 HTTP 계층이 세션 종료·인증 안내로 보낸다.
  if (e.status === 401 || (e.status === 403 && e.code === 'EMAIL_NOT_VERIFIED')) return { kind: 'ignore' }
  if (e.status === 429) return { kind: 'wait', message: e.serverMessage ?? TX_TEXT.tooMany, seconds: e.retryAfterSeconds }
  // B5: 점검 503은 P7-4와 같이 서버 문구 + 점검 안내 링크, 오류 확인 번호 없음.
  if (e.status === 503 && e.code === 'SERVICE_MAINTENANCE') return { kind: 'maintenance', message: e.serverMessage ?? TX_TEXT.serverError }
  if (e.status === 503 && e.code !== null && WAIT_CODES.has(e.code)) {
    return { kind: 'wait', message: e.serverMessage ?? TX_TEXT.serverError, seconds: e.retryAfterSeconds }
  }
  const showTrace = e.status === null || e.status >= 500 || e.status === 400
  return { kind: 'message', message: e.serverMessage ?? TX_TEXT.serverError, traceId: showTrace ? e.traceId : null }
}
