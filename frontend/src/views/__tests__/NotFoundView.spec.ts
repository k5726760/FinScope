// 페이지 없음(P7-11C2 O4): 로그인한 화면은 상단 막대가 제목을 보여 주므로 본문 제목을 되풀이하지 않는다.
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import NotFoundView from '../NotFoundView.vue'

function open(token: string | null) {
  useAuthStore().token = token
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }] })
  return mount(NotFoundView, { global: { plugins: [router] } })
}

describe('페이지 없음', () => {
  beforeEach(() => setActivePinia(createPinia()))

  it.each([
    ['비로그인', null, 1],
    ['로그인', 'a.b.c', 0],
  ] as const)('%s: 안내와 이동 버튼은 같고 본문 제목 수만 다르다', (_n, token, headings) => {
    const w = open(token)
    expect(w.findAll('h1')).toHaveLength(headings)
    expect(w.get('section').attributes('aria-label')).toBe('페이지 없음')
    expect(w.findAll('a').length).toBeGreaterThan(0)
  })
})
