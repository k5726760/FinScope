// 홈 화면: 상태별 표시, 요청 횟수, 포커스, 거래 등록 뒤 갱신, 계정 전환. 실제 http 계층을 쓰고 서버 응답만 가짜로 바꾼다.
import { mount, type VueWrapper } from '@vue/test-utils'
import { AxiosError, AxiosHeaders } from 'axios'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { configureHttp, http } from '@/api/http'
import TransactionCreateDialog from '@/features/transactions/TransactionCreateDialog.vue'
import { handleAnalysisMock } from '@/mocks/analysisMocks'
import { setMockAnalysisScenario, type MockAnalysisScenario } from '@/mocks/analysisState'
import { handleFinanceMock, seedFinanceMocks } from '@/mocks/financeMocks'
import { handleTransactionMock } from '@/mocks/transactionMocks'
import { useAuthStore } from '@/stores/auth'
import HomeDashboard from '../HomeDashboard.vue'

type Reply = { status: number; data?: unknown; headers?: Record<string, string>; network?: boolean }
const A = 'mock.user-a.dev'
const B = 'mock.user-b.dev'
const LOW = '거래 내역이 충분하지 않아 분석 결과가 실제와 다를 수 있습니다.'
const PATHS = ['/me/financial-profile', '/me/runway', '/me/budget/daily', '/me/spending/summary', '/me/transactions']
const original = http.defaults.adapter
let calls: string[]
let override: Record<string, (() => Reply | Promise<Reply>) | undefined>
let wrapper: VueWrapper | null
let router: Router

const error = (status: number, code: string, message: string, headers?: Record<string, string>): Reply => ({ status, data: { code, message }, headers })
const count = (path: string) => calls.filter((c) => c === path).length

function mockReply(url: string, params: Record<string, unknown>, token: string): Reply {
  return (
    handleFinanceMock('get', url, undefined, {}, token, true, false) ??
    handleAnalysisMock('get', url, token, true, false) ??
    handleTransactionMock('get', url, params, token, true, false) ??
    error(404, 'RESOURCE_NOT_FOUND', '')
  )
}

function signIn(token: string) {
  const auth = useAuthStore()
  auth.startSession(token)
  auth.me = {
    userId: 1,
    email: 'a@example.test',
    nickname: null,
    role: 'ROLE_USER',
    emailVerified: true,
    createdAt: '2026-12-01T10:00:00+09:00',
    hasProfileImage: false,
    profileImageUpdatedAt: null,
  }
}

const pass = async (ms = 0) => {
  await vi.advanceTimersByTimeAsync(ms)
  await nextTick()
}

async function open(scenario: MockAnalysisScenario = 'normal', token = A): Promise<VueWrapper> {
  setMockAnalysisScenario(scenario)
  signIn(token)
  router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<i />' } }] })
  await router.push('/home')
  wrapper = mount({ components: { HomeDashboard }, template: '<main id="main" tabindex="-1"><HomeDashboard /></main>' }, { global: { plugins: [router] }, attachTo: document.body })
  await pass()
  return wrapper
}

const el = (id: string) => document.getElementById(id)!.closest('section') as HTMLElement
const kpi = () => document.querySelector('.home-kpi') as HTMLElement
const kpiValues = () => Array.from(kpi().querySelectorAll('.home-kpi__value')).map((e) => e.textContent!.trim())
const button = (text: string, root: ParentNode = document) => {
  const b = Array.from(root.querySelectorAll('button')).find((e) => e.textContent!.trim() === text)
  if (!b) throw new Error(`없는 버튼: ${text}`)
  return b
}
const has = (text: string, root: ParentNode = document) => Array.from(root.querySelectorAll('button')).some((e) => e.textContent!.trim() === text)

