import { createRouter, createWebHistory, type Router, type RouterScrollBehavior } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useServiceStatusStore } from '@/stores/serviceStatus'
import { dropBrokenHash } from '@/features/auth/linkToken'
import { decideAccess } from './guards'
import { isLoggingOut } from './logout'
import { trackLoadFailure } from './loadFailure'
import { trackPendingRoute, withoutHash } from './returnPath'
import { routes } from './routes'

/** 화면이 실제로 쓰는 앵커: 공개 메뉴의 "서비스 소개"(/#service), 본문으로 건너뛰기(#main). */
const PAGE_ANCHORS: readonly string[] = ['#service', '#main']

/**
 * 정해 둔 앵커만 그 영역으로, 그 밖은 맨 위로 간다. 주소의 #에는 메일 링크 토큰이 올 수 있고, 라우터는 넘겨받은 선택자를
 * 찾지 못하면 그 값을 콘솔에 남긴다. 토큰은 모양만으로 앵커와 구분할 수 없으므로 아는 값만 넘긴다.
 */
export const scrollBehavior: RouterScrollBehavior = (to) => (PAGE_ANCHORS.includes(to.hash) ? { el: to.hash, top: 0 } : { top: 0 })

export function createAppRouter(): Router {
  // 라우터가 주소를 읽기 전에 먼저 실행되도록 라우터보다 앞서 등록한다.
  dropBrokenHash()
  window.addEventListener('popstate', dropBrokenHash)
  const router = createRouter({
    history: createWebHistory(import.meta.env.BASE_URL),
    routes,
    scrollBehavior,
  })

  trackPendingRoute(router)
  trackLoadFailure(router)
  router.beforeEach(async (to) => {
    // 로그아웃은 공개 화면으로 가므로 서버 조회를 기다리지 않는다(서버가 느려도 바로 로그아웃).
    if (isLoggingOut() && to.path === '/') return true
    const auth = useAuthStore()
    const service = useServiceStatusStore()
    const access = to.meta.access ?? 'verified'

    const status = await service.ensureFresh()
    const freshlyLoaded = auth.isAuthenticated && auth.me === null
    if (freshlyLoaded) {
      try {
        await auth.loadMe()
      } catch {
        // 내 정보 조회 실패(429·5xx·네트워크)는 토큰을 버리지 않는다(API §2.1).
        // 이동은 허용하되 금융 화면은 App이 인증을 확인할 때까지 만들지 않는다.
      }
    }
    // 다른 기기에서 인증을 마친 회원이 막히지 않게, 미인증으로 막기 직전에 한 번만 다시 확인한다. 실패하면 미인증으로 둔다.
    if (access === 'verified' && auth.emailVerified === false && !freshlyLoaded && status?.mode !== 'ON') {
      try {
        await auth.loadMe()
      } catch {
        // 서버가 인증 완료라고 답할 때만 연다.
      }
    }
    const decision = decideAccess(access, withoutHash(to.fullPath), {
      authenticated: auth.isAuthenticated,
      emailVerified: auth.emailVerified,
      isAdmin: auth.isAdmin,
      maintenanceOn: status?.mode === 'ON',
    })
    return decision.allow ? true : decision.redirect
  })

  router.afterEach((to) => {
    const title = typeof to.meta.title === 'string' ? to.meta.title : null
    document.title = title && title !== 'FinScope' ? `${title} | FinScope` : 'FinScope'
  })

  return router
}
