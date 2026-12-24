// 라우트 접근 판단(순수 함수). 순서: 점검 → 인증 → 이메일 인증 → 역할.
// 화면 쪽 제한은 사용 편의일 뿐 보안 경계가 아니다. 실제 권한은 서버가 모든 요청에서 다시 확인한다.

export type RouteAccess = 'public' | 'guest' | 'user' | 'verified' | 'admin'

export interface GuardContext {
  authenticated: boolean
  /** null = 아직 모름(내 정보 미조회·실패). 미인증으로 단정하지 않고 주소를 유지한다. 금융 화면 대신 확인 안내를 보여 주는 일은 App이 한다. */
  emailVerified: boolean | null
  isAdmin: boolean
  maintenanceOn: boolean
}

export type GuardDecision =
  | { allow: true }
  | { allow: false; redirect: { path: string; query?: Record<string, string> } }

const ALLOW: GuardDecision = { allow: true }

export function decideAccess(access: RouteAccess, fullPath: string, ctx: GuardContext): GuardDecision {
  const needsLogin = access === 'user' || access === 'verified' || access === 'admin'

  if (ctx.maintenanceOn && needsLogin && !(ctx.authenticated && ctx.isAdmin)) {
    return { allow: false, redirect: { path: '/maintenance' } }
  }
  if (needsLogin && !ctx.authenticated) {
    return { allow: false, redirect: { path: '/login', query: { redirect: fullPath } } }
  }
  if (access === 'guest' && ctx.authenticated) {
    return { allow: false, redirect: { path: '/home' } }
  }
  if (access === 'verified' && ctx.emailVerified === false) {
    return { allow: false, redirect: { path: '/verify-required' } }
  }
  if (access === 'admin' && !ctx.isAdmin) {
    return { allow: false, redirect: { path: '/home' } }
  }
  return ALLOW
}

/** 로그인 뒤 돌아갈 경로. 같은 사이트의 내부 경로만 허용한다(오픈 리다이렉트 방지). */
export function safeRedirect(value: unknown, fallback = '/home'): string {
  if (typeof value !== 'string') return fallback
  if (!value.startsWith('/') || value.startsWith('//') || value.includes('\\')) return fallback
  // 공백·제어 문자는 브라우저가 지워 '//'가 될 수 있으므로 거부한다(예: '/\t/evil.test').
  if (/\s/.test(value) || Array.from(value).some((ch) => ch.charCodeAt(0) < 0x20 || ch.charCodeAt(0) === 0x7f)) return fallback
  if (/^\/[a-z][a-z\d+.-]*:/i.test(value)) return fallback
  return value
}