beforeEach(() => {
  vi.useFakeTimers({ now: new Date('2026-12-23T03:00:00Z') })
  setActivePinia(createPinia())
  seedFinanceMocks()
  calls = []
  override = {}
  wrapper = null
  configureHttp({ getToken: () => useAuthStore().token, onUnauthorized: () => useAuthStore().endSession() })
  http.defaults.adapter = async (config) => {
    const url = config.url ?? ''
    calls.push(url)
    const token = String(config.headers.Authorization ?? '').slice(7)
    const r = await (override[url]?.() ?? mockReply(url, (config.params ?? {}) as Record<string, unknown>, token))
    if (config.signal?.aborted) throw new AxiosError('aborted', AxiosError.ERR_CANCELED, config)
    if (r.network) throw new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)
    const res = { data: r.data, status: r.status, statusText: '', headers: new AxiosHeaders(r.headers ?? {}), config, request: {} }
    if (r.status >= 400) throw new AxiosError(String(r.status), undefined, config, {}, res)
    return res
  }
})
afterEach(() => {
  wrapper?.unmount()
  useAuthStore().endSession()
  http.defaults.adapter = original
  setMockAnalysisScenario('normal')
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('정상 데이터', () => {
  it('핵심 금액·카드 순서·최근 거래 5건을 원 단위로 보여 주고 조회는 한 번씩만 한다', async () => {
    await open()
    expect(kpiValues()).toEqual(['5,000,000원', '1,750,000원', '+750,000원'])
    expect(Array.from(document.querySelectorAll('h2')).map((e) => e.textContent)).toEqual(['잔액 전망', '일일 예산', '소비 분석', '최근 거래', '거래 등록'])
    expect(el('home-recent').querySelectorAll('li')).toHaveLength(5)
    expect(el('home-spending').querySelectorAll('li')).toHaveLength(5)
    expect(el('home-outlook').textContent).toContain('현재 수입과 지출이 유지되면 잔액이 줄지 않을 것으로 예상됩니다.')
    expect([...PATHS, '/categories'].map((p) => [p, count(p)])).toEqual([...PATHS, '/categories'].map((p) => [p, 1]))
    await pass(120_000)
    expect(calls).toHaveLength(6)
    expect(document.querySelector('[role="status"]')!.textContent).toBe('')
  })

  it('비율은 서버 문자열 그대로 보여 준다', async () => {
    const reply = mockReplyFor('/me/spending/summary')
    const data = reply.data as { categories: { share: string }[] }
    data.categories[0]!.share = '33.30'
    override['/me/spending/summary'] = () => reply
    await open()
    expect(el('home-spending').querySelector('.spending__share')!.textContent).toBe('33.30%')
  })

  it('카드 링크는 확정된 화면으로 간다', async () => {
    await open()
    const href = (root: Element) => Array.from(root.querySelectorAll('a')).map((a) => a.getAttribute('href'))
    expect(href(el('home-outlook'))).toEqual(['/balance'])
    expect(href(el('home-budget'))).toEqual([])
    expect(href(el('home-spending'))).toEqual(['/spending'])
    expect(href(el('home-recent'))).toEqual(['/transactions'])
    expect(href(el('home-register'))).toEqual(['/transactions/import'])
  })
})

describe('데이터 없음과 0원', () => {
  it('재무정보 미등록이면 등록 안내와 버튼을 한 번 보여 주고 금액을 만들지 않는다', async () => {
    await open('normal', B)
    expect(kpi().textContent).toContain('재무정보를 등록하면 잔액 전망과 예산을 확인할 수 있습니다.')
    expect(Array.from(document.querySelectorAll('a')).filter((a) => a.getAttribute('href') === '/finance').map((a) => a.textContent)).toEqual(['내 재무정보 등록'])
    expect(document.querySelectorAll('.home-kpi__value')).toHaveLength(0)
    expect(el('home-recent').textContent).toContain('등록된 거래가 없습니다.')
    expect(el('home-spending').textContent).toContain('이번 달 지출 내역이 없습니다.')
    expect(wrapper!.text()).not.toMatch(/\d원/)
    expect([count('/me/runway'), count('/me/budget/daily')]).toEqual([0, 0])
  })

  it('데이터 부족이면 서버 문구를 보여 주고 다시 시도 버튼을 두지 않는다', async () => {
    await open('insufficient')
    expect(kpiValues()).toEqual(['5,000,000원', '확인할 수 없음', '확인할 수 없음'])
    for (const id of ['home-outlook', 'home-budget']) {
      expect(el(id).textContent).toContain('최소 30일의 거래 데이터가 필요합니다.')
      expect(el(id).querySelector('button')).toBeNull()
    }
  })

  it('예산 0원과 계산 불가를 다르게 보여 준다', async () => {
    await open('budgetZero')
    expect(el('home-budget').textContent).toContain('0원')
    expect(el('home-budget').textContent).not.toContain('예산을 계산할 수 없습니다.')
    expect(el('home-budget').querySelector('.budget__track')).toBeNull()
    wrapper!.unmount()
    await open('simpleAverage')
    expect(el('home-budget').textContent).toContain('예산을 계산할 수 없습니다.')
    expect(el('home-budget').textContent).not.toContain('남은 예산')
  })

  it('예산 초과는 글자로도 알린다', async () => {
    await open('budgetExceeded')
    expect(el('home-budget').querySelector('.budget__over')!.textContent).toBe('예산 초과')
    expect(el('home-budget').querySelector('.budget__fill--over')).not.toBeNull()
    expect(el('home-budget').querySelector('.budget__remaining')!.textContent).toMatch(/^−[\d,]+원$/)
  })
})

describe('금액 형식', () => {
  it('큰 금액과 음수를 줄이거나 반올림하지 않는다', async () => {
    const profile = mockReplyFor('/me/financial-profile')
    ;(profile.data as { currentBalance: number }).currentBalance = 999_999_999_999
    const runway = mockReplyFor('/me/runway')
    Object.assign(runway.data as object, { longTermMonthlyExpense: 9_007_199_254_740_991, netCashflow: -9_007_199_254_740_991 })
    override['/me/financial-profile'] = () => profile
    override['/me/runway'] = () => runway
    await open()
    expect(kpiValues()).toEqual(['999,999,999,999원', '9,007,199,254,740,991원', '−9,007,199,254,740,991원'])
    expect(document.querySelector('.home-kpi__grid--long')).not.toBeNull()
  })

  it('잔액 기준일이 오래되면 안내와 수정 링크를 보여 준다', async () => {
    const profile = mockReplyFor('/me/financial-profile')
    ;(profile.data as { staleBalance: boolean }).staleBalance = true
    override['/me/financial-profile'] = () => profile
    await open()
    expect(kpi().querySelector('.home-kpi__stale')!.textContent).toBe('잔액 기준일이 35일 넘게 지났습니다. 내 재무정보 수정')
    expect(kpi().querySelector('.home-kpi__stale a')!.getAttribute('href')).toBe('/finance')
  })
})

describe('분석 대기', () => {
  it('분석이 필요 없는 카드는 그대로 보여 주고, 알림은 한 번만, 공통 확인은 대기 조회만 한 번씩 요청한다', async () => {
    await open('pending')
    expect(kpiValues()).toEqual(['5,000,000원', '분석 중', '분석 중'])
    expect(el('home-recent').querySelectorAll('li')).toHaveLength(5)
    expect(document.querySelectorAll('.analysis-wait')).toHaveLength(2)
    const live = Array.from(document.querySelectorAll('[role="status"]')).map((e) => e.textContent!.trim()).filter(Boolean)
    expect(live).toEqual(['거래 내역을 분석하고 있습니다. 분석이 완료되면 결과가 자동으로 표시됩니다.'])
    const all = button('분석 결과 확인')
    all.focus()
    all.click()
    all.click()
    await pass()
    expect([count('/me/runway'), count('/me/budget/daily'), count('/me/financial-profile'), count('/me/transactions')]).toEqual([2, 2, 1, 1])
    expect(document.activeElement).toBe(all)
    expect(all.getAttribute('aria-disabled')).toBeNull()
  })

  it('결과가 나오면 한 번 알리고, 사라진 공통 버튼의 포커스를 첫 카드 제목으로 옮긴다', async () => {
    await open('pending')
    button('분석 결과 확인').focus()
    setMockAnalysisScenario('normal')
    button('분석 결과 확인').click()
    await pass()
    await pass()
    expect(kpiValues()[1]).toBe('1,750,000원')
    expect(has('분석 결과 확인')).toBe(false)
    expect(document.activeElement).toBe(document.getElementById('home-outlook'))
    expect(document.querySelector('[role="status"]')!.textContent).toBe('분석 결과가 표시되었습니다.')
  })

  it('60초 뒤에는 자동 확인을 멈추고 직접 확인할 수 있다. 카드 버튼은 그 조회만 요청한다', async () => {
    await open('pending')
    await pass(61_000)
    const stopped = calls.length
    await pass(60_000)
    expect(calls).toHaveLength(stopped)
    expect(el('home-budget').textContent).toContain('분석 결과를 다시 확인해 주세요.')
    const before = [count('/me/runway'), count('/me/budget/daily')]
    button('다시 확인하기', el('home-budget')).click()
    await pass()
    expect([count('/me/runway'), count('/me/budget/daily')]).toEqual([before[0], before[1]! + 1])
  })
})

describe('조회 실패', () => {
  it('일부만 실패하면 그 카드에서만 안내하고 다시 시도는 그 조회만 요청한다. 포커스는 카드 제목으로 간다', async () => {
    override['/me/transactions'] = () => error(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
    await open()
    expect(document.querySelectorAll('.card-failure')).toHaveLength(1)
    expect(el('home-recent').textContent).toContain('거래 내역을 불러오지 못했습니다.')
    expect(el('home-recent').textContent).not.toContain('등록된 거래가 없습니다.')
    expect(kpiValues()[0]).toBe('5,000,000원')
    override = {}
    button('다시 시도').focus()
    button('다시 시도').click()
    await pass()
    await pass()
    expect(el('home-recent').querySelectorAll('li')).toHaveLength(5)
    expect(document.activeElement).toBe(document.getElementById('home-recent'))
    expect(PATHS.map(count)).toEqual([1, 1, 1, 1, 2])
  })

  it('재무정보만 실패하면 핵심 금액 아래에서 다시 시도한다', async () => {
    override['/me/financial-profile'] = () => ({ status: 0, network: true })
    await open()
    expect(kpiValues()[0]).toBe('확인할 수 없음')
    expect(kpi().textContent).toContain('재무정보를 불러오지 못했습니다.')
    override = {}
    button('다시 시도', kpi()).click()
    await pass()
    expect(kpiValues()[0]).toBe('5,000,000원')
  })

  it.each([
    [429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다.'],
    [503, 'SERVICE_STATUS_UNAVAILABLE', '서비스 상태를 확인할 수 없습니다.'],
  ])('%i: Retry-After 동안 다시 시도를 막고, 끝나도 자동으로 요청하지 않는다', async (status, code, message) => {
    override['/me/runway'] = () => error(status, code, message, { 'retry-after': '5' })
    await open()
    expect(el('home-outlook').textContent).toContain(message)
    expect(button('다시 시도').disabled).toBe(true)
    await pass(6_000)
    expect(button('다시 시도').disabled).toBe(false)
    expect(count('/me/runway')).toBe(1)
    override = {}
    button('다시 시도').click()
    await pass()
    expect(count('/me/runway')).toBe(2)
    expect(document.querySelectorAll('.card-failure')).toHaveLength(0)
  })

  it('모두 실패하면 안내와 다시 시도는 하나만 두고, 누르면 다섯 조회를 한 번씩 다시 받는다', async () => {
    for (const p of PATHS) override[p] = () => ({ status: 0, network: true })
    await open()
    expect(document.querySelectorAll('.card-failure')).toHaveLength(1)
    expect(Array.from(document.querySelectorAll('button')).filter((b) => b.textContent!.trim() === '다시 시도')).toHaveLength(1)
    expect(kpiValues()).toEqual(['확인할 수 없음', '확인할 수 없음', '확인할 수 없음'])
    expect(el('home-recent').textContent).toContain('거래 내역을 불러오지 못했습니다.')
    const before = PATHS.map(count)
    override = {}
    button('다시 시도').focus()
    button('다시 시도').click()
    await pass()
    await pass()
    expect(PATHS.map(count)).toEqual(before.map((n) => n + 1))
    expect(kpiValues()[0]).toBe('5,000,000원')
    expect(document.activeElement).toBe(document.getElementById('main'))
  })

  it('일부 거래 분석이 끝나지 않았다는 안내는 화면에 한 번만 나온다', async () => {
    await open('unresolved')
    expect(document.querySelectorAll('.quality__warn')).toHaveLength(1)
    expect(kpiValues()[1]).toBe('1,750,000원')
  })

  it('낮은 신뢰도 안내는 잔액 전망에 한 번만 나오고, 정상 결과·분석 중·오류에는 없다', async () => {
    await open('lowConfidence')
    expect(document.body.textContent!.split(LOW)).toHaveLength(2)
    expect(el('home-outlook').textContent).toContain(LOW)
    expect(document.querySelectorAll('.quality__warn, .quality__old')).toHaveLength(0)
    for (const s of ['normal', 'pending', 'error'] as const) {
      wrapper!.unmount()
      await open(s)
      expect(document.body.textContent, s).not.toContain(LOW)
    }
  })

  it('잔액 전망을 못 받으면 일일 예산에서 낮은 신뢰도를 알린다', async () => {
    override['/me/runway'] = () => error(500, 'INTERNAL_ERROR', '서버 오류')
    await open('lowConfidence')
    expect(document.body.textContent!.split(LOW)).toHaveLength(2)
    expect(el('home-budget').textContent).toContain(LOW)
  })
})

describe('거래 등록', () => {
  it('등록하면 안내하고 홈 전체를 한 번 다시 받는다. 분석 대기도 처음부터 시작한다', async () => {
    await open()
    button('＋ 거래 등록').click()
    await nextTick()
    const dialog = wrapper!.findComponent(TransactionCreateDialog)
    expect(dialog.props('today')).toBe('2026-12-23')
    setMockAnalysisScenario('pending')
    dialog.vm.$emit('created', { item: { id: 900 }, possibleDuplicates: [900, 12] })
    await pass()
    expect(wrapper!.findComponent(TransactionCreateDialog).exists()).toBe(false)
    expect(el('home-register').querySelector('[role="status"]')!.textContent).toMatch(/^거래를 등록했습니다\..*1건 더 있습니다/)
    expect(PATHS.map(count)).toEqual([2, 2, 2, 2, 2])
    expect(kpiValues()).toEqual(['5,000,000원', '분석 중', '분석 중'])
    await pass(3_000)
    expect(count('/me/runway') + count('/me/budget/daily')).toBe(5)
  })

  it('닫기만 하면 다시 조회하지 않는다', async () => {
    await open()
    button('＋ 거래 등록').click()
    await nextTick()
    wrapper!.findComponent(TransactionCreateDialog).vm.$emit('close')
    await pass()
    expect(calls).toHaveLength(6)
  })
})

describe('화면 이동과 계정 전환', () => {
  it('화면을 떠나면 대기 확인을 멈춘다', async () => {
    await open('pending')
    wrapper!.unmount()
    wrapper = null
    const n = calls.length
    await pass(60_000)
    expect(calls).toHaveLength(n)
  })

  it('늦게 온 이전 계정의 응답을 다음 계정 화면에 보여 주지 않는다', async () => {
    let release: (r: Reply) => void = () => {}
    const late = mockReplyFor('/me/financial-profile')
    override['/me/financial-profile'] = () => new Promise((r) => (release = r))
    await open()
    useAuthStore().endSession()
    wrapper!.unmount()
    override = {}
    await open('normal', B)
    release(late)
    await pass()
    expect(wrapper!.text()).not.toContain('5,000,000원')
    expect(kpi().textContent).toContain('재무정보를 등록하면')
  })
})

/** 바꿔 쓸 수 있는 정상 응답 복사본. */
function mockReplyFor(path: string): Reply {
  return structuredClone(mockReply(path, { period: 'THIS_MONTH', limit: 5 }, A))
}
