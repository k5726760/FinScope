// F2(2026-12-22 승인): 최초 등록 동시 요청 판정은 상태·code·errors[].field와 요청 종류로만 한다(문구 비교 없음).
import { describe, expect, it } from 'vitest'
import { ApiError } from '@/api/errors'
import { toFinanceFeedback } from '../feedback'

const err = (status: number, code: string | null, fields: string[], message = '아무 문구') =>
  new ApiError({ kind: 'http', status, code, serverMessage: message, fieldErrors: fields.map((field) => ({ field, reason: 'r', message: null })) })

describe('toFinanceFeedback: 최초 등록 동시 요청(F2)', () => {
  it('최초 등록 + 400 INVALID_REQUEST + errors[].field "If-Match"만 → 충돌', () => {
    expect(toFinanceFeedback(err(400, 'INVALID_REQUEST', ['If-Match']), { creating: true })).toEqual({ kind: 'conflict' })
  })

  it('문구가 무엇이든 같은 판정(문구에 의존하지 않음)', () => {
    expect(toFinanceFeedback(err(400, 'INVALID_REQUEST', ['If-Match'], '전혀 다른 문구'), { creating: true })).toEqual({ kind: 'conflict' })
  })

  it('수정 요청(If-Match를 보냄)이거나 요청 종류를 모르면 충돌이 아니다', () => {
    expect(toFinanceFeedback(err(400, 'INVALID_REQUEST', ['If-Match']), { creating: false }).kind).toBe('fields')
    expect(toFinanceFeedback(err(400, 'INVALID_REQUEST', ['If-Match'])).kind).toBe('fields')
  })

  it('다른 상태·code·필드·errors 없음·필드가 섞임은 충돌이 아니다', () => {
    const creating = { creating: true }
    expect(toFinanceFeedback(err(400, 'INVALID_REQUEST', ['currentBalance']), creating).kind).toBe('fields')
    expect(toFinanceFeedback(err(400, 'INVALID_REQUEST', ['If-Match', 'currentBalance']), creating).kind).toBe('fields')
    expect(toFinanceFeedback(err(400, 'INVALID_REQUEST', []), creating).kind).toBe('message')
    expect(toFinanceFeedback(err(400, 'OTHER_CODE', ['If-Match']), creating).kind).toBe('fields')
    expect(toFinanceFeedback(err(422, 'INVALID_REQUEST', ['If-Match']), creating).kind).toBe('message')
    expect(toFinanceFeedback(err(400, 'INVALID_REQUEST', ['if-match']), creating).kind).toBe('fields')
  })

  it('기존 409 CONCURRENT_MODIFICATION 정책은 그대로', () => {
    expect(toFinanceFeedback(err(409, 'CONCURRENT_MODIFICATION', []))).toEqual({ kind: 'conflict' })
    expect(toFinanceFeedback(err(409, 'CONCURRENT_MODIFICATION', []), { creating: true })).toEqual({ kind: 'conflict' })
  })
})
