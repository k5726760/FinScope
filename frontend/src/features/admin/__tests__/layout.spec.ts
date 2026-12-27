// 관리자 보조 메뉴: 너비가 바뀌면 선택된 항목을 다시 보이게 하고, 초점과 페이지 세로 위치는 건드리지 않는다.
import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { mountAdmin } from './support'

vi.mock('@/api/endpoints/serviceStatus', () => ({ fetchServiceStatus: vi.fn<() => Promise<unknown>>(() => Promise.resolve({ mode: 'OFF', message: null, expectedEndAt: null, checkedAt: null })) }))

let resized: () => void
const observe = vi.fn<(el: Element) => void>()
const disconnect = vi.fn<() => void>()
const ITEM = 100
const BAR = 300

beforeEach(() => {
  vi.stubGlobal('ResizeObserver', class { constructor(cb: () => void) { resized = cb } observe = observe; disconnect = disconnect })
  vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(BAR)
  vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockReturnValue(ITEM)
  vi.spyOn(HTMLElement.prototype, 'offsetLeft', 'get').mockImplementation(function (this: HTMLElement) { return [...(this.parentElement?.children ?? [])].indexOf(this) * ITEM })
})
afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); observe.mockClear(); disconnect.mockClear() })

const bar = () => document.querySelector<HTMLElement>('nav.tabs')!
const centered = (i: number) => i * ITEM - (BAR - ITEM) / 2

it('처음 열 때와 주소가 바뀔 때 선택된 메뉴를 보이게 한다', async () => {
  const { router } = await mountAdmin('/admin/service-mode', {})
  expect(bar().scrollLeft).toBe(centered(4))
  await router.push('/admin/notices')
  await flushPromises()
  expect(bar().scrollLeft).toBe(centered(2))
})

it('너비가 바뀌면 다시 맞추고, 바뀌지 않으면 직접 넘긴 위치를 그대로 둔다', async () => {
  const scrollTo = vi.spyOn(window, 'scrollTo').mockImplementation(() => {})
  const { wrapper } = await mountAdmin('/admin/audit-logs', {})
  expect(observe).toHaveBeenCalledTimes(7)
  scrollTo.mockClear()
  bar().scrollLeft = 0
  await flushPromises()
  expect(bar().scrollLeft).toBe(0)
  const focused = document.activeElement
  resized()
  await flushPromises()
  expect(bar().scrollLeft).toBe(centered(5))
  expect(document.activeElement).toBe(focused)
  expect(scrollTo).not.toHaveBeenCalled()
  wrapper.unmount()
  expect(disconnect).toHaveBeenCalledTimes(1)
})
