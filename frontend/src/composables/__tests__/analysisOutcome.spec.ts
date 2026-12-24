// 조회 결과 구분: 대기·정상·데이터 부족·재무정보 미등록·부분 실패·전체 실패.
import { describe, expect, it } from 'vitest'
import { ApiContractError } from '@/api/contract'
import { ApiError } from '@/api/errors'
import { errorOutcome, outcomeOf, overallOf } from '../analysisOutcome'

const http = (status: number, code: string) => new ApiError({ kind: 'http', status, code })

describe('조회 결과 구분', () => {
  it.each([
    ['profileRequired', http(422, 'PROFILE_REQUIRED')],
    ['insufficientData', http(422, 'INSUFFICIENT_TRANSACTION_DATA')],
    ['limited', http(429, 'TOO_MANY_REQUESTS')],
    ['limited', http(503, 'SERVICE_STATUS_UNAVAILABLE')],
    ['limited', http(503, 'RESOURCE_BUSY')],
    ['maintenance', http(503, 'SERVICE_MAINTENANCE')],
    ['session', http(401, 'UNAUTHORIZED')],
    ['session', http(403, 'EMAIL_NOT_VERIFIED')],
    ['failed', http(422, 'AMOUNT_OUT_OF_RANGE')],
    ['failed', http(503, 'ANALYTICS_UNAVAILABLE')],
    ['failed', http(409, 'DATA_CHANGED')],
    ['failed', http(500, 'INTERNAL_ERROR')],
    ['failed', new ApiError({ kind: 'network' })],
    ['failed', new ApiContractError('runway')],
  ])('%s: %s', (expected, e) => {
    expect(errorOutcome(e)).toBe(expected)
  })

  it('대기는 실패와 다른 상태이고, 결과가 있으면 재확인 오류가 있어도 결과를 보여 준다', () => {
    expect(outcomeOf({ status: 'waiting', error: null })).toBe('waiting')
    expect(outcomeOf({ status: 'success', error: http(500, 'INTERNAL_ERROR') })).toBe('ready')
    expect(outcomeOf({ status: 'idle', error: null })).toBe('loading')
  })

  it('부분 실패와 전체 실패를 나누고, 대기·데이터 부족·미등록은 실패로 세지 않는다', () => {
    expect(overallOf(['ready', 'waiting', 'insufficientData', 'profileRequired'])).toBe('ready')
    expect(overallOf(['ready', 'failed'])).toBe('partialFailure')
    expect(overallOf(['waiting', 'limited'])).toBe('partialFailure')
    expect(overallOf(['failed', 'maintenance', 'limited'])).toBe('totalFailure')
    expect(overallOf(['failed', 'loading'])).toBe('loading')
  })
})
