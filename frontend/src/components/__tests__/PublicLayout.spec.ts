import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import PublicLayout from '../layout/PublicLayout.vue'

// 헤더가 로그인 여부를 인증 스토어에서 읽는다(P7-6A). 비로그인 단언은 그대로다.
beforeEach(() => {
  window.sessionStorage.clear()
  setActivePinia(createPinia())
})

async function mountAt(path: string) {
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }] })
  await router.push(path)
  await router.isReady()
  const w = mount(PublicLayout, { global: { plugins: [router] }, slots: { default: '<p>본문</p>' } })
  await flushPromises()
  return w
}

describe('PublicLayout', () => {
  it('공개 메뉴: 서비스 소개·공지사항·로그인·회원가입, 본문 건너뛰기', async () => {
    const w = await mountAt('/')
    expect(w.findAll('.public__nav a').map((a) => [a.text(), a.attributes('href')])).toEqual([
      ['서비스 소개', '/#service'],
      ['공지사항', '/notices'],
      ['로그인', '/login'],
      ['회원가입', '/signup'],
    ])
    expect(w.find('.skip-link').attributes('href')).toBe('#main')
    expect(w.find('main#main').exists()).toBe(true)
  })

  it('로그인 상태: 로그인·회원가입 대신 홈으로 가기와 계정 메뉴, 로그아웃하면 바로 되돌아온다', async () => {
    useAuthStore().startSession('a.b.c')
    const w = await mountAt('/')
    const labels = () => w.findAll('.public__nav > a').map((a) => [a.text(), a.attributes('href')])
    expect(labels()).toEqual([
      ['서비스 소개', '/#service'],
      ['공지사항', '/notices'],
      ['홈으로 가기', '/home'],
    ])
    expect(w.find('.account__trigger').exists()).toBe(true)
    useAuthStore().endSession()
    await flushPromises()
    expect(labels().map((l) => l[0])).toEqual(['서비스 소개', '공지사항', '로그인', '회원가입'])
    expect(w.find('.account__trigger').exists()).toBe(false)
  })

  it('공지 화면에서 공지사항 메뉴가 현재 위치', async () => {
    const w = await mountAt('/notices/3')
    expect(w.find('[aria-current="page"]').text()).toBe('공지사항')
  })

  it('푸터는 로고와 저작권만(약관·고객센터 링크 없음)', async () => {
    const w = await mountAt('/')
    const footer = w.find('footer')
    expect(footer.findAll('a')).toHaveLength(0)
    expect(footer.text()).toMatch(/^© \d{4} FinScope\. All rights reserved\.$/)
    expect(footer.text()).not.toMatch(/약관|개인정보|고객센터/)
  })
})
