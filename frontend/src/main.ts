import './styles/tokens.css'
import './styles/base.css'

import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import { createAppRouter } from './app/router'
import { destination, expiredReturnPath } from './app/returnPath'
import { focusMainIfLost } from './app/logout'
import { configureHttp } from './api/http'
import { useAuthStore } from './stores/auth'
import { setFlowNotice } from './features/auth/flowNotice'
import { isAuthLinkPath } from './features/auth/linkToken'

async function bootstrap(): Promise<void> {
  // 개발 전용 Mock: 운영 빌드에서는 import.meta.env.DEV가 false 상수라 이 분기와 Mock 모듈이 번들에서 빠진다.
  if (import.meta.env.DEV && import.meta.env.VITE_USE_MOCK === 'true') {
    const { installDevMocks } = await import('./mocks/install')
    installDevMocks()
  }

  const app = createApp(App)
  const pinia = createPinia()
  app.use(pinia)

  const router = createAppRouter()
  const auth = useAuthStore(pinia)
  configureHttp({
    getToken: () => auth.token,
    onUnauthorized: () => {
      // 같은 세대의 첫 401에서 한 번만 온다. 토큰을 지우고 로그인으로 보낸다(현재 경로를 돌아올 곳으로).
      // 공개 화면(메인 홈페이지·공지사항·메일 링크 등)에 있거나 그리로 가는 중이면 세션만 끝내고 그 화면에 머문다.
      const browserPath = window.location.pathname + window.location.search
      if (isAuthLinkPath(window.location.pathname) || destination(router, browserPath).meta.access === 'public') {
        const hadFocus = document.activeElement !== document.body
        auth.endSession()
        if (hadFocus) void focusMainIfLost()
        return
      }
      const back = expiredReturnPath(router, browserPath)
      auth.endSession()
      setFlowNotice({ kind: 'session-expired' })
      void router.replace({ path: '/login', query: back ? { redirect: back } : {} })
    },
    onEmailNotVerified: () => {
      // 서버가 이메일 미인증으로 거부했다(403 EMAIL_NOT_VERIFIED). 화면 판단을 맞추고 인증 안내로 보낸다(메뉴는 숨기지 않음, D19).
      auth.markEmailUnverified()
      if (router.currentRoute.value.path !== '/verify-required') void router.replace('/verify-required')
    },
  })

  app.use(router)
  app.mount('#app')
}

void bootstrap()
