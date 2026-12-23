import { describe, expect, it } from 'vitest'
import { ApiContractError } from '@/api/contract'
import { ApiError } from '@/api/errors'
import { toEditFeedback } from '../editFeedback'

const http = (status: number, code: string | null, extra: Partial<ConstructorParameters<typeof ApiError>[0]> = {}) =>
  new ApiError({ kind: 'http', status, code, serverMessage: `서버 문구 ${status}`, traceId: 't-9', ...extra })

describe('거래 쓰기 오류 분기(상태·code·field로만)', () => {
  it('취소·이전 세대·401·미인증 403은 화면이 무시한다(공통 계층 처리)', () => {
    expect(toEditFeedback(new ApiError({ kind: 'canceled' })).kind).toBe('ignore')
    expect(toEditFeedback(new ApiError({ kind: 'stale' })).kind).toBe('ignore')
    expect(toEditFeedback(http(401, 'UNAUTHORIZED')).kind).toBe('ignore')
    expect(toEditFeedback(http(403, 'EMAIL_NOT_VERIFIED')).kind).toBe('ignore')
  })

  it('네트워크·시간 초과는 처리 결과를 알 수 없음', () => {
    expect(toEditFeedback(new ApiError({ kind: 'network' }))).toEqual({ kind: 'uncertain' })
    expect(toEditFeedback(new ApiError({ kind: 'timeout' }))).toEqual({ kind: 'uncertain' })
  })

  it('409 세 가지를 code로 구분한다(문구로 판별하지 않음)', () => {
    expect(toEditFeedback(http(409, 'CONCURRENT_MODIFICATION'))).toEqual({ kind: 'conflict' })
    expect(toEditFeedback(http(409, 'TRANSACTION_NOT_EDITABLE'))).toEqual({ kind: 'notEditable', message: '서버 문구 409' })
    expect(toEditFeedback(http(409, 'IDEMPOTENCY_KEY_REUSED'))).toEqual({ kind: 'keyReused', message: '서버 문구 409', traceId: 't-9' })
    // 문구가 같아도 code가 다르면 충돌로 보지 않는다.
    expect(toEditFeedback(http(409, 'OTHER', { serverMessage: '최신 데이터와 일치하지 않아 수정할 수 없습니다.' })).kind).toBe('message')
  })

  it('404·429·503 점검·503 대기', () => {
    expect(toEditFeedback(http(404, 'RESOURCE_NOT_FOUND'))).toEqual({ kind: 'notFound', message: '서버 문구 404' })
    expect(toEditFeedback(http(429, 'TOO_MANY_REQUESTS', { retryAfterSeconds: 30 }))).toEqual({ kind: 'wait', message: '서버 문구 429', seconds: 30 })
    expect(toEditFeedback(http(503, 'SERVICE_MAINTENANCE'))).toEqual({ kind: 'maintenance', message: '서버 문구 503' })
    expect(toEditFeedback(http(503, 'RESOURCE_BUSY', { retryAfterSeconds: 5 }))).toEqual({ kind: 'wait', message: '서버 문구 503', seconds: 5 })
  })

  it('400 입력 오류는 입력란에 붙이고, 붙일 수 없는 오류는 폼 오류와 확인 번호로', () => {
    const fields = toEditFeedback(
      http(400, 'INVALID_REQUEST', {
        fieldErrors: [
          { field: 'amount', reason: 'range', message: '금액 범위' },
          { field: 'amount', reason: 'other', message: '두 번째는 버림' },
          { field: 'description', reason: 'blank', message: null },
        ],
      }),
    )
    expect(fields).toEqual({ kind: 'fields', fields: { amount: '금액 범위', description: '서버 문구 400' }, form: null, traceId: null })
    const header = toEditFeedback(http(400, 'INVALID_REQUEST', { fieldErrors: [{ field: 'If-Match', reason: 'required', message: '헤더 필요' }] }))
    expect(header).toEqual({ kind: 'fields', fields: {}, form: '서버 문구 400', traceId: 't-9' })
  })

  it('500·계약 위반·알 수 없는 오류', () => {
    expect(toEditFeedback(http(500, 'INTERNAL_ERROR'))).toEqual({ kind: 'message', message: '서버 문구 500', traceId: 't-9' })
    expect(toEditFeedback(new ApiContractError('x'))).toEqual({ kind: 'message', message: '잠시 후 다시 시도해 주세요.', traceId: null })
    expect(toEditFeedback(new Error('x'))).toEqual({ kind: 'message', message: '네트워크 연결을 확인한 뒤 다시 시도해 주세요.', traceId: null })
  })
})
