import { describe, expect, it } from 'vitest'
import { decideAccess, safeRedirect, type GuardContext } from '../guards'

const base: GuardContext = { authenticated: true, emailVerified: true, isAdmin: false, maintenanceOn: false }

describe('decideAccess (점검 → 인증 → 이메일 인증 → 역할)', () => {
  it('공개 화면은 항상 허용', () => {
    expect(decideAccess('public', '/notices', { ...base, authenticated: false, maintenanceOn: true })).toEqual({ allow: true })
  })
  it('점검 중이면 로그인 화면이 필요한 일반 사용자 경로는 점검 안내로(로그인 여부보다 먼저)', () => {
    expect(decideAccess('verified', '/home', { ...base, authenticated: false, maintenanceOn: true })).toEqual({
      allow: false,
      redirect: { path: '/maintenance' },
    })
  })
  it('점검 중에도 관리자는 통과', () => {
    expect(decideAccess('admin', '/admin', { ...base, isAdmin: true, maintenanceOn: true })).toEqual({ allow: true })
  })
  it('비로그인은 로그인으로, 돌아올 경로 포함', () => {
    expect(decideAccess('verified', '/spending?period=LAST_MONTH', { ...base, authenticated: false })).toEqual({
      allow: false,
      redirect: { path: '/login', query: { redirect: '/spending?period=LAST_MONTH' } },
    })
  })
  it('로그인 상태에서 로그인·회원가입 화면은 홈으로', () => {
    expect(decideAccess('guest', '/login', base)).toEqual({ allow: false, redirect: { path: '/home' } })
  })
  it('이메일 미인증은 금융 화면 대신 인증 안내, 마이페이지는 허용', () => {
    const ctx = { ...base, emailVerified: false }
    expect(decideAccess('verified', '/home', ctx)).toEqual({ allow: false, redirect: { path: '/verify-required' } })
    expect(decideAccess('user', '/mypage', ctx)).toEqual({ allow: true })
  })
  it('인증 여부를 모르면 막지 않는다(서버 403에 맡김)', () => {
    expect(decideAccess('verified', '/home', { ...base, emailVerified: null })).toEqual({ allow: true })
  })
  it('관리자 화면은 관리자만', () => {
    expect(decideAccess('admin', '/admin', base)).toEqual({ allow: false, redirect: { path: '/home' } })
    expect(decideAccess('admin', '/admin', { ...base, isAdmin: true })).toEqual({ allow: true })
  })
})

describe('safeRedirect', () => {
  it('내부 경로만 허용', () => {
    expect(safeRedirect('/spending?period=THIS_MONTH')).toBe('/spending?period=THIS_MONTH')
    for (const bad of ['https://evil.test', '//evil.test', '/\\evil.test', 'home', '/javascript:alert(1)', null, 3]) {
      expect(safeRedirect(bad)).toBe('/home')
    }
  })
})
