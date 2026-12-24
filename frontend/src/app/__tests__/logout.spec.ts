import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { focusMainIfLost, isLoggingOut, logout } from '../logout'

const stub = { template: '<div />' }
async function setup(landing: () => Promise<unknown> = async () => stub) {
  setActivePinia(createPinia())
  useAuthStore().startSession('a.b.c')
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: landing as never },
      { path: '/:p(.*)*', component: stub },
    ],
  })
  await router.push('/finance')
  return router
}

beforeEach(() => window.sessionStorage.clear())
afterEach(() => {
  document.body.innerHTML = ''
})

describe('logout', () => {
  it('이탈 확인을 할 때 세션이 아직 살아 있고, 이동이 끝난 뒤 세션을 끝낸다', async () => {
    const router = await setup()
    const seen: boolean[] = []
    router.beforeEach(() => void seen.push(useAuthStore().isAuthenticated, isLoggingOut()))
    expect(await logout(router)).toBe(true)
    expect(seen).toEqual([true, true])
    expect(useAuthStore().isAuthenticated).toBe(false)
    expect(router.currentRoute.value.path).toBe('/')
    expect(isLoggingOut()).toBe(false)
  })

  it('이동을 취소하면 세션을 유지한다', async () => {
    const router = await setup()
    router.beforeEach(() => false)
    expect(await logout(router)).toBe(false)
    expect(useAuthStore().token).toBe('a.b.c')
  })

  it('이미 메인 홈페이지에 있으면 그 자리에서 세션만 끝낸다', async () => {
    const router = await setup()
    await router.push('/')
    const open = vi.fn<() => void>()
    expect(await logout(router, open)).toBe(true)
    expect(useAuthStore().isAuthenticated).toBe(false)
    expect(open).not.toHaveBeenCalled()
  })

  it('화면 파일을 못 불러와도 세션은 끝내고 주소를 새로 연다', async () => {
    const router = await setup(() => Promise.reject(new Error('chunk')))
    router.onError(() => {})
    const open = vi.fn<() => void>()
    expect(await logout(router, open)).toBe(true)
    expect(useAuthStore().isAuthenticated).toBe(false)
    expect(open).toHaveBeenCalledTimes(1)
  })

  it('두 번 눌러도 한 번만 실행한다', async () => {
    const router = await setup()
    expect(await Promise.all([logout(router), logout(router)])).toEqual([true, false])
  })
})

describe('focusMainIfLost', () => {
  it('포커스가 사라졌을 때만 본문으로 옮기고, 사용자가 옮긴 포커스는 그대로 둔다', async () => {
    document.body.innerHTML = '<main id="main" tabindex="-1"></main><button id="b">x</button>'
    document.getElementById('b')!.focus()
    await focusMainIfLost()
    expect(document.activeElement?.id).toBe('b')
    document.getElementById('b')!.remove()
    await focusMainIfLost()
    expect(document.activeElement?.id).toBe('main')
  })
})
