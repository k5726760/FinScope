// 관리자 화면 테스트 공통: 실제 Pinia·메모리 라우터·관리자 틀. API 모듈은 각 파일에서 vi.mock으로 대체한다(실제 요청 없음).
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Component } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { AdminMaintenanceWindow, AdminNotice, ServiceModeState } from '@/api/types'
import { me } from '@/features/auth/__tests__/support'
import { useAuthStore } from '@/stores/auth'
import AdminLayout from '../AdminLayout.vue'

const stub = { template: '<div class="stub" />' }

export async function mountAdmin(path: string, routes: Record<string, Component>) {
  document.body.innerHTML = ''
  window.sessionStorage.clear()
  setActivePinia(createPinia())
  const auth = useAuthStore()
  auth.startSession('a.b.c')
  auth.applyMe(me({ userId: 9003, email: 'admin@example.test', role: 'ROLE_ADMIN' }), '"1"')
  const children = Object.entries(routes).map(([p, component]) => ({ path: p, component }))
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/admin', component: AdminLayout, children: [...children, { path: ':p(.*)*', component: stub }] }, { path: '/:p(.*)*', component: stub }] })
  await router.push(path)
  const wrapper = mount({ template: '<main id="main" tabindex="-1"><RouterView /></main>' }, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return { wrapper, router, auth }
}

export function notice(over: Partial<AdminNotice> = {}): AdminNotice {
  return { id: 5, title: '제목', body: '본문', status: 'DRAFT', pinned: false, publishedAt: null, publishStartsAt: null, publishEndsAt: null, createdAt: '2026-12-01T10:00:00+09:00', updatedAt: '2026-12-01T10:00:00+09:00', version: 1, ...over }
}

export function maintenanceWindow(over: Partial<AdminMaintenanceWindow> = {}): AdminMaintenanceWindow {
  return { id: 7, title: '정기 점검', body: '안내', scheduledStartAt: '2027-01-06T02:00:30+09:00', scheduledEndAt: '2027-01-06T04:00:00+09:00', status: 'SCHEDULED', createdAt: '2026-12-01T10:00:00+09:00', updatedAt: '2026-12-01T10:00:00+09:00', version: 1, ...over }
}

export function serviceMode(over: Partial<ServiceModeState> = {}): ServiceModeState {
  return { enabled: false, message: null, expectedEndAt: null, updatedAt: '2026-12-01T10:00:00+09:00', ...over }
}

/** 라벨 글자로 입력란을 찾아 값을 넣는다. */
export async function type(label: string, value: string): Promise<void> {
  const el = field(label)
  el.value = value
  el.dispatchEvent(new Event('input', { bubbles: true }))
  await flushPromises()
}

export function field(label: string): HTMLInputElement {
  const found = [...document.querySelectorAll('label')].find((l) => (l.textContent ?? '').replace('*', '').trim() === label)
  if (!found) throw new Error(`없는 입력란: ${label}`)
  return document.getElementById(found.htmlFor) as HTMLInputElement
}

export async function tick(scope: ParentNode): Promise<void> {
  scope.querySelector<HTMLInputElement>('input[type="checkbox"]')!.click()
  await flushPromises()
}
