import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import AccountMenu from '../layout/AccountMenu.vue'

async function open() {
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }] })
  await router.push('/finance')
  const w = mount(
    { components: { AccountMenu }, template: '<div><AccountMenu /><button id="other">다른 버튼</button><p id="blank">빈 곳</p></div>' },
    { global: { plugins: [router] }, attachTo: document.body },
  )
  const trigger = w.find<HTMLButtonElement>('.account__trigger')
  trigger.element.focus()
  await trigger.trigger('click')
  return { w, router, trigger }
}

beforeEach(() => {
  setActivePinia(createPinia())
})
afterEach(() => {
  document.body.innerHTML = ''
})

describe('AccountMenu', () => {
  it('버튼 이름과 열림 상태를 알리고, 항목은 마이페이지 링크와 로그아웃 버튼 둘뿐이다', async () => {
    const { w, trigger } = await open()
    expect(trigger.attributes('aria-label')).toBe('계정 메뉴')
    expect(trigger.attributes('aria-expanded')).toBe('true')
    const panel = w.find(`[id="${trigger.attributes('aria-controls')}"]`)
    expect(panel.isVisible()).toBe(true)
    expect(panel.findAll('a, button').map((e) => [e.element.tagName, e.text()])).toEqual([
      ['A', '마이페이지'],
      ['BUTTON', '로그아웃'],
    ])
    await trigger.trigger('click')
    expect(trigger.attributes('aria-expanded')).toBe('false')
    expect(panel.isVisible()).toBe(false)
  })

  it('Escape로 닫으면 프로필 버튼으로 포커스가 돌아간다', async () => {
    const { w, trigger } = await open()
    const item = w.find<HTMLAnchorElement>('a.account__item')
    item.element.focus()
    await item.trigger('keydown', { key: 'Escape' })
    expect(trigger.attributes('aria-expanded')).toBe('false')
    expect(document.activeElement).toBe(trigger.element)
  })

  it('다른 요소로 포커스를 옮기면 닫고 포커스를 되가져오지 않는다', async () => {
    const { w, trigger } = await open()
    w.find<HTMLButtonElement>('#other').element.focus()
    await flushPromises()
    expect(trigger.attributes('aria-expanded')).toBe('false')
    expect(document.activeElement?.id).toBe('other')
  })

  it('빈 곳을 누르면 닫는다', async () => {
    const { w, trigger } = await open()
    await w.find('#blank').trigger('click')
    expect(trigger.attributes('aria-expanded')).toBe('false')
  })

  it('마이페이지로 이동하면 닫고 프로필 버튼에 포커스를 둔다', async () => {
    const { w, router, trigger } = await open()
    const item = w.find<HTMLAnchorElement>('a.account__item')
    item.element.focus()
    await item.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/mypage')
    expect(trigger.attributes('aria-expanded')).toBe('false')
    expect(document.activeElement).toBe(trigger.element)
  })
})
