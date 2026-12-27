import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import AppShell from '../layout/AppShell.vue'
import MoreView from '@/views/MoreView.vue'
import { useAuthStore } from '@/stores/auth'
import { useUnreadAlertsStore } from '@/stores/unreadAlerts'
import { me } from '@/features/auth/__tests__/support'

const Blank = { template: '<div />' }

async function mountAt(component: unknown, path: string) {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/:p(.*)*', component: Blank, meta: { title: '거래 내역' } },
    ],
  })
  await router.push(path)
  await router.isReady()
  const w = mount(component as never, { global: { plugins: [router] }, slots: { default: '<p>본문</p>' } })
  await flushPromises()
  return w
}

beforeEach(() => {
  window.sessionStorage.clear()
  setActivePinia(createPinia())
})

describe('AppShell', () => {
  it('사이드바: 공지사항 + 주 메뉴 6개 + 마이페이지, 하단 내비 5개', async () => {
    const w = await mountAt(AppShell, '/transactions')
    const side = w.findAll('.sidebar a.nav-item').map((a) => a.text())
    expect(side).toEqual(['공지사항', '홈', '거래 내역', '소비 분석', '잔액 전망', '소득 변화 분석', '내 재무정보', '마이페이지'])
    expect(w.findAll('.bottom-nav a').map((a) => a.text())).toEqual(['홈', '거래 내역', '소비 분석', '잔액 전망', '더보기'])
  })

  it('현재 메뉴에 aria-current=page, 제목은 라우트 제목, 본문 건너뛰기 링크', async () => {
    const w = await mountAt(AppShell, '/transactions')
    const current = w.findAll('[aria-current="page"]').map((a) => a.text())
    expect(current).toEqual(['거래 내역', '거래 내역'])
    expect(w.find('h1').text()).toBe('거래 내역')
    expect(w.find('a.skip-link').attributes('href')).toBe('#main')
    expect(w.find('main#main').text()).toContain('본문')
  })

  it('하단 내비에 없는 화면(마이페이지 등)은 더보기를 선택 상태로', async () => {
    const w = await mountAt(AppShell, '/mypage')
    expect(w.find('.bottom-nav [aria-current="page"]').text()).toBe('더보기')
  })

  it('아이콘은 장식(aria-hidden), 아이콘만 있는 링크는 이름이 있다', async () => {
    const w = await mountAt(AppShell, '/home')
    for (const svg of w.findAll('svg')) expect(svg.attributes('aria-hidden')).toBe('true')
    expect(w.find('a[href="/alerts"]').attributes('aria-label')).toBe('알림')
  })

  it('상단 프로필은 계정 메뉴 버튼이다(P7-6A)', async () => {
    const w = await mountAt(AppShell, '/home')
    expect(w.findAll('.topbar__actions button').map((b) => b.attributes('aria-label') ?? b.text())).toEqual(['계정 메뉴', '로그아웃'])
  })
})

describe('AppShell — 관리자 항목과 알림의 점(P7-10)', () => {
  it('관리자일 때만 마이페이지 바로 위에 관리자 항목이 있다', async () => {
    useAuthStore().me = me({ role: 'ROLE_ADMIN', emailVerified: false })
    const w = await mountAt(AppShell, '/admin/notices/3')
    expect(w.findAll('.sidebar a.nav-item').map((a) => a.text()).slice(-2)).toEqual(['관리자', '마이페이지'])
    expect(w.findAll('.sidebar [aria-current="page"]').map((a) => a.text())).toEqual(['관리자'])
    useAuthStore().me = me({ emailVerified: false })
    await flushPromises()
    expect(w.find('.sidebar').text()).not.toContain('관리자')
  })

  it('읽지 않은 알림이 있으면 점과 이름으로 알리고 숫자는 보이지 않는다', async () => {
    const w = await mountAt(AppShell, '/home')
    const bell = w.find('a[href="/alerts"]')
    expect(w.find('.icon-button__dot').exists()).toBe(false)
    useUnreadAlertsStore().unread = true
    await flushPromises()
    expect(w.find('.icon-button__dot').exists()).toBe(true)
    expect(bell.attributes('aria-label')).toBe('알림, 읽지 않은 알림 있음')
    expect(bell.text()).toBe('')
  })
})

describe('MoreView', () => {
  it('관리자 항목은 관리자일 때만 DOM에 있다', async () => {
    const auth = useAuthStore()
    auth.me = null
    let w = await mountAt(MoreView, '/more')
    expect(w.text()).not.toContain('관리자')
    auth.me = {
      userId: 1,
      email: 'x@example.test',
      createdAt: '',
      role: 'ROLE_ADMIN',
      emailVerified: true,
      nickname: null,
      hasProfileImage: false,
      profileImageUpdatedAt: null,
    }
    w = await mountAt(MoreView, '/more')
    expect(w.text()).toContain('관리자')
  })

  it('로그아웃하면 세션을 끝내고 메인 홈페이지로 간다(P7-6 이동 정책 A안)', async () => {
    const auth = useAuthStore()
    auth.startSession('a.b.c')
    const w = await mountAt(MoreView, '/more')
    const router = w.findComponent(MoreView).vm.$router
    await w.find('.more__logout').trigger('click')
    await vi.waitFor(() => expect(auth.isAuthenticated).toBe(false))
    expect(router.currentRoute.value.path).toBe('/')
  })
})
