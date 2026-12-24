import { createRouter, createWebHistory, type Router } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useServiceStatusStore } from '@/stores/serviceStatus'
import { decideAccess } from './guards'
import { isLoggingOut } from './logout'
import { trackPendingRoute } from './returnPath'
import { routes } from './routes'

export function createAppRouter(): Router {
  const router = createRouter({
    history: createWebHistory(import.meta.env.BASE_URL),
    routes,
    // 같은 페이지 앵커(공개 메뉴의 "서비스 소개" → /#service)는 그 영역으로, 그 밖은 맨 위로.
    scrollBehavior: (to) => (to.hash ? { el: to.hash, top: 0 } : { top: 0 }),
  })

  trackPendingRoute(router)
  router.beforeEach(async (to) => {
    // 로그아웃은 공개 화면으로 가므로 서버 조회를 기다리지 않는다(서버가 느려도 바로 로그아웃).
    if (isLoggingOut() && to.path === '/') return true
    const auth = useAuthStore()
    const service = useServiceStatusStore()
    const access = to.meta.access ?? 'verified'

    const status = await service.ensureFresh()
    if (auth.isAuthenticated && auth.me === null) {
      try {
        await auth.loadMe()
      } catch {
        // 내 정보 조회 실패(429·5xx·네트워크)는 토큰을 버리지 않는다(API §2.1).
        // 이동은 허용하되 금융 화면은 App이 인증을 확인할 때까지 만들지 않는다.
      }
    }
    const decision = decideAccess(access, to.fullPath, {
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
