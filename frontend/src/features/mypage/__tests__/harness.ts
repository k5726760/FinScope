// 마이페이지 테스트 공통: 실제 Pinia·메모리 라우터, API 모듈은 각 파일에서 vi.mock으로 대체한다(실제 요청 없음).
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { MeResponse } from '@/api/types'
import { me } from '@/features/auth/__tests__/support'
import { useAuthStore } from '@/stores/auth'
import MyPageView from '../MyPageView.vue'

const stub = { template: '<div class="stub" />' }

export async function mountMyPage(profile: Partial<MeResponse> = {}) {
  document.body.innerHTML = ''
  window.sessionStorage.clear()
  setActivePinia(createPinia())
  const auth = useAuthStore()
  auth.startSession('a.b.c')
  auth.applyMe(me({ nickname: '기존이름', ...profile }), '"1"')
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/mypage', component: MyPageView }, { path: '/:p(.*)*', component: stub }] })
  await router.push('/mypage')
  const wrapper = mount({ template: '<div><main id="main" tabindex="-1"><RouterView /></main></div>' }, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return { wrapper, router, auth }
}

export const dialog = () => document.querySelector<HTMLElement>('[role="dialog"]')
export const text = () => document.body.textContent ?? ''

export function button(label: string, scope: ParentNode = document): HTMLButtonElement {
  const found = [...scope.querySelectorAll('button')].find((b) => (b.getAttribute('aria-label') ?? b.textContent ?? '').trim() === label)
  if (!found) throw new Error(`없는 버튼: ${label}`)
  return found
}

export async function press(label: string, scope: ParentNode = document): Promise<void> {
  button(label, scope).click()
  await flushPromises()
}

export async function fill(name: string, value: string): Promise<void> {
  const el = document.querySelector<HTMLInputElement>(`input[name="${name}"]`)!
  el.value = value
  el.dispatchEvent(new Event('input', { bubbles: true }))
  await flushPromises()
}

export const inputValue = (name: string) => document.querySelector<HTMLInputElement>(`input[name="${name}"]`)?.value
