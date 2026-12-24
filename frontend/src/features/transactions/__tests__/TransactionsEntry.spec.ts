// 주소의 조건으로 여는 거래 내역(P7-7 D6): 요청 조건, 화면 표시, 조건을 바꾼 뒤의 주소, 뒤로·앞으로 가기, 늦은 응답.
import { mount, type VueWrapper } from '@vue/test-utils'
import { AxiosError, AxiosHeaders } from 'axios'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { configureHttp, http } from '@/api/http'
import { handleTransactionMock } from '@/mocks/transactionMocks'
import { useAuthStore } from '@/stores/auth'
import TransactionsView from '../TransactionsView.vue'

type Reply = { status: number; data?: unknown; headers?: Record<string, string> }
const TOKEN = 'mock.user-a.dev'
const LIST = '/me/transactions'
const S1 = '/me/spending/summary'
const original = http.defaults.adapter
let calls: { url: string; params: Record<string, unknown> }[]
let override: Record<string, ((p: Record<string, unknown>) => Reply | Promise<Reply>) | undefined>
let wrapper: VueWrapper
let router: Router

const real = (url: string, params: Record<string, unknown>): Reply => handleTransactionMock('get', url, params, TOKEN, true, false)!
const lists = () => calls.filter((c) => c.url === LIST).map((c) => c.params)
const last = () => lists()[lists().length - 1]!
const pass = async (ms = 0) => {
  await vi.advanceTimersByTimeAsync(ms)
  await nextTick()
}
async function open(path: string) {
  setActivePinia(createPinia())
  useAuthStore().startSession(TOKEN)
  router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/transactions', component: TransactionsView },
      { path: '/:p(.*)*', component: { template: '<div />' } },
    ],
  })
  await router.push('/spending')
  await router.push(path)
  wrapper = mount({ template: '<RouterView />' }, { global: { plugins: [router] }, attachTo: document.body })
  await pass()
}
const pill = (label: string) => wrapper.findAll('.tx-pill').find((b) => b.text() === label)!
const on = () => wrapper.findAll('.tx-pill[aria-pressed="true"]').map((b) => b.text())
const address = () => router.currentRoute.value.fullPath
const categoryBox = () => wrapper.find('select[id$="-cat"]').element as HTMLSelectElement

beforeEach(() => {
  vi.useFakeTimers({ now: new Date('2026-12-24T03:00:00Z') })
  calls = []
  override = {}
  configureHttp({ getToken: () => useAuthStore().token, onUnauthorized: () => useAuthStore().endSession() })
  http.defaults.adapter = async (config) => {
    const url = config.url ?? ''
    const params = (config.params ?? {}) as Record<string, unknown>
    calls.push({ url, params })
    const r = await (override[url]?.(params) ?? real(url, params))
    const res = { data: r.data, status: r.status, statusText: '', headers: new AxiosHeaders(r.headers ?? {}), config, request: {} }
    if (r.status >= 400) throw new AxiosError(String(r.status), undefined, config, {}, res)
    return res
  }
})
afterEach(() => {
  wrapper.unmount()
  useAuthStore().endSession()
  http.defaults.adapter = original
  vi.useRealTimers()
  document.body.innerHTML = ''
})

const FROM_SPENDING = '/transactions?period=LAST_MONTH&type=EXPENSE&category=Groceries'

describe('주소의 조건으로 열기', () => {
  it('첫 요청부터 넘겨받은 기간·지출·카테고리로 한 번만 받고 화면에도 표시한다', async () => {
    await open(FROM_SPENDING)
    expect(lists()).toHaveLength(1)
    expect(last()).toMatchObject({ from: '2026-11-01', to: '2026-11-30', txType: 'EXPENSE', category: 'Groceries' })
    expect(calls.filter((c) => c.url === S1).map((c) => c.params.period)).toEqual(['LAST_MONTH'])
    expect(on()).toEqual(['지난달', '지출'])
    expect(wrapper.find('.tx-filter-toggle').text()).toContain('1')
    expect(categoryBox().value).toBe('Groceries')
    expect(address()).toBe(FROM_SPENDING)
  })

  it('주소에 조건이 없으면 전과 같은 요청이다', async () => {
    await open('/transactions')
    expect(last()).toMatchObject({ from: '2026-12-01', to: '2026-12-24' })
    expect([last().txType, last().category]).toEqual([undefined, undefined])
    expect(on()).toEqual(['이번 달', '전체'])
  })

  it.each(['?period=CUSTOM&type=ALL&category=', '?period=x&type=x', '?type=EXPENSE&type=INCOME&category=a&category=b', `?category=${'a'.repeat(51)}`])('쓸 수 없는 값은 기본 조건으로 연다: %s', async (query) => {
    await open(`/transactions${query}`)
    expect(on()).toEqual(['이번 달', '전체'])
    expect([last().txType, last().category]).toEqual([undefined, undefined])
  })

  it('목록에 없는 카테고리는 빈 결과로 끝나고 선택 상자에 그 값이 보인다', async () => {
    await open('/transactions?type=EXPENSE&category=NoSuchCategory')
    expect(last().category).toBe('NoSuchCategory')
    expect([categoryBox().value, categoryBox().selectedOptions[0]!.text]).toEqual(['NoSuchCategory', 'NoSuchCategory'])
    expect(wrapper.findAll('[role="alert"]')).toHaveLength(0)
  })
})

