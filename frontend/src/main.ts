import './styles/tokens.css'
import './styles/base.css'

import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import { createAppRouter } from './app/router'
import { configureHttp } from './api/http'
import { useAuthStore } from './stores/auth'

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
      const back = router.currentRoute.value.fullPath
      auth.endSession()
      void router.replace({ path: '/login', query: { redirect: back } })
    },
  })

  app.use(router)
  app.mount('#app')
}

void bootstrap()
