import { afterEach, describe, expect, it } from 'vitest'
import { isAuthLinkPath, takeHashToken } from '../linkToken'

afterEach(() => window.history.replaceState(null, '', '/'))

describe('메일 링크 토큰', () => {
  it('#token을 읽고 주소에서 지운다(경로·쿼리는 유지)', () => {
    window.history.replaceState(null, '', '/password-reset?x=1#token=abc')
    expect(takeHashToken()).toBe('abc')
    expect(window.location.pathname + window.location.search + window.location.hash).toBe('/password-reset?x=1')
  })
  it('token이 없으면 null, 비어 있으면 빈 문자열', () => {
    window.history.replaceState(null, '', '/email-verification')
    expect(takeHashToken()).toBeNull()
    window.history.replaceState(null, '', '/email-verification#other=1')
    expect(takeHashToken()).toBeNull()
    expect(window.location.hash).toBe('')
    window.history.replaceState(null, '', '/email-verification#token=')
    expect(takeHashToken()).toBe('')
  })
  it('메일 링크 화면 경로만 401 로그인 이동 예외', () => {
    expect(isAuthLinkPath('/email-verification')).toBe(true)
    expect(isAuthLinkPath('/password-reset')).toBe(true)
    expect(isAuthLinkPath('/verify-required')).toBe(false)
    expect(isAuthLinkPath('/home')).toBe(false)
  })
})
