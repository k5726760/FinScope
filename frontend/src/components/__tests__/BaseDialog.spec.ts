import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, describe, expect, it } from 'vitest'
import { defineComponent, nextTick, ref } from 'vue'
import BaseDialog from '../base/BaseDialog.vue'

// P7-1이 인계한 "모달 포커스 테스트"(P7-5B 공통 대화상자).
const Host = defineComponent({
  components: { BaseDialog },
  props: { busy: { type: Boolean, default: false }, auto: { type: Boolean, default: true } },
  setup() {
    const open = ref(false)
    const closes = ref(0)
    return { open, closes }
  },
  template: `
    <div>
      <button id="opener" @click="open = true">열기</button>
      <button id="other">다른 버튼</button>
      <BaseDialog v-if="open" title="거래 등록" :busy="busy" @close="closes++; open = false">
        <input id="first" :data-autofocus="auto ? '' : null" />
        <button id="hidden" style="display: none">숨김</button>
        <template #footer><button id="last">등록</button></template>
      </BaseDialog>
    </div>`,
})

function tab(shift = false) {
  const ev = new KeyboardEvent('keydown', { key: 'Tab', shiftKey: shift, bubbles: true, cancelable: true })
  document.dispatchEvent(ev)
  return ev
}

async function openHost(props: Record<string, unknown> = {}) {
  const app = document.createElement('div')
  app.id = 'app'
  document.body.appendChild(app)
  const wrapper = mount(Host, { props, attachTo: app })
  const opener = document.getElementById('opener') as HTMLButtonElement
  opener.focus()
  await wrapper.find('#opener').trigger('click')
  await flushPromises()
  await nextTick()
  return { wrapper, opener, app }
}

afterEach(() => {
  document.body.innerHTML = ''
  document.body.style.overflow = ''
})

describe('BaseDialog', () => {
  it('role=dialog·aria-modal·제목 연결, body로 옮겨 그리고 [data-autofocus]로 첫 포커스', async () => {
    const { wrapper, app } = await openHost()
    const dialog = document.querySelector('[role="dialog"]') as HTMLElement
    expect(dialog.getAttribute('aria-modal')).toBe('true')
    const title = document.getElementById(dialog.getAttribute('aria-labelledby')!)
    expect(title?.textContent).toBe('거래 등록')
    expect(app.contains(dialog)).toBe(false)
    expect(document.activeElement?.id).toBe('first')
    expect(document.querySelector('button[aria-label="닫기"]')).not.toBeNull()
    wrapper.unmount()
  })

  it('data-autofocus가 없으면 제목으로 포커스', async () => {
    const { wrapper } = await openHost({ auto: false })
    expect(document.activeElement?.tagName).toBe('H2')
    wrapper.unmount()
  })

  it('열려 있는 동안 배경 inert·스크롤 잠금, 닫히면 되돌리고 연 버튼으로 포커스', async () => {
    const { wrapper, app, opener } = await openHost()
    expect(app.hasAttribute('inert')).toBe(true)
    expect(document.body.style.overflow).toBe('hidden')
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await flushPromises()
    expect(document.querySelector('[role="dialog"]')).toBeNull()
    expect(app.hasAttribute('inert')).toBe(false)
    expect(document.body.style.overflow).toBe('')
    expect(document.activeElement).toBe(opener)
    wrapper.unmount()
  })

  it('Tab·Shift+Tab은 대화상자 안에서만 돈다(숨은 요소 제외)', async () => {
    const { wrapper } = await openHost()
    const close = document.querySelector('button[aria-label="닫기"]') as HTMLButtonElement
    const last = document.getElementById('last') as HTMLButtonElement
    last.focus()
    expect(tab().defaultPrevented).toBe(true)
    expect(document.activeElement).toBe(close)
    expect(tab(true).defaultPrevented).toBe(true)
    expect(document.activeElement).toBe(last)
    // 중간 요소에서는 브라우저 기본 이동에 맡긴다.
    ;(document.getElementById('first') as HTMLInputElement).focus()
    expect(tab().defaultPrevented).toBe(false)
    wrapper.unmount()
  })

  it('포커스가 밖으로 나가면 제목으로 되돌린다', async () => {
    const { wrapper } = await openHost()
    ;(document.getElementById('other') as HTMLButtonElement).focus()
    await nextTick()
    expect(document.activeElement?.tagName).toBe('H2')
    wrapper.unmount()
  })

  it('배경을 누르면 닫기 요청, 대화상자 안에서 누르기 시작하면 닫지 않는다', async () => {
    const { wrapper } = await openHost()
    const backdrop = document.querySelector('.dialog-backdrop') as HTMLElement
    const panel = document.querySelector('.dialog') as HTMLElement
    panel.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    backdrop.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushPromises()
    expect(document.querySelector('[role="dialog"]')).not.toBeNull()
    backdrop.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    backdrop.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushPromises()
    expect(document.querySelector('[role="dialog"]')).toBeNull()
    expect((wrapper.vm as unknown as { closes: number }).closes).toBe(1)
    wrapper.unmount()
  })

  it('busy 동안 Escape·배경·[닫기]로 닫히지 않고 [닫기]는 비활성', async () => {
    const { wrapper } = await openHost({ busy: true })
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    const close = document.querySelector('button[aria-label="닫기"]') as HTMLButtonElement
    expect(close.disabled).toBe(true)
    close.click()
    const backdrop = document.querySelector('.dialog-backdrop') as HTMLElement
    backdrop.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    backdrop.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushPromises()
    expect(document.querySelector('[role="dialog"]')).not.toBeNull()
    wrapper.unmount()
  })

  it('busy가 켜지는 순간 안의 버튼에 있던 포커스를 제목으로 옮긴다(body로 빠지지 않게)', async () => {
    const { wrapper } = await openHost()
    ;(document.getElementById('last') as HTMLButtonElement).focus()
    await wrapper.setProps({ busy: true })
    expect(document.activeElement?.tagName).toBe('H2')
    wrapper.unmount()
  })
})