describe('조건 변경과 주소', () => {
  it('기간을 바꾸면 나머지 조건은 두고 주소의 처음 조건만 지운다. 요청은 한 번이다', async () => {
    await open(FROM_SPENDING)
    await pill('3개월').trigger('click')
    await pass()
    expect(address()).toBe('/transactions')
    expect(lists()).toHaveLength(2)
    expect(last()).toMatchObject({ from: '2026-10-01', txType: 'EXPENSE', category: 'Groceries' })
    router.back()
    await pass()
    expect(address()).toBe('/spending') // 기록을 새로 쌓지 않았다
  })

  it('유형을 바꾸거나 필터를 초기화해도 주소와 화면이 어긋나지 않는다', async () => {
    await open(FROM_SPENDING)
    await pill('전체').trigger('click')
    await pass()
    expect([address(), last().txType, last().category]).toEqual(['/transactions', undefined, 'Groceries'])
    await wrapper.findAll('button').find((b) => b.text() === '필터 초기화')!.trigger('click')
    await pass()
    expect(last().category).toBeUndefined()
  })
})

describe('뒤로·앞으로 가기', () => {
  it('같은 화면에서 주소만 바뀌면 그 주소의 조건으로 다시 받는다', async () => {
    await open(FROM_SPENDING)
    await router.push('/transactions')
    await pass()
    expect([on(), last().category, categoryBox().value]).toEqual([['이번 달', '전체'], undefined, ''])
    router.back()
    await pass()
    expect([on(), last().category]).toEqual([['지난달', '지출'], 'Groceries'])
    router.forward()
    await pass()
    expect(on()).toEqual(['이번 달', '전체'])
    expect(lists()).toHaveLength(4)
  })

  it('이전 주소의 늦은 응답은 새 조건의 목록에 섞이지 않는다', async () => {
    await open('/transactions')
    let release = () => {}
    override[LIST] = (p) => (p.category ? new Promise((r) => (release = () => r(real(LIST, p)))) : real(LIST, p))
    await router.push(FROM_SPENDING)
    await pass()
    await router.push('/transactions')
    await pass()
    const before = wrapper.text()
    release()
    await pass()
    expect(wrapper.text()).toBe(before)
    expect(on()).toEqual(['이번 달', '전체'])
  })

  it('다른 화면의 주소는 읽지 않는다', async () => {
    await open('/transactions')
    const sent = calls.length
    void router.push('/spending?period=LAST_MONTH')
    await pass()
    expect(calls.length).toBe(sent)
  })

  it('재요청 제한 중에 주소가 바뀌면 보내지 않고, 끝난 뒤 새 조건으로 받는다', async () => {
    override[S1] = () => ({ status: 429, data: { code: 'TOO_MANY_REQUESTS', message: '요청이 많습니다.' }, headers: { 'retry-after': '30' } })
    await open('/transactions')
    const sent = calls.length
    await router.push(FROM_SPENDING)
    await pass()
    expect([calls.length, on()]).toEqual([sent, ['지난달', '지출']])
    override = {}
    await pass(31_000)
    expect(calls.length).toBe(sent)
    await wrapper.findAll('button').find((b) => b.text() === '다시 시도')!.trigger('click')
    await pass()
    expect(last()).toMatchObject({ from: '2026-11-01', txType: 'EXPENSE', category: 'Groceries' })
  })
})
