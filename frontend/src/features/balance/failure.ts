// 다시 요청해도 같은 결과인 오류의 서버 문구. 이 경우에는 [다시 시도]를 두지 않는다(P7-8 계획 §2.4).
import { isApiError } from '@/api/errors'

const FIXED = new Set(['INSUFFICIENT_TRANSACTION_DATA', 'AMOUNT_OUT_OF_RANGE'])

export function fixedMessage(e: unknown): string | null {
  return isApiError(e) && e.status === 422 && e.code !== null && FIXED.has(e.code) ? e.serverMessage : null
}
