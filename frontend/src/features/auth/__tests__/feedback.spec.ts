import { describe, expect, it } from 'vitest'
import { ApiError } from '@/api/errors'
import { splitNotice, toAuthFeedback } from '../feedback'

function httpErr(status: number, code: string | null, message: string | null, extra: Partial<ConstructorParameters<typeof ApiError>[0]> = {}) {
  return new ApiError({ kind: 'http', status, code, serverMessage: message, ...extra })
}

const MIN_LENGTH = '비밀번호는 8자 이상으로 입력해 주세요.'

describe('인증 오류 표시 변환', () => {
  it('400 errors[]는 아는 입력란에 붙이고, 모르는 필드뿐이면 폼 오류로', () => {
    const fb = toAuthFeedback(
      httpErr(400, 'INVALID_REQUEST', '입력값이 허용 범위를 벗어났습니다.', { fieldErrors: [{ field: 'password', reason: 'r', message: MIN_LENGTH }] }),
      ['email', 'password'],
    )
    expect(fb.fields).toEqual({ password: MIN_LENGTH })
    const unknown = toAuthFeedback(
      httpErr(400, 'INVALID_REQUEST', '지원하지 않는 입력 항목입니다.', { fieldErrors: [{ field: 'foo', reason: 'r', message: '이 요청에서 지원하지 않는 입력 항목입니다.' }] }),
      ['email'],
    )
    expect(unknown.fields).toEqual({})
    expect(unknown.form).toBe('지원하지 않는 입력 항목입니다.')
  })

  it('code로 입력란을 고른다(409 EMAIL_ALREADY_EXISTS → email). 문구로 판별하지 않는다', () => {
    const fb = toAuthFeedback(httpErr(409, 'EMAIL_ALREADY_EXISTS', '서버 문구'), ['email'], { EMAIL_ALREADY_EXISTS: 'email' })
    expect(fb.fields).toEqual({ email: '서버 문구' })
  })

  it('429는 서버 문구와 Retry-After만 쓴다(없으면 null)', () => {
    expect(toAuthFeedback(httpErr(429, 'TOO_MANY_REQUESTS', '1분 후 다시 요청해 주세요.', { retryAfterSeconds: 42 }), []).wait).toEqual({
      message: '1분 후 다시 요청해 주세요.',
      seconds: 42,
    })
    expect(toAuthFeedback(httpErr(429, 'TOO_MANY_REQUESTS', null), []).wait).toEqual({ message: '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', seconds: null })
  })

  it('503 RESOURCE_BUSY는 대기 안내, SERVICE_MAINTENANCE는 폼 오류 + 점검 안내 링크', () => {
    expect(toAuthFeedback(httpErr(503, 'RESOURCE_BUSY', 'busy', { retryAfterSeconds: 5 }), []).wait).toEqual({ message: 'busy', seconds: 5 })
    const m = toAuthFeedback(httpErr(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.'), [])
    expect(m.maintenance).toBe(true)
    expect(m.form).toBe('서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.')
  })

  it('401·500은 서버 문구, 네트워크 오류는 네트워크 문구, 취소·이전 세션은 무시', () => {
    expect(toAuthFeedback(httpErr(401, 'INVALID_CREDENTIALS', '이메일 또는 비밀번호가 올바르지 않습니다.'), []).form).toBe('이메일 또는 비밀번호가 올바르지 않습니다.')
    expect(toAuthFeedback(httpErr(500, 'INTERNAL_ERROR', null), []).form).toBe('서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
    expect(toAuthFeedback(new ApiError({ kind: 'network' }), []).form).toBe('네트워크 연결을 확인한 뒤 다시 시도해 주세요.')
    expect(toAuthFeedback(new ApiError({ kind: 'stale' }), []).ignore).toBe(true)
    expect(toAuthFeedback(new ApiError({ kind: 'canceled' }), []).ignore).toBe(true)
  })

  it('안내 문구를 첫 문장과 나머지로 나눈다', () => {
    expect(splitNotice('시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.')).toEqual({ title: '시도 횟수가 너무 많습니다.', detail: '잠시 후 다시 시도해 주세요.' })
    expect(splitNotice('1분 후 다시 요청해 주세요.')).toEqual({ title: '1분 후 다시 요청해 주세요.', detail: null })
  })
})
