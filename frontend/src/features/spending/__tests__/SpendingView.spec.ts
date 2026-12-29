// 소비 분석 화면: 상태별 표시, 요청 횟수, 기간과 주소, 늦은 응답, 분석 대기, 포커스, 계정 전환. 실제 http 계층을 쓰고 서버 응답만 가짜로 바꾼다.
import { mount, type VueWrapper } from '@vue/test-utils'
import { AxiosError, AxiosHeaders } from 'axios'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { configureHttp, http } from '@/api/http'
import { handleAnalysisMock } from '@/mocks/analysisMocks'
import { setMockAnalysisScenario, type MockAnalysisScenario } from '@/mocks/analysisState'
import { handleFinanceMock, seedFinanceMocks } from '@/mocks/financeMocks'
import { handleSpendingMock, setMockSpendingScenario, type MockSpendingScenario } from '@/mocks/spendingMocks'
import { handleTransactionMock } from '@/mocks/transactionMocks'
import { useAuthStore } from '@/stores/auth'
import { formatWon } from '@/utils/format'
import SpendingView from '../SpendingView.vue'

vi.mock('@/components/charts/CategoryDonutCanvas.vue', () => ({
  default: { props: ['amounts', 'colors', 'label'], emits: ['point', 'failed'], template: '<div class="fake-donut" role="img" :aria-label="label" @mouseenter="$emit(\'point\', 1)" @mouseleave="$emit(\'point\', null)" />' },
}))
vi.mock('@/components/charts/MonthlyBarCanvas.vue', () => ({ default: { props: ['bars', 'label'], template: '<div class="fake-bars" role="img" :aria-label="label" />' } }))

type Reply = { status: number; data?: unknown; headers?: Record<string, string>; network?: boolean }
type Ask = (params: Record<string, unknown>) => Reply | Promise<Reply>
const A = 'mock.user-a.dev'
const B = 'mock.user-b.dev'
const S1 = '/me/spending/summary'
const S4 = '/me/spending/anomalies'
const S3 = '/me/budget/daily'
const original = http.defaults.adapter
let calls: { url: string; params: Record<string, unknown> }[]
let override: Record<string, Ask | undefined>
let wrapper: VueWrapper | null
let router: Router

const error = (status: number, code: string, message = '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', headers?: Record<string, string>): Reply => ({ status, data: { code, message }, headers })
const FAIL = () => error(500, 'INTERNAL_ERROR')
const count = (url: string, period?: string) => calls.filter((c) => c.url === url && (period === undefined || c.params.period === period)).length
function real(url: string, params: Record<string, unknown>, token = A): Reply {
  return (
    handleFinanceMock('get', url, undefined, {}, token, true, false) ??
    handleAnalysisMock('get', url, token, true, false) ??
    handleSpendingMock('get', url, params, token, true, false) ??
    handleTransactionMock('get', url, params, token, true, false) ??
    error(404, 'RESOURCE_NOT_FOUND', '')
  )
}
/** 정상 응답에서 일부 값만 바꾼다. */
const changed = (url: string, over: Record<string, unknown>): Ask => (params) => {
  const r = real(url, params)
  return { ...r, data: { ...(r.data as object), ...over } }
}
const pass = async (ms = 0) => {
  await vi.advanceTimersByTimeAsync(ms)
  await nextTick()
}
function signIn(token: string) {
  const auth = useAuthStore()
  auth.startSession(token)
  auth.me = { userId: 1, email: 'a@example.test', nickname: null, role: 'ROLE_USER', emailVerified: true, createdAt: '2026-12-01T10:00:00+09:00', hasProfileImage: false, profileImageUpdatedAt: null }
}
async function open(path = '/spending', opts: { analysis?: MockAnalysisScenario; spending?: MockSpendingScenario; token?: string } = {}): Promise<void> {
  setMockAnalysisScenario(opts.analysis ?? 'normal')
  setMockSpendingScenario(opts.spending ?? 'normal')
  signIn(opts.token ?? A)
  router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/spending', component: SpendingView },
      { path: '/:p(.*)*', component: { template: '<i id="other" />' } },
    ],
  })
  await router.push(path)
  wrapper = mount({ template: '<main id="main" tabindex="-1"><RouterView /></main>' }, { global: { plugins: [router] }, attachTo: document.body })
  await pass()
  await vi.dynamicImportSettled()
  await pass()
}

