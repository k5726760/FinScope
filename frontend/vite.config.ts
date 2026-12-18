import { fileURLToPath, URL } from 'node:url'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueDevTools from 'vite-plugin-vue-devtools'

// https://vite.dev/config/
// 로컬 개발 서버 (P7_FINAL_UI_SPEC §13.1)
// - localhost:5173 고정: 백엔드 CORS 허용 출처·메일 링크 기준 주소가 http://localhost:5173 이다.
// - 외부 네트워크에 열지 않는다(0.0.0.0 금지). 포트가 사용 중이면 다른 포트로 옮기지 않고 실패한다.
// - /api 요청은 로컬 Spring Boot(8080)로 넘긴다. 브라우저 Origin은 그대로 둔다(changeOrigin 미사용).
export default defineConfig({
  plugins: [
    vue(),
    vueDevTools(),
  ],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    host: 'localhost',
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': {
        target: 'http://localhost:8080',
        changeOrigin: false,
      },
    },
  },
  preview: {
    host: 'localhost',
    port: 4173,
    strictPort: true,
  },
})
