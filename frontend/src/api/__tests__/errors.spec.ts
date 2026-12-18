import { AxiosError, AxiosHeaders, CanceledError, type InternalAxiosRequestConfig } from 'axios'
import { describe, expect, it } from 'vitest'
import { ApiError, parseRetryAfter, toApiError } from '../errors'

const cfg = { headers: new AxiosHeaders() } as InternalAxiosRequestConfig

function httpError(status: number, data: unknown, headers: Record<string, string> = {}) {
  return new AxiosError('x', undefined, cfg, {}, {
    status,
    statusText: '',
    data,
    headers: new AxiosHeaders(headers),
    config: cfg,
  })
}

describe('parseRetryAfter', () => {
  const now = Date.parse('2026-12-18T00:00:00Z')
  it('초 정수와 소수(올림)', () => {
    expect(parseRetryAfter('30', now)).toBe(30)
    expect(parseRetryAfter('1.2', now)).toBe(2)
    expect(parseRetryAfter(5, now)).toBe(5)
  })
  it('HTTP 날짜는 남은 초(올림), 지난 날짜는 0', () => {
    expect(parseRetryAfter('Fri, 18 Dec 2026 00:00:10 GMT', now)).toBe(10)
    expect(parseRetryAfter('Thu, 17 Dec 2026 00:00:00 GMT', now)).toBe(0)
  })
  it('해석할 수 없으면 null', () => {
    expect(parseRetryAfter(undefined, now)).toBeNull()
    expect(parseRetryAfter('', now)).toBeNull()
    expect(parseRetryAfter('soon', now)).toBeNull()
    expect(parseRetryAfter('-5', now)).toBeNull()
  })
})

describe('toApiError', () => {
  it('공통 오류 본문을 그대로 옮긴다', () => {
    const e = toApiError(
      httpError(
        400,
        {
          code: 'INVALID_REQUEST',
          message: '입력값을 확인해 주세요.',
          traceId: 'trace-1',
          errors: [{ field: 'payday', reason: 'must be between 1 and 28', message: '지급일은 1~28일' }, { bad: 1 }],
        },
      ),
    )
    expect(e).toBeInstanceOf(ApiError)
    expect(e.kind).toBe('http')
    expect(e.status).toBe(400)
    expect(e.code).toBe('INVALID_REQUEST')
    expect(e.serverMessage).toBe('입력값을 확인해 주세요.')
    expect(e.traceId).toBe('trace-1')
    expect(e.fieldErrors).toEqual([{ field: 'payday', reason: 'must be between 1 and 28', message: '지급일은 1~28일' }])
  })
  it('Retry-After와 X-Request-Id 헤더를 읽는다(본문 traceId가 없을 때)', () => {
    const e = toApiError(httpError(429, { code: 'TOO_MANY_REQUESTS' }, { 'retry-after': '42', 'x-request-id': 'req-9' }))
    expect(e.retryAfterSeconds).toBe(42)
    expect(e.traceId).toBe('req-9')
  })
  it('본문이 JSON이 아니어도 상태 코드는 유지', () => {
    const e = toApiError(httpError(502, '<html>'))
    expect(e.status).toBe(502)
    expect(e.code).toBeNull()
  })
  it('응답 없음·타임아웃·취소를 구분한다', () => {
    expect(toApiError(new AxiosError('net', 'ERR_NETWORK', cfg)).kind).toBe('network')
    expect(toApiError(new AxiosError('t', 'ECONNABORTED', cfg)).kind).toBe('timeout')
    const canceled = toApiError(new CanceledError())
    expect(canceled.kind).toBe('canceled')
    expect(canceled.isIgnorable).toBe(true)
  })
})
