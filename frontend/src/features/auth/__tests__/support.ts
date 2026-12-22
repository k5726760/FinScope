// 인증 화면 테스트 공통: 메모리 라우터 + 실제 Pinia. API 호출 모듈은 각 테스트 파일에서 vi.mock으로 대체한다(실제 요청 없음).
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Component } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { MeResponse } from '@/api/types'

export const stub = { template: '<div />' }

export function me(over: Partial<MeResponse> = {}): MeResponse {
  return {
    userId: 1,
    email: 'a@example.test',
    createdAt: '2026-12-01T10:00:00+09:00',
    role: 'ROLE_USER',
    emailVerified: true,
    nickname: null,
    hasProfileImage: false,
    profileImageUpdatedAt: null,
    ...over,
  }
}

export function httpError(status: number, code: string | null, message: string | null, extra: Partial<ConstructorParameters<typeof ApiError>[0]> = {}) {
  return new ApiError({ kind: 'http', status, code, serverMessage: message, ...extra })
}

export async function mountAt(component: Component, path: string) {
  setActivePinia(createPinia())
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: path.startsWith('/login') ? component : stub },
      { path: '/signup', component: path.startsWith('/signup') ? component : stub },
      { path: '/email-verification', component: path.startsWith('/email-verification') ? component : stub },
      { path: '/password-reset', component: path.startsWith('/password-reset') ? component : stub },
      { path: '/verify-required', component: path.startsWith('/verify-required') ? component : stub },
      { path: '/:p(.*)*', component: stub },
    ],
  })
  await router.push(path)
  await router.isReady()
  const App = { template: '<RouterView />' }
  const wrapper = mount(App, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return { wrapper, router }
}

export function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}
