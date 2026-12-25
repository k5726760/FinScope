// 세션이 끝났을 때 어디에 머물지와, 로그인 화면으로 보낼 때 붙일 돌아올 주소(P7-6A). 로그인 화면은 이 값을 safeRedirect로 다시 검사한다.
import { START_LOCATION, type RouteLocationNormalized, type RouteMeta, type LocationQuery, type Router } from 'vue-router'
import { safeRedirect } from './guards'

const pending = new WeakMap<Router, RouteLocationNormalized>()

/** 진행 중인 이동의 목적지를 기억한다. 서버를 기다리는 가드보다 먼저 등록한다. */
export function trackPendingRoute(router: Router): void {
  const done = (to: RouteLocationNormalized) => {
    if (pending.get(router) === to) pending.delete(router)
  }
  router.beforeEach((to) => void pending.set(router, to))
  router.afterEach(done)
  router.onError((_error, to) => done(to))
}

/**
 * 사용자가 있게 될 화면: 이동 중이면 목적지, 아니면 현재 위치.
 * 첫 진입에서 이동이 시작되기 전이면 라우터의 현재 위치가 아직 시작 위치('/')이므로 주소창 경로를 쓴다.
 */
export function destination(router: Router, browserPath: string): { path: string; fullPath: string; query: LocationQuery; meta: RouteMeta } {
  const current = router.currentRoute.value
  return pending.get(router) ?? (current === START_LOCATION ? router.resolve(browserPath) : current)
}

/**
 * 돌아올 주소에서 # 뒤를 뺀다. #에는 메일 링크 토큰이 올 수 있고, redirect 쿼리에 넣으면 새로고침 때 서버 요청에 실린다.
 * 로그인이 필요한 화면의 앵커는 본문 건너뛰기(#main)뿐이라 빼도 돌아갈 화면은 같다. 기간·분류 조건은 쿼리에 있어 그대로다.
 */
export function withoutHash(fullPath: string): string {
  const at = fullPath.indexOf('#')
  return at < 0 ? fullPath : fullPath.slice(0, at)
}

/**
 * - 메인 홈페이지('/')에서 끝났으면 붙이지 않는다(로그인 뒤 기본 이동 /home).
 * - 로그인·회원가입 화면이면 그 화면이 갖고 있던 돌아올 주소만 넘긴다.
 */
export function expiredReturnPath(router: Router, browserPath: string): string | null {
  const at = destination(router, browserPath)
  if (at.path === '/') return null
  if (at.meta.access === 'guest') return typeof at.query.redirect === 'string' ? withoutHash(safeRedirect(at.query.redirect)) : null
  return withoutHash(at.fullPath)
}
