import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import PublicLayout from '../layout/PublicLayout.vue'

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