const card = (id: string) => document.getElementById(`spending-${id}`)!.closest('section') as HTMLElement
const text = (id: string) => card(id).textContent!.replace(/\s+/g, ' ')
const find = (label: string, root: ParentNode = document) => Array.from(root.querySelectorAll('button')).find((e) => e.textContent!.replace(/\s+/g, ' ').trim().endsWith(label))
const button = (label: string, root?: ParentNode) => {
  const b = find(label, root)
  if (!b) throw new Error(`없는 버튼: ${label}`)
  return b
}
const selected = () => document.querySelector('.spending-page__period[aria-pressed="true"]')!.textContent!.trim()
const range = () => document.querySelector('.spending-page__range')?.textContent?.replace(/^조회 기간\s*/, '').trim()
const status = () => document.querySelector('.spending-page > [role="status"]')!.textContent
const anomalies = () => Array.from(card('anomalies').querySelectorAll('.anomaly__item'))

beforeEach(() => {
  vi.useFakeTimers({ now: new Date('2026-12-24T03:00:00Z') })
  setActivePinia(createPinia())
  seedFinanceMocks()
  calls = []
  override = {}
  wrapper = null
  configureHttp({ getToken: () => useAuthStore().token, onUnauthorized: () => useAuthStore().endSession() })
  http.defaults.adapter = async (config) => {
    const url = config.url ?? ''
    const params = (config.params ?? {}) as Record<string, unknown>
    calls.push({ url, params })
    const token = String(config.headers.Authorization ?? '').slice(7)
    const r = await (override[url]?.(params) ?? real(url, params, token))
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
  setMockSpendingScenario('normal')
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('정상 데이터', () => {
  it('세 조회를 한 번씩만 보내고 거래 목록은 부르지 않는다. 카드 순서는 읽는 순서와 같다', async () => {
    await open()
    expect(calls.map((c) => c.url).sort()).toEqual([S3, S4, S1])
    expect(Array.from(document.querySelectorAll('h2')).map((h) => h.textContent)).toEqual(['총 소비 금액', '월별 소비 비교', '이상 지출 내역', '카테고리별 지출', '일일 예산'])
    expect([selected(), range()]).toEqual(['이번 달', '2026.12.01 ~ 2026.12.24'])
  })

  it('서버의 카테고리를 합치거나 고치지 않고 모두 보여 준다', async () => {
    await open('/spending?period=LAST_6_MONTHS')
    const data = real(S1, { period: 'LAST_6_MONTHS' }).data as { totalSpent: number; fixedSpent: number; variableSpent: number; unclassifiedSpent: number; categories: { category: string; displayName: string; amount: number; share: string; count: number }[] }
    expect(data.categories.length).toBeGreaterThan(4)
    const rows = Array.from(card('categories').querySelectorAll('a')).map((a) => ['name', 'amount', 'share', 'count'].map((k) => a.querySelector(`.category__${k}`)!.textContent))
    expect(rows).toEqual(data.categories.map((c) => [c.displayName, formatWon(c.amount), `${c.share}%`, `${c.count}건`]))
    const donut = wrapper!.findComponent('.fake-donut') as unknown as { props: (k: string) => unknown }
    expect(donut.props('amounts')).toEqual(data.categories.map((c) => c.amount))
    expect(Array.from(card('total').querySelectorAll('.total__legend li')).map((l) => l.textContent)).toEqual([
      ...data.categories.slice(0, 3).map((c) => `${c.displayName}${c.share}%`),
      `그 밖의 ${data.categories.length - 3}개 카테고리`,
    ])
    expect(text('total')).toContain(formatWon(data.totalSpent))
    expect(Array.from(card('total').querySelectorAll('.total__types div')).map((d) => d.textContent)).toEqual([
      `고정비${formatWon(data.fixedSpent)}`,
      `변동비${formatWon(data.variableSpent)}`,
      `미분류${formatWon(data.unclassifiedSpent)}`,
    ])
  })

  it('가리킨 도넛 조각의 이름·금액·비율은 목록과 같은 값이다', async () => {
    await open()
    const donut = wrapper!.find('.fake-donut')
    await donut.trigger('mouseenter')
    const c = (real(S1, { period: 'THIS_MONTH' }).data as { categories: { displayName: string; amount: number; share: string }[] }).categories[1]!
    expect(wrapper!.find('.total__tip').text()).toBe(`${c.displayName}${formatWon(c.amount)}${c.share}%`)
    await donut.trigger('mouseleave')
    expect(wrapper!.find('.total__tip').exists()).toBe(false)
  })

  it('표시 이름이 없는 카테고리는 코드 그대로, 비율은 받은 문자열 그대로 보여 준다', async () => {
    override[S1] = changed(S1, { categories: [{ category: '온라인쇼핑', displayName: null, amount: 95_000, share: '6.10', count: 1_234 }] })
    await open()
    expect(text('categories')).toContain('온라인쇼핑6.10%1,234건95,000원')
  })

  it('월별 비교는 기간과 다른 범위를 적고 끝나지 않은 달만 표시한다. 표는 차트와 같은 값이다', async () => {
    await open()
    const trend = (real(S1, { period: 'THIS_MONTH' }).data as { monthlyTrend: { month: string; totalSpent: number; partial: boolean }[] }).monthlyTrend
    expect(text('monthly')).toContain('2026.07 ~ 2026.12')
    expect(text('monthly')).toContain('집계 중인 달')
    const bars = (wrapper!.findComponent('.fake-bars') as unknown as { props: (k: string) => unknown }).props('bars') as { month: string; amount: number; partial: boolean }[]
    expect(bars.map((b) => [b.month, b.amount, b.partial])).toEqual(trend.map((m) => [m.month, m.totalSpent, m.partial]))
    button('표로 보기', card('monthly')).click()
    await pass()
    const rows = Array.from(card('monthly').querySelectorAll('tbody tr')).map((r) => [r.querySelector('th')!.textContent, r.querySelector('td')!.textContent])
    expect(rows.map((r) => r[1])).toEqual(trend.map((m) => formatWon(m.totalSpent)))
    expect(rows[5]![0]).toBe('2026년 12월(집계 중)')
  })

  it('지난달에는 집계 중인 달이 없다', async () => {
    await open('/spending?period=LAST_MONTH')
    expect(text('monthly')).toContain('2026.06 ~ 2026.11')
    expect(text('monthly')).not.toContain('집계 중')
  })
})

describe('이상 지출', () => {
  it('실제 금액과 평소보다 늘어난 금액을 보여 준다', async () => {
    await open('/spending?period=LAST_MONTH')
    const a = (real(S4, { period: 'LAST_MONTH' }).data as { items: { displayName: string }[] }).items[0]!
    expect(anomalies().map((e) => Array.from(e.querySelectorAll('p')).map((x) => x.textContent))).toEqual([['가전 매장', '1,290,000원', `2026.11.17 · ${a.displayName}`, '평소 대비 +1,259,999원']])
    expect(text('anomalies')).toContain('1건')
  })

  it('비교할 수 없는 이유 6가지를 구분하고 0원으로 채우지 않는다', async () => {
    await open('/spending', { spending: 'baselines' })
    button('더 보기', card('anomalies')).click()
    await pass()
    expect(anomalies().map((e) => e.querySelector('.anomaly__compare')!.textContent)).toEqual([
      '평소 대비 +269,999원',
      '거래 내역을 분석하고 있습니다.',
      '평소 지출 금액을 확인할 수 없습니다.',
      '비교할 거래 내역이 부족합니다.',
      '평소 지출 금액을 확인할 수 없습니다.',
      '평소 지출 금액을 확인할 수 없습니다.',
    ])
    expect(text('anomalies')).not.toMatch(/(^|[^\d,])0원|null|NaN/)
  })

  it('0건이면 없다고 알리되, 분석 중이면 단정하지 않는다', async () => {
    await open('/spending', { spending: 'none' })
    expect(text('anomalies')).toContain('이 기간에 이상 지출이 없습니다.')
    wrapper!.unmount()
    await open('/spending', { spending: 'none', analysis: 'pending' })
    expect(text('anomalies')).toContain('거래 내역을 분석하고 있습니다.')
    expect(text('anomalies')).not.toContain('이상 지출이 없습니다')
  })

  it('처음 5건, [더 보기]마다 20건을 같은 기간으로 받고 끝나면 새 항목으로 포커스를 옮긴다', async () => {
    await open('/spending?period=LAST_MONTH', { spending: 'many' })
    expect(anomalies()).toHaveLength(5)
    const b = button('더 보기', card('anomalies'))
    b.focus()
    b.click()
    b.click()
    await pass()
    const asked = calls.filter((c) => c.url === S4).map((c) => [c.params.period, c.params.limit, c.params.cursor])
    expect(asked).toEqual([['LAST_MONTH', 5, undefined], ['LAST_MONTH', 20, 'mock-anomaly-5']])
    expect(anomalies()).toHaveLength(23)
    expect(find('더 보기')).toBeUndefined()
    expect(document.activeElement).toBe(anomalies()[5])
  })

  it('다음 쪽만 실패하면 받은 목록을 두고 그 자리에서 다시 시도한다', async () => {
    await open('/spending', { spending: 'many' })
    setMockSpendingScenario('moreError')
    override[S4] = (p) => (p.cursor ? FAIL() : real(S4, p))
    button('더 보기', card('anomalies')).click()
    await pass()
    expect(anomalies()).toHaveLength(5)
    expect(text('anomalies')).toContain('이상 지출 내역을 불러오지 못했습니다.')
    override = {}
    setMockSpendingScenario('many')
    button('다시 시도', card('anomalies')).click()
    await pass()
    expect(anomalies()).toHaveLength(23)
    expect(text('anomalies')).not.toContain('불러오지 못했습니다')
  })
})

describe('일일 예산 7일', () => {
  it('날짜마다 서버 값을 보여 주고 초과는 글자로도 알린다', async () => {
    await open('/spending', { analysis: 'budgetExceeded' })
    const b = real(S3, {}).data as { dailyBudget: number; days: { date: string; variableSpent: number; remaining: number; exceeded: boolean }[] }
    const rows = Array.from(card('budget').querySelectorAll('.week__day')).map((e) => e.textContent!.replace(/\s+/g, ''))
    expect(rows).toEqual(b.days.map((d) => `${d.date.replace(/-/g, '.')}변동지출${formatWon(d.variableSpent)}남은예산${formatWon(d.remaining)}${d.exceeded ? '예산초과' : ''}`))
    expect(rows[6]).toContain('예산초과')
    expect(text('budget')).toContain(`일일 예산${formatWon(b.dailyBudget)}`)
  })

  it('딱 맞게 쓴 날, 예산 0원, 계산할 수 없는 예산을 구분한다', async () => {
    await open('/spending', { analysis: 'budgetAllUsed' })
    expect(card('budget').querySelector('.week__day:last-child')!.textContent).toContain('예산을 모두 사용했습니다.')
    wrapper!.unmount()
    await open('/spending', { analysis: 'budgetZero' })
    expect([card('budget').querySelectorAll('.week__track').length, text('budget').includes('예산 초과')]).toEqual([0, false])
    expect(text('budget')).toContain('일일 예산0원')
    wrapper!.unmount()
    await open('/spending', { analysis: 'simpleAverage' })
    expect(text('budget')).toContain('예산을 계산할 수 없습니다.')
    expect([text('budget').includes('남은 예산'), text('budget').includes('변동 지출')]).toEqual([false, true])
  })

  it('재무정보가 없어도 소비는 보여 주고 예산 자리에서만 등록을 안내한다', async () => {
    override[S3] = () => error(422, 'PROFILE_REQUIRED', '재무정보를 먼저 등록해 주세요.')
    await open()
    expect(text('budget')).toContain('재무정보를 등록하면 잔액 전망과 예산을 확인할 수 있습니다.')
    expect(card('budget').querySelector('a')!.getAttribute('href')).toBe('/finance')
    expect(card('categories').querySelectorAll('a').length).toBeGreaterThan(0)
  })

  it('데이터가 부족하면 서버 문구를 예산 자리에만 보여 준다', async () => {
    await open('/spending', { analysis: 'insufficient' })
    expect(text('budget')).toContain('분석을 하려면 최소 30일의 거래 데이터가 필요합니다.')
    expect(document.body.textContent!.split('최소 30일').length).toBe(2)
  })
})

describe('기간과 주소', () => {
  it('기간을 바꾸면 소비와 이상 지출만 새 기간으로 받고 주소에 남긴다. 일일 예산은 다시 받지 않는다', async () => {
    await open()
    button('3개월').click()
    await pass()
    expect([selected(), range(), router.currentRoute.value.fullPath]).toEqual(['3개월', '2026.10.01 ~ 2026.12.24', '/spending?period=LAST_3_MONTHS'])
    expect([count(S1, 'LAST_3_MONTHS'), count(S4, 'LAST_3_MONTHS'), count(S3)]).toEqual([1, 1, 1])
    expect(status()).toMatch(/^2026\.10\.01 ~ 2026\.12\.24 총 소비 금액 [\d,]+원$/)
    button('3개월').click()
    await pass()
    expect(count(S1)).toBe(2)
  })

  it('뒤로·앞으로 가기로 기간이 돌아온다', async () => {
    await open()
    button('지난달').click()
    await pass()
    button('6개월').click()
    await pass()
    router.back()
    await pass()
    expect([selected(), range()]).toEqual(['지난달', '2026.11.01 ~ 2026.11.30'])
    router.back()
    await pass()
    expect([selected(), router.currentRoute.value.fullPath]).toEqual(['이번 달', '/spending'])
    router.forward()
    await pass()
    expect(selected()).toBe('지난달')
  })

  it.each(['/spending?period=CUSTOM', '/spending?period=', '/spending?period=LAST_MONTH&period=THIS_MONTH', '/spending?period=%00'])('쓸 수 없는 기간은 이번 달로 연다: %s', async (path) => {
    await open(path)
    expect([selected(), count(S1, 'THIS_MONTH')]).toEqual(['이번 달', 1])
  })

  it('이전 기간의 늦은 응답은 새 기간 화면에 나오지 않는다', async () => {
    await open()
    const release: Record<string, () => void> = {}
    for (const url of [S1, S4]) {
      override[url] = (p) => (p.period === 'LAST_MONTH' ? new Promise((r) => (release[url] = () => r(real(url, p)))) : real(url, p))
    }
    button('지난달').click()
    await pass()
    expect(card('total').textContent).not.toContain('원')
    button('6개월').click()
    await pass()
    const before = document.querySelector('.spending-page__grid')!.textContent
    release[S1]!()
    release[S4]!()
    await pass()
    expect(document.querySelector('.spending-page__grid')!.textContent).toBe(before)
    expect([selected(), range()]).toEqual(['6개월', '2026.07.01 ~ 2026.12.24'])
  })

  it('이어 받던 이상 지출도 기간을 바꾸면 버린다', async () => {
    await open('/spending', { spending: 'many' })
    let release = () => {}
    override[S4] = (p) => (p.cursor ? new Promise((r) => (release = () => r(real(S4, p)))) : real(S4, p))
    button('더 보기').click()
    await pass()
    button('지난달').click()
    await pass()
    release()
    await pass()
    expect(anomalies()).toHaveLength(5)
    expect(anomalies()[0]!.textContent).toContain('2026.11.30')
    expect(find('더 보기')).toBeDefined()
  })

  it('다른 화면으로 나가는 주소의 period는 읽지 않는다', async () => {
    await open()
    const sent = calls.length
    void router.push('/transactions?period=LAST_MONTH&type=EXPENSE')
    await pass()
    expect(document.getElementById('other')).not.toBeNull()
    expect(calls.length).toBe(sent)
  })

  it('카테고리는 같은 기간·지출·카테고리 주소로 이어진다', async () => {
    await open('/spending?period=LAST_MONTH')
    const c = (real(S1, { period: 'LAST_MONTH' }).data as { categories: { category: string; count: number }[] }).categories
    const links = Array.from(card('categories').querySelectorAll('a'))
    expect(links).toHaveLength(c.length)
    links.forEach((a, i) => {
      const q = new URL(a.getAttribute('href')!, 'http://x').searchParams
      expect(Object.fromEntries(q)).toEqual({ period: 'LAST_MONTH', type: 'EXPENSE', category: c[i]!.category })
      // 넘긴 조건으로 받은 거래 목록의 건수가 카테고리 건수와 같다.
      const list = real('/me/transactions', { from: '2026-11-01', to: '2026-11-30', txType: 'EXPENSE', category: c[i]!.category, limit: 100 }).data as { items: unknown[] }
      expect(list.items).toHaveLength(c[i]!.count)
    })
  })
})

describe('처음 여는 동안의 자리(화면 밀림 방지)', () => {
  const heldCards = () => Array.from(document.querySelectorAll('.spending-page__held h2')).map((h) => h.textContent)

  it('소비 요약이 오기 전에는 불러오는 중인 아래 카드만 자리만 두고, 먼저 온 결과는 바로 보여 준다', async () => {
    let release = () => {}
    override[S1] = (p) => new Promise((r) => (release = () => r(real(S1, p))))
    await open()
    expect(heldCards()).toEqual(['월별 소비 비교', '카테고리별 지출'])
    expect(card('budget').querySelectorAll('.week__day')).toHaveLength(7)
    expect(document.querySelector('.spending-page__range')).not.toBeNull()
    release()
    await pass()
    expect(heldCards()).toEqual([])
  })

  it('소비 요약이 실패해도 나머지 카드를 보여 준다', async () => {
    override[S1] = FAIL
    override[S4] = () => new Promise(() => {})
    await open()
    expect(heldCards()).toEqual([])
    expect(text('anomalies')).toContain('불러오는 중')
  })

  it('한 번 열린 뒤 기간을 바꿀 때는 카드를 감추지 않는다', async () => {
    await open()
    override[S1] = () => new Promise(() => {})
    button('지난달').click()
    await pass()
    expect(heldCards()).toEqual([])
    expect(text('monthly')).toContain('불러오는 중')
  })
})

describe('분석 대기', () => {
  it('예산이 대기하면 예산만 3초마다 확인하고, 풀리면 소비를 다시 받은 뒤 이상 지출을 한 번 다시 받는다', async () => {
    await open('/spending', { analysis: 'pendingThenReady' })
    expect(card('budget').getAttribute('aria-busy')).toBe('true')
    expect(text('total')).toContain('분석이 끝나면 값이 바뀔 수 있습니다.')
    await pass(6000)
    expect([count(S3), count(S1), count(S4)]).toEqual([3, 1, 1])
    await pass(3000)
    expect([count(S3), count(S1), count(S4)]).toEqual([4, 2, 2])
    expect(text('total')).not.toContain('바뀔 수 있습니다')
    expect(card('budget').querySelectorAll('.week__day')).toHaveLength(7)
    expect(status()).toBe('분석 결과가 표시되었습니다.')
    await pass(30_000)
    expect([count(S3), count(S1), count(S4)]).toEqual([4, 2, 2])
  })

  it('503이 없는 화면(재무정보 미등록)에서는 소비만 3초마다 확인하고 끝나면 이상 지출을 한 번 다시 받는다', async () => {
    override[S3] = () => error(422, 'PROFILE_REQUIRED', '')
    await open('/spending', { analysis: 'pendingThenReady' })
    await pass(6000)
    expect([count(S1), count(S4)]).toEqual([3, 1])
    await pass(3000)
    expect([count(S1), count(S4), count(S3)]).toEqual([4, 2, 1])
    await pass(30_000)
    expect([count(S1), count(S4)]).toEqual([4, 2])
  })

  it('기간을 바꿔도 60초 제한은 이어지고, 끝나면 직접 확인할 수 있다', async () => {
    override[S3] = () => error(422, 'PROFILE_REQUIRED', '')
    await open('/spending', { analysis: 'pending' })
    await pass(30_000)
    button('지난달').click()
    await pass(30_000)
    expect(count(S1, 'LAST_MONTH')).toBe(10) // 처음 1회 + 3초마다 9회(60초에 멈춤)
    await pass(30_000)
    button('6개월').click()
    await pass(30_000)
    expect(count(S1, 'LAST_6_MONTHS')).toBe(1)
    expect(text('total')).toContain('분석 결과를 다시 확인해 주세요.')
    setMockAnalysisScenario('normal')
    const b = button('다시 확인하기', card('total'))
    b.focus()
    b.click()
    await pass()
    expect([count(S1, 'LAST_6_MONTHS'), count(S4, 'LAST_6_MONTHS')]).toEqual([2, 2])
    expect(document.activeElement!.id).toBe('spending-total')
  })

  it('분석이 끝난 뒤 이상 지출을 다시 받지 못하면 받은 목록을 두고 다시 시도하게 한다', async () => {
    override[S3] = () => error(422, 'PROFILE_REQUIRED', '')
    await open('/spending?period=LAST_MONTH', { analysis: 'pendingThenReady' })
    override[S4] = FAIL
    await pass(9000)
    expect(anomalies()).toHaveLength(1)
    expect(text('anomalies')).toContain('이상 지출 내역을 불러오지 못했습니다.')
    override[S4] = undefined
    button('다시 시도', card('anomalies')).click()
    await pass()
    expect(text('anomalies')).toContain('평소 대비 +')
    expect(document.activeElement).not.toBeNull()
  })
})

describe('실패', () => {
  it('한 조회만 실패하면 그 카드에서만 다시 시도한다', async () => {
    override[S1] = FAIL
    await open()
    expect(document.querySelector('.spending-page__failure')).toBeNull()
    expect(Array.from(document.querySelectorAll('button')).filter((b) => b.textContent!.trim() === '다시 시도')).toHaveLength(1)
    expect(text('categories')).toContain('소비 분석을 불러오지 못했습니다.')
    expect(card('budget').querySelectorAll('.week__day')).toHaveLength(7)
    override = {}
    const b = button('다시 시도', card('total'))
    b.focus()
    b.click()
    await pass()
    expect([count(S1), count(S4), count(S3)]).toEqual([2, 1, 1])
    expect(document.activeElement!.id).toBe('spending-total')
  })

  it('모두 실패하면 위에서 한 번만 다시 시도하고 포커스를 본문에 둔다', async () => {
    override = { [S1]: FAIL, [S4]: FAIL, [S3]: FAIL }
    await open()
    const retries = Array.from(document.querySelectorAll('button')).filter((b) => b.textContent!.trim() === '다시 시도')
    expect(retries).toHaveLength(1)
    override = {}
    retries[0]!.focus()
    retries[0]!.click()
    await pass()
    expect([count(S1), count(S4), count(S3)]).toEqual([2, 2, 2])
    expect(document.querySelector('.spending-page__failure')).toBeNull()
    expect(document.activeElement!.id).toBe('main')
  })

  it('재요청 제한 중에는 다시 시도와 기간 변경을 보내지 않고, 끝나면 다시 쓸 수 있다', async () => {
    override[S1] = () => error(429, 'TOO_MANY_REQUESTS', '요청이 많습니다.', { 'retry-after': '30' })
    await open()
    const sent = calls.length
    expect(button('지난달').getAttribute('aria-disabled')).toBe('true')
    button('지난달').click()
    await router.push('/spending?period=LAST_6_MONTHS')
    await pass()
    expect(count(S1, 'LAST_6_MONTHS')).toBe(0)
    expect(button('다시 시도', card('total')).hasAttribute('disabled')).toBe(true)
    override = {}
    await pass(31_000)
    expect(count(S1, 'LAST_6_MONTHS')).toBe(0)
    button('다시 시도', card('total')).click()
    await pass()
    expect([count(S1, 'LAST_6_MONTHS'), range()]).toEqual([1, '2026.07.01 ~ 2026.12.24'])
    expect(calls.length).toBeGreaterThan(sent)
  })

  it('계약과 다른 응답은 성공으로 보여 주지 않는다', async () => {
    override[S1] = changed(S1, { totalSpent: '1000' })
    await open()
    expect(text('total')).toContain('소비 분석을 불러오지 못했습니다.')
  })

  it('지출이 없으면 차트 없이 0원과 안내를 보여 준다', async () => {
    const empty = { totalSpent: 0, fixedSpent: 0, variableSpent: 0, unclassifiedSpent: 0, anomalySpent: 0, anomalyCount: 0, categories: [] }
    override[S1] = changed(S1, empty)
    await open()
    expect(text('total')).toContain('0원이 기간에 지출 내역이 없습니다.')
    expect(document.querySelector('.fake-donut')).toBeNull()
    expect(text('categories')).toContain('이 기간에 지출 내역이 없습니다.')
  })

  it('6개월이 모두 0원이면 빈 축 대신 안내를 보여 준다. 한 달이라도 있으면 차트를 보여 준다', async () => {
    await open('/spending', { token: B })
    expect(text('monthly')).toContain('이 기간에 지출 내역이 없습니다.')
    expect([document.querySelector('.fake-bars'), text('monthly').includes('집계 중')]).toEqual([null, false])
    wrapper!.unmount()
    const trend = ['07', '08', '09', '10', '11', '12'].map((m) => ({ month: `2026-${m}`, totalSpent: m === '08' ? 1 : 0, partial: m === '12' }))
    override[S1] = changed(S1, { monthlyTrend: trend })
    await open()
    expect(document.querySelector('.fake-bars')).not.toBeNull()
  })

  it('분석 미해결 안내는 한 번만 보인다', async () => {
    await open('/spending', { analysis: 'unresolved' })
    expect(document.body.textContent!.split('일부 거래 분석을 완료하지 못했습니다.')).toHaveLength(2)
  })

  it('낮은 신뢰도는 예측을 쓰는 일일 예산에만 한 번 알리고 정상 결과에는 없다', async () => {
    const LOW = '거래 내역이 충분하지 않아 분석 결과가 실제와 다를 수 있습니다.'
    await open('/spending', { analysis: 'lowConfidence' })
    expect(document.body.textContent!.split(LOW)).toHaveLength(2)
    expect(text('total')).not.toContain(LOW)
    wrapper!.unmount()
    await open()
    expect(document.body.textContent).not.toContain(LOW)
  })
})

describe('계정 격리', () => {
  it('로그아웃하면 받은 값이 바로 사라지고 늦은 응답도 나오지 않는다. 다음 계정에는 자기 값만 보인다', async () => {
    await open('/spending?period=LAST_MONTH')
    const amount = document.querySelector('.total__amount')!.textContent!
    let release = () => {}
    override[S1] = (p) => new Promise((r) => (release = () => r(real(S1, p))))
    button('3개월').click()
    await pass()
    useAuthStore().endSession()
    release()
    await pass(10_000)
    expect(document.body.textContent).not.toContain('원2026')
    expect(document.querySelector('.total__amount')).toBeNull()
    expect(anomalies()).toHaveLength(0)
    wrapper!.unmount()
    override = {}
    calls = []
    await open('/spending', { token: B })
    expect(document.body.textContent).not.toContain(amount)
    expect(text('total')).toContain('이 기간에 지출 내역이 없습니다.')
  })

  it('화면을 떠나면 요청과 자동 확인이 모두 멈춘다', async () => {
    await open('/spending', { analysis: 'pending' })
    await router.push('/home')
    const sent = calls.length
    await pass(30_000)
    expect(calls.length).toBe(sent)
  })
})
