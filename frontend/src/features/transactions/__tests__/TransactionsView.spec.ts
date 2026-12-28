import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { CategoryItem, CursorPage, SpendingPeriod, SpendingSummary, TransactionItem } from '@/api/types'
import { advanceEpoch } from '@/app/session'
import { useAuthStore } from '@/stores/auth'
import TransactionsView from '../TransactionsView.vue'

vi.mock('@/api/endpoints/transactions', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/endpoints/transactions')>()
  return { ...real, fetchTransactionPage: vi.fn<typeof real.fetchTransactionPage>() }
})
vi.mock('@/api/endpoints/spending', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/endpoints/spending')>()
  return { ...real, fetchSpendingSummary: vi.fn<typeof real.fetchSpendingSummary>() }
})
vi.mock('@/api/endpoints/categories', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/endpoints/categories')>()
  return { ...real, fetchCategories: vi.fn<typeof real.fetchCategories>() }
})
import { fetchTransactionPage } from '@/api/endpoints/transactions'
import { fetchSpendingSummary } from '@/api/endpoints/spending'
import { fetchCategories } from '@/api/endpoints/categories'

const stub = { template: '<div />' }

const RANGES: Record<SpendingPeriod, [string, string]> = {
  THIS_MONTH: ['2026-12-01', '2026-12-22'],
  LAST_MONTH: ['2026-11-01', '2026-11-30'],
  LAST_3_MONTHS: ['2026-10-01', '2026-12-22'],
  LAST_6_MONTHS: ['2026-07-01', '2026-12-22'],
}

function summary(period: SpendingPeriod, over: Partial<SpendingSummary> = {}): SpendingSummary {
  const [from, to] = RANGES[period]
  return {
    period,
    from,
    to,
    today: '2026-12-22',
    incomeTotal: 2_500_000,
    totalSpent: 1_250_000,
    netAmount: 1_250_000,
    analysisPending: false,
    computedAt: '2026-12-22T10:00:00+09:00',
    ...over,
  }
}

let nextId = 1
function tx(over: Partial<TransactionItem> = {}): TransactionItem {
  return {
    id: nextId++,
    transactedOn: '2026-12-10',
    description: '동네 마트',
    amount: 38_400,
    txType: 'EXPENSE',
    entryKind: 'NORMAL',
    category: 'Groceries',
    accountName: null,
    source: 'CSV',
    expenseType: 'VARIABLE',
    isExcluded: false,
    exclusionReason: null,
    isAnomaly: false,
    editable: false,
    version: 0,
    ...over,
  }
}

function page(items: TransactionItem[], nextCursor: string | null = null): CursorPage<TransactionItem> {
  return { items, nextCursor, hasNext: nextCursor !== null }
}

const CATS: CategoryItem[] = [
  { code: 'Groceries', displayName: '장보기' },
  { code: 'Paycheck', displayName: '급여' },
]

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

async function open() {
  setActivePinia(createPinia())
  const auth = useAuthStore()
  auth.token = 'a.b.c'
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/transactions', component: TransactionsView },
      { path: '/:p(.*)*', component: stub },
    ],
  })
  await router.push('/transactions')
  await router.isReady()
  const App = { template: '<RouterView />' }
  const wrapper = mount(App, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return { wrapper, router }
}

const button = (w: VueWrapper, text: string) => w.findAll('button').find((b) => b.text().trim() === text)
async function click(w: VueWrapper, text: string) {
  const b = button(w, text)
  if (!b) throw new Error(`no button ${text}`)
  await b.trigger('click')
  await flushPromises()
}
const listCall = (i: number) => vi.mocked(fetchTransactionPage).mock.calls[i]!
const rows = (w: VueWrapper) => w.findAll('.tx-row:not(.tx-row--head)')

beforeEach(() => {
  nextId = 1
  vi.mocked(fetchTransactionPage).mockReset()
  vi.mocked(fetchSpendingSummary).mockReset()
  vi.mocked(fetchCategories).mockReset()
  vi.mocked(fetchCategories).mockResolvedValue(CATS)
  vi.mocked(fetchSpendingSummary).mockImplementation(async (p) => summary(p))
})

afterEach(() => {
  document.body.innerHTML = ''
  vi.restoreAllMocks()
  vi.useRealTimers()
})

describe('거래 내역: 기본 기간과 KPI', () => {
  it('처음에는 이번 달 S1을 받고, 그 응답의 from·to로 목록을 조회한다', async () => {
    vi.mocked(fetchSpendingSummary).mockResolvedValue(summary('THIS_MONTH', { from: '2026-12-01', to: '2026-12-21' }))
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    expect(vi.mocked(fetchSpendingSummary).mock.calls[0]![0]).toBe('THIS_MONTH')
    expect(listCall(0)[0]).toEqual({ from: '2026-12-01', to: '2026-12-21' })
    expect(listCall(0)[1]).toBeNull()
    expect(wrapper.text()).toContain('2026.12.01 ~ 2026.12.21')
    expect(button(wrapper, '이번 달')!.attributes('aria-pressed')).toBe('true')
  })

  it.each([
    ['지난달', 'LAST_MONTH'],
    ['3개월', 'LAST_3_MONTHS'],
    ['6개월', 'LAST_6_MONTHS'],
  ] as const)('%s → S1(%s)의 기간으로 목록을 처음부터 다시 조회', async (label, period) => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    await click(wrapper, label)
    expect(vi.mocked(fetchSpendingSummary).mock.lastCall![0]).toBe(period)
    const [from, to] = RANGES[period]
    expect(listCall(1)[0]).toEqual({ from, to })
    expect(listCall(1)[1]).toBeNull()
    expect(button(wrapper, label)!.attributes('aria-pressed')).toBe('true')
    expect(button(wrapper, '이번 달')!.attributes('aria-pressed')).toBe('false')
  })

  it('KPI는 서버 값 그대로(차이가 음수면 − 표시), 화면에서 계산하지 않는다', async () => {
    vi.mocked(fetchSpendingSummary).mockResolvedValue(summary('THIS_MONTH', { incomeTotal: 100, totalSpent: 999, netAmount: -12_345 }))
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    const kpi = wrapper.find('.tx-metric').text()
    expect(kpi).toContain('100원')
    expect(kpi).toContain('999원')
    expect(kpi).toContain('−12,345원')
    expect(kpi).not.toContain('−899원')
  })

  // 2026-12-22 A5 승인으로 의도된 계약 변경: S1 실패는 목록 실패 문장이 아니라 합계 실패 문장으로, KPI 자리에서 안내한다.
  it('S1 실패는 목록을 부르지 않고 KPI 자리에 합계 실패(A5) + [다시 시도] 하나, 다시 시도가 성공하면 목록', async () => {
    vi.mocked(fetchSpendingSummary)
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', traceId: 't-1' }))
      .mockResolvedValueOnce(summary('THIS_MONTH'))
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx({ description: '복구된 거래' })]))
    const { wrapper } = await open()
    expect(fetchTransactionPage).not.toHaveBeenCalled()
    const kpiArea = wrapper.find('.tx-kpi')
    expect(kpiArea.text()).toContain('조회 기간의 합계를 불러오지 못했습니다.')
    expect(kpiArea.text()).toContain('합계를 불러오면 같은 기간의 거래 내역이 함께 표시됩니다.')
    expect(kpiArea.text()).toContain('오류 확인 번호: t-1')
    expect(wrapper.text()).not.toContain('거래 내역을 불러오지 못했습니다.')
    expect(wrapper.find('.tx-list').text()).toContain('조회 기간을 확인한 뒤 거래 내역을 보여 드립니다.')
    expect(wrapper.findAll('button').filter((b) => b.text().trim() === '다시 시도')).toHaveLength(1)
    expect(wrapper.text().match(/오류 확인 번호/g)).toHaveLength(1)
    expect(wrapper.find('.tx-metric').exists()).toBe(false)
    await click(wrapper, '다시 시도')
    expect(fetchSpendingSummary).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('복구된 거래')
  })
})

describe('거래 내역: 직접 선택', () => {
  async function openCustom() {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const ctx = await open()
    await click(ctx.wrapper, '직접 선택')
    return ctx
  }

  it('[직접 선택]만으로는 요청하지 않고, 시작일 > 종료일이면 요청 없이 오류', async () => {
    const { wrapper } = await openCustom()
    expect(fetchTransactionPage).toHaveBeenCalledTimes(1)
    const [from, to] = wrapper.findAll('input[type="date"]')
    await from!.setValue('2026-12-10')
    await to!.setValue('2026-12-01')
    await wrapper.find('form.tx-custom').trigger('submit')
    await flushPromises()
    expect(fetchTransactionPage).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[role="alert"]').text()).toBe('시작일은 종료일보다 늦을 수 없습니다.')
    expect(from!.attributes('aria-invalid')).toBe('true')
  })

  it('정상 범위는 목록만 조회하고 S1을 추가로 부르지 않는다. 일치하는 S1이 없으면 §11 #8 안내', async () => {
    const { wrapper } = await openCustom()
    const s1Calls = vi.mocked(fetchSpendingSummary).mock.calls.length
    const [from, to] = wrapper.findAll('input[type="date"]')
    await from!.setValue('2026-12-03')
    await to!.setValue('2026-12-09')
    await wrapper.find('form.tx-custom').trigger('submit')
    await flushPromises()
    expect(vi.mocked(fetchSpendingSummary).mock.calls.length).toBe(s1Calls)
    expect(listCall(1)[0]).toEqual({ from: '2026-12-03', to: '2026-12-09' })
    expect(wrapper.find('.tx-metric').exists()).toBe(false)
    expect(wrapper.text()).toContain('합계를 확인하려면 기본 제공 기간을 선택해 주세요.')
  })

  it('같은 세션에서 받은 S1과 기간이 정확히 같으면 그 KPI를 보여 준다', async () => {
    vi.mocked(fetchSpendingSummary).mockImplementation(async (p) => summary(p, { incomeTotal: p === 'LAST_MONTH' ? 777 : 1 }))
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    await click(wrapper, '지난달')
    await click(wrapper, '직접 선택')
    const [from, to] = wrapper.findAll('input[type="date"]')
    expect((from!.element as HTMLInputElement).value).toBe('2026-11-01')
    await to!.setValue('2026-11-30')
    await wrapper.find('form.tx-custom').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.tx-metric').text()).toContain('777원')
    await to!.setValue('2026-11-29')
    await wrapper.find('form.tx-custom').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.tx-metric').exists()).toBe(false)
    expect(wrapper.text()).toContain('합계를 확인하려면 기본 제공 기간을 선택해 주세요.')
  })
})

describe('거래 내역: 유형 탭·필터', () => {
  it('유형 탭은 목록에만 적용하고 S1은 다시 부르지 않으며, KPI에 §11 #9와 필터 미적용 표시', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    expect(wrapper.text()).not.toContain('필터 미적용')
    await click(wrapper, '수입')
    expect(fetchSpendingSummary).toHaveBeenCalledTimes(1)
    expect(listCall(1)[0]).toEqual({ from: '2026-12-01', to: '2026-12-22', txType: 'INCOME' })
    expect(wrapper.find('.tx-kpi__note').text()).toBe('필터 미적용 · 합계는 조회 기간 전체 기준입니다.')
    expect(wrapper.find('.tx-metric').text()).toContain('1,250,000원')
  })

  it('필터 영역은 접고 펼칠 수 있고, [필터 적용]에서만 목록을 커서 없이 다시 조회한다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    const toggle = wrapper.find('.tx-filter-toggle')
    expect(toggle.attributes('aria-expanded')).toBe('false')
    await toggle.trigger('click')
    expect(toggle.attributes('aria-expanded')).toBe('true')
    expect(wrapper.find(`#${toggle.attributes('aria-controls')}`).isVisible()).toBe(true)
    const selects = wrapper.findAll('form.tx-filters select')
    await selects[1]!.setValue('Groceries')
    expect(fetchTransactionPage).toHaveBeenCalledTimes(1)
    await wrapper.find('form.tx-filters input[type="search"]').setValue('  마트 ')
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(listCall(1)[0]).toEqual({ from: '2026-12-01', to: '2026-12-22', category: 'Groceries', q: '마트' })
    expect(listCall(1)[1]).toBeNull()
    expect(toggle.text()).toContain('2')
  })

  it('카테고리 선택지는 서버 응답 순서·표시명 그대로', async () => {
    vi.mocked(fetchCategories).mockResolvedValue([
      { code: 'Z', displayName: '마지막' },
      { code: 'A', displayName: '처음' },
    ])
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([]))
    const { wrapper } = await open()
    const options = wrapper.findAll('form.tx-filters select')[1]!.findAll('option')
    expect(options.map((o) => o.text())).toEqual(['전체', '마지막', '처음'])
  })

  it('카테고리 목록 실패는 선택만 막고 목록 조회는 계속한다', async () => {
    vi.mocked(fetchCategories).mockRejectedValue(new ApiError({ kind: 'network' }))
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx({ category: 'Groceries' })]))
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('카테고리 목록을 불러오지 못했습니다.')
    expect(wrapper.findAll('form.tx-filters select')[1]!.attributes('disabled')).toBeDefined()
    expect(rows(wrapper)[0]!.find('.tx-cat').text()).toBe('Groceries')
  })
})

describe('거래 내역: 목록 표시', () => {
  it('서버 순서 그대로, 금액 부호·카테고리 표시명·직접 입력·이상 지출 표시', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(
      page([
        tx({ description: '급여', txType: 'INCOME', amount: 3_200_000, category: 'Paycheck', transactedOn: '2026-12-20' }),
        tx({ description: '가전 매장', amount: 1_290_000, isAnomaly: true }),
        tx({ description: '점심', source: 'MANUAL', editable: true, category: 'Unknown Code' }),
      ]),
    )
    const { wrapper } = await open()
    const r = rows(wrapper)
    expect(r.map((x) => x.find('.tx-name__text').text())).toEqual(['급여', '가전 매장', '점심'])
    // 거래 유형은 금액과 다른 열이라 금액 칸에는 금액만 있다. 날짜 칸에는 카드 배치용 유형 글자가 함께 있다.
    expect(r[0]!.find('.tx-amount').text()).toBe('+3,200,000원')
    expect(r[0]!.find('.tx-type').text()).toBe('수입')
    expect(r[0]!.find('.tx-cat').text()).toBe('급여')
    expect(r[0]!.find('.tx-date').text()).toBe('2026.12.20 · 수입')
    expect(r[1]!.find('.tx-amount').text()).toBe('−1,290,000원')
    expect(r[1]!.find('.tx-type').text()).toBe('지출')
    expect(r[1]!.text()).toContain('이상 지출')
    expect(r[2]!.text()).toContain('직접 입력')
    expect(r[2]!.find('.tx-cat').text()).toBe('Unknown Code')
  })

  it('표는 5열이고 머리글과 모든 행의 칸 순서가 같다(유형이 없는 행도 빈칸을 둬 열이 밀리지 않는다)', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(
      page([tx({ txType: 'INCOME', category: 'Paycheck', expenseType: null }), tx(), tx({ entryKind: 'REFUND', expenseType: null })]),
    )
    const { wrapper } = await open()
    expect(wrapper.findAll('[role="columnheader"]').map((h) => h.text())).toEqual(['거래일', '카테고리', '거래 내용', '거래 유형', '금액'])
    const order = ['tx-date', 'tx-cat', 'tx-name', 'tx-type', 'tx-amount']
    const all = wrapper.findAll('.tx-table [role="row"]')
    expect(all).toHaveLength(4)
    for (const row of all) {
      expect(Array.from(row.element.children).map((c) => order.find((n) => c.classList.contains(n)))).toEqual(order)
    }
  })

  it('B11: 거래 유형 글자는 금액 색·부호와 같은 기준. 취소 행·모르는 유형은 붙이지 않고, 카드 대금은 서버 값대로 "지출"', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(
      page([
        tx({ description: '카드 대금 납부', amount: 820_000, category: 'Credit Card Payment', expenseType: null, isExcluded: true, exclusionReason: 'CARD_PAYMENT' }),
        tx({ description: '결제 취소', amount: 27_900, entryKind: 'REFUND', expenseType: null, isExcluded: true, exclusionReason: 'REFUND_MATCHED' }),
        tx({ description: '모르는 유형', txType: 'TRANSFER' as never, expenseType: null }),
      ]),
    )
    const { wrapper } = await open()
    const r = rows(wrapper)
    expect(r[0]!.find('.tx-type').text()).toBe('지출')
    expect(r[0]!.find('.tx-amount .money').text()).toBe('−820,000원')
    expect(r[0]!.text()).toContain('카드 대금 · 집계 제외')
    // 취소 행: 부호·유형 글자 없음, "취소 거래" 표시는 그대로
    expect(r[1]!.find('.tx-type').text()).toBe('')
    expect(r[1]!.find('.tx-date__type').exists()).toBe(false)
    expect(r[1]!.find('.tx-amount .money').text()).toBe('27,900원')
    expect(r[1]!.text()).toContain('취소 거래')
    // 모르는 유형: 추측해서 붙이지 않음
    expect(r[2]!.find('.tx-type').text()).toBe('')
    expect(r[2]!.find('.tx-date').text()).toBe('2026.12.10')
  })

  it('B13: KPI 글자 크기 비율은 보통 금액이면 승인값 10.6, 13자리 이상이면 가장 긴 값에 맞춰 커진다(세 값 같은 크기)', async () => {
    vi.mocked(fetchSpendingSummary).mockResolvedValueOnce(summary('THIS_MONTH', { incomeTotal: 3_200_000, totalSpent: 1_290_000, netAmount: 1_910_000 }))
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    expect((wrapper.find('.tx-metric').element as HTMLElement).style.getPropertyValue('--kpi-fit')).toBe('10.6')
    expect(wrapper.findAll('.tx-metric__value').map((v) => v.text())).toEqual(['3,200,000원', '1,290,000원', '+1,910,000원'])
  })

  it('빈 기간과 필터 결과 없음은 다른 안내', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([]))
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('이 기간에 거래 내역이 없습니다.')
    await click(wrapper, '지출')
    expect(wrapper.text()).toContain('조건에 맞는 거래 내역이 없습니다.')
  })

  it('조회가 늦으면 불러오는 중 안내(300ms 뒤), 그 전에는 빈 영역', async () => {
    vi.useFakeTimers()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockReturnValue(d.promise)
    const { wrapper } = await open()
    expect(wrapper.find('.tx-list').attributes('aria-busy')).toBe('true')
    expect(wrapper.text()).not.toContain('거래 내역을 불러오고 있습니다.')
    await vi.advanceTimersByTimeAsync(300)
    expect(wrapper.text()).toContain('거래 내역을 불러오고 있습니다.')
    d.resolve(page([tx()]))
    await flushPromises()
    expect(wrapper.text()).not.toContain('거래 내역을 불러오고 있습니다.')
    expect(wrapper.find('.tx-list').attributes('aria-busy')).toBe('false')
  })

  it('목록 429는 Retry-After 안내와 그동안 [다시 시도] 비활성', async () => {
    vi.mocked(fetchTransactionPage).mockRejectedValue(
      new ApiError({ kind: 'http', status: 429, code: 'TOO_MANY_REQUESTS', serverMessage: '요청이 많습니다.', retryAfterSeconds: 30 }),
    )
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('요청이 많습니다.')
    expect(button(wrapper, '다시 시도')!.attributes('disabled')).toBeDefined()
  })

  it('응답 계약 위반은 성공으로 보여 주지 않는다', async () => {
    const real = await vi.importActual<typeof import('@/api/endpoints/transactions')>('@/api/endpoints/transactions')
    vi.mocked(fetchTransactionPage).mockImplementation(async () => real.parseTransactionPage({ items: [{ id: 1 }], hasNext: false, nextCursor: null }))
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('거래 내역을 불러오지 못했습니다.')
    expect(rows(wrapper)).toHaveLength(0)
  })
})

describe('거래 내역: 커서와 더 보기', () => {
  it('[더 보기]는 같은 조건 + 서버 커서로 이어 받고, 진행 중 중복 요청을 보내지 않는다', async () => {
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx(), tx()], 'c-2')).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    expect(rows(wrapper)).toHaveLength(2)
    const more = button(wrapper, '더 보기')!
    await more.trigger('click')
    await more.trigger('click')
    await flushPromises()
    expect(fetchTransactionPage).toHaveBeenCalledTimes(2)
    expect(listCall(1)[0]).toEqual({ from: '2026-12-01', to: '2026-12-22' })
    expect(listCall(1)[1]).toBe('c-2')
    expect(button(wrapper, '불러오는 중')!.attributes('aria-busy')).toBe('true')
    d.resolve(page([tx({ description: '셋째' })]))
    await flushPromises()
    expect(rows(wrapper)).toHaveLength(3)
    expect(button(wrapper, '더 보기')).toBeUndefined()
  })

  it('같은 id가 다음 페이지에 다시 오면 한 번만 보여 준다', async () => {
    const first = tx({ id: 10 })
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([first], 'c-1')).mockResolvedValueOnce(page([{ ...first }, tx({ id: 11 })]))
    const { wrapper } = await open()
    await click(wrapper, '더 보기')
    expect(rows(wrapper)).toHaveLength(2)
  })

  it('기간·유형·필터를 바꾸면 커서를 버리고 처음부터 조회한다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()], 'c-1'))
    const { wrapper } = await open()
    await click(wrapper, '더 보기')
    expect(listCall(1)[1]).toBe('c-1')
    await click(wrapper, '지난달')
    expect(listCall(2)[1]).toBeNull()
    // 2026-12-22 B4 승인으로 의도된 계약 변경: 수입 탭에서는 지출 유형을 보내지 않으므로, 커서 초기화 확인은 지출 탭으로 한다.
    await click(wrapper, '지출')
    expect(listCall(3)[1]).toBeNull()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.findAll('form.tx-filters select')[0]!.setValue('FIXED')
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(listCall(4)[1]).toBeNull()
    expect(listCall(4)[0]).toEqual({ from: '2026-11-01', to: '2026-11-30', txType: 'EXPENSE', expenseType: 'FIXED' })
  })

  it('다음 페이지 실패는 받은 목록을 유지하고 그 자리에서 다시 시도', async () => {
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx({ description: '첫 줄' })], 'c-1'))
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', traceId: 'm-1' }))
      .mockResolvedValueOnce(page([tx({ description: '둘째 줄' })]))
    const { wrapper } = await open()
    await click(wrapper, '더 보기')
    expect(rows(wrapper)).toHaveLength(1)
    expect(wrapper.text()).toContain('다음 거래 내역을 불러오지 못했습니다.')
    expect(wrapper.text()).toContain('오류 확인 번호: m-1')
    await click(wrapper, '다시 시도')
    expect(listCall(2)[1]).toBe('c-1')
    expect(rows(wrapper).map((r) => r.find('.tx-name__text').text())).toEqual(['첫 줄', '둘째 줄'])
  })

  it('기간을 바꾼 뒤 늦게 온 이전 기간 응답은 버린다', async () => {
    const slow = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockReturnValueOnce(slow.promise).mockResolvedValueOnce(page([tx({ description: '지난달 거래' })]))
    const { wrapper } = await open()
    await click(wrapper, '지난달')
    slow.resolve(page([tx({ description: '이번 달 늦은 응답' })]))
    await flushPromises()
    expect(wrapper.text()).toContain('지난달 거래')
    expect(wrapper.text()).not.toContain('이번 달 늦은 응답')
  })

  it('늦게 온 [더 보기] 응답은 조건이 바뀐 뒤 붙이지 않는다', async () => {
    const more = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()], 'c-1'))
      .mockReturnValueOnce(more.promise)
      .mockResolvedValueOnce(page([tx({ description: '수입 거래' })]))
    const { wrapper } = await open()
    await button(wrapper, '더 보기')!.trigger('click')
    await click(wrapper, '수입')
    more.resolve(page([tx({ description: '이전 조건 다음 페이지' })]))
    await flushPromises()
    expect(rows(wrapper).map((r) => r.find('.tx-name__text').text())).toEqual(['수입 거래'])
  })
})

describe('거래 내역: 계정 격리', () => {
  it('세션 세대가 바뀌면 목록·KPI를 비우고, 늦게 온 이전 계정 응답은 버린다', async () => {
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    advanceEpoch()
    d.resolve(page([tx({ description: '이전 계정 거래' })]))
    await flushPromises()
    expect(wrapper.text()).not.toContain('이전 계정 거래')
    expect(wrapper.find('.tx-metric').exists()).toBe(false)
  })

  it('불러온 뒤 세션이 끝나면 거래와 합계가 사라지고, 이전 계정의 S1은 직접 선택 KPI에 쓰지 않는다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx({ description: '보이던 거래' })]))
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('보이던 거래')
    advanceEpoch()
    await flushPromises()
    expect(wrapper.text()).not.toContain('보이던 거래')
    expect(wrapper.text()).not.toContain('1,250,000원')
    // 새 세션에서 같은 기간을 직접 선택해도 이전 S1을 쓰지 않는다.
    await click(wrapper, '직접 선택')
    const [from, to] = wrapper.findAll('input[type="date"]')
    await from!.setValue('2026-12-01')
    await to!.setValue('2026-12-22')
    await wrapper.find('form.tx-custom').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.tx-metric').exists()).toBe(false)
    expect(wrapper.text()).toContain('합계를 확인하려면 기본 제공 기간을 선택해 주세요.')
  })
})

describe('거래 내역: 이번 단계 범위', () => {
  // 2026-12-22 P7-5B 착수(의도된 계약 변경): [거래 등록]이 생겼다. CSV 업로드(P7-5C)는 여전히 없고, 수정·삭제는 목록이 아니라 상세 대화상자 안에만 둔다.
  it('목록 화면에는 [거래 등록] 1개만 두고 CSV 업로드·수정·삭제 버튼은 두지 않는다(P7-5B, CSV는 P7-5C)', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx({ editable: true, source: 'MANUAL' })]))
    const { wrapper } = await open()
    const labels = wrapper.findAll('button').map((b) => b.text())
    expect(labels.filter((l) => l.includes('거래 등록'))).toEqual(['＋ 거래 등록'])
    for (const t of ['CSV 업로드', '수정', '삭제']) expect(labels.some((l) => l.includes(t))).toBe(false)
  })

  // 2026-12-23 P7-5C: CSV 업로드는 목록 화면의 동작(버튼)이 아니라 별도 화면으로 가는 링크다. 위 테스트의 단언은 그대로 유지한다.
  it('[CSV 업로드]는 업로드 화면으로 가는 링크이고 [거래 등록] 앞에 둔다(P7-5C)', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    const link = wrapper.get('a[href="/transactions/import"]')
    expect(link.text()).toBe('CSV 업로드')
    expect(link.element.nextElementSibling?.textContent?.trim()).toBe('＋ 거래 등록')
  })
})

// ── 2026-12-22 P7-5A 보완(사용자 승인 A1~A5·B1~B7·D1·D5) 회귀 테스트 ──
const statusUnavailable = (traceId = 't-su') =>
  new ApiError({
    kind: 'http',
    status: 503,
    code: 'SERVICE_STATUS_UNAVAILABLE',
    serverMessage: '서비스 상태를 확인할 수 없어 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.',
    retryAfterSeconds: 30,
    traceId,
  })
const totalCalls = () => vi.mocked(fetchTransactionPage).mock.calls.length + vi.mocked(fetchSpendingSummary).mock.calls.length

describe('거래 내역 보완: 대기 중 요청 제한(A2·A3·D5)', () => {
  it('503 SERVICE_STATUS_UNAVAILABLE 대기 중에는 요청 조작만 막고 0건, 필터 초안 입력은 된다, 끝나도 자동 요청 0건', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchTransactionPage).mockRejectedValue(statusUnavailable())
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('서비스 상태를 확인할 수 없어 요청을 처리하지 못했습니다.')
    const before = totalCalls()
    for (const label of ['지난달', '3개월', '6개월', '직접 선택', '수입', '지출', '다시 시도']) {
      expect(button(wrapper, label)!.attributes('disabled')).toBeDefined()
      await button(wrapper, label)!.trigger('click')
    }
    await flushPromises()
    expect(totalCalls()).toBe(before)
    // 요청과 무관한 조작(필터 패널 열기·초안 입력)은 막지 않는다. 적용은 막는다.
    await wrapper.find('.tx-filter-toggle').trigger('click')
    const etype = wrapper.findAll('form.tx-filters select')[0]!
    expect(etype.attributes('disabled')).toBeUndefined()
    await etype.setValue('FIXED')
    expect((etype.element as HTMLSelectElement).value).toBe('FIXED')
    expect(button(wrapper, '필터 적용')!.attributes('disabled')).toBeDefined()
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(totalCalls()).toBe(before)
    // 대기 종료: 자동 요청 없음, 조작은 다시 가능.
    await vi.advanceTimersByTimeAsync(31_000)
    await flushPromises()
    expect(totalCalls()).toBe(before)
    expect(button(wrapper, '다시 시도')!.attributes('disabled')).toBeUndefined()
    expect(button(wrapper, '지난달')!.attributes('disabled')).toBeUndefined()
  })

  it('대기 뒤 현재 요청이 대기 아닌 실패로 끝나면 대기 상태를 푼다(A3)', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchSpendingSummary)
      .mockRejectedValueOnce(statusUnavailable())
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't-500' }))
    const { wrapper } = await open()
    expect(button(wrapper, '다시 시도')!.attributes('disabled')).toBeDefined()
    await vi.advanceTimersByTimeAsync(31_000)
    await click(wrapper, '다시 시도')
    expect(wrapper.find('.tx-kpi').text()).toContain('조회 기간의 합계를 불러오지 못했습니다.')
    expect(wrapper.find('.retry-notice').exists()).toBe(false)
    expect(button(wrapper, '다시 시도')!.attributes('disabled')).toBeUndefined()
    expect(button(wrapper, '3개월')!.attributes('disabled')).toBeUndefined()
  })

  it('이전 요청의 늦은 대기 응답은 버려 현재 화면을 대기 상태로 만들지 않는다', async () => {
    const first = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockReturnValueOnce(first.promise).mockResolvedValue(page([tx({ description: '지난달 거래' })]))
    const { wrapper } = await open()
    await click(wrapper, '지난달')
    expect(wrapper.text()).toContain('지난달 거래')
    first.reject(statusUnavailable())
    await flushPromises()
    expect(wrapper.find('.retry-notice').exists()).toBe(false)
    expect(button(wrapper, '3개월')!.attributes('disabled')).toBeUndefined()
    expect(wrapper.text()).toContain('지난달 거래')
  })

  it('다음 페이지 대기 중에는 [다시 시도]·기간 변경이 막히고, 끝나도 자동 요청하지 않는다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()], 'c1'))
      .mockRejectedValueOnce(statusUnavailable())
    const { wrapper } = await open()
    await click(wrapper, '더 보기')
    const before = totalCalls()
    expect(button(wrapper, '다시 시도')!.attributes('disabled')).toBeDefined()
    expect(button(wrapper, '6개월')!.attributes('disabled')).toBeDefined()
    await vi.advanceTimersByTimeAsync(31_000)
    await flushPromises()
    expect(totalCalls()).toBe(before)
    expect(button(wrapper, '다시 시도')!.attributes('disabled')).toBeUndefined()
  })
})

describe('거래 내역 보완: 합계·목록 실패 분리(A4·A5·B5)', () => {
  it('합계를 받은 뒤 목록이 대기로 실패해도 같은 기간 KPI는 보이고, 안내는 목록 카드에만 있다', async () => {
    vi.mocked(fetchSpendingSummary).mockResolvedValue(summary('THIS_MONTH', { incomeTotal: 3_000_000, totalSpent: 1_000_000, netAmount: 2_000_000 }))
    vi.mocked(fetchTransactionPage).mockRejectedValue(statusUnavailable())
    const { wrapper } = await open()
    const kpiArea = wrapper.find('.tx-kpi')
    expect(kpiArea.find('.tx-metric').exists()).toBe(true)
    expect(kpiArea.text()).toContain('3,000,000원')
    expect(kpiArea.text()).toContain('+2,000,000원')
    expect(kpiArea.find('.retry-notice').exists()).toBe(false)
    expect(wrapper.find('.tx-list .retry-notice').exists()).toBe(true)
    expect(wrapper.findAll('.retry-notice')).toHaveLength(1)
    expect(wrapper.text()).toContain('2026.12.01 ~ 2026.12.22')
  })

  it('합계를 받은 뒤 목록 500: KPI 유지, 목록 실패 문장·오류 확인 번호·[다시 시도]가 각각 하나, 다시 시도는 목록만', async () => {
    vi.mocked(fetchTransactionPage)
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't-l' }))
      .mockResolvedValueOnce(page([tx({ description: '복구' })]))
    const { wrapper } = await open()
    expect(wrapper.find('.tx-metric').exists()).toBe(true)
    expect(wrapper.find('.tx-list').text()).toContain('거래 내역을 불러오지 못했습니다.')
    expect(wrapper.text()).not.toContain('조회 기간의 합계를 불러오지 못했습니다.')
    expect(wrapper.text().match(/오류 확인 번호/g)).toHaveLength(1)
    expect(wrapper.findAll('button').filter((b) => b.text().trim() === '다시 시도')).toHaveLength(1)
    await click(wrapper, '다시 시도')
    expect(fetchSpendingSummary).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('복구')
  })

  it('합계 점검 503은 P7-4와 같이 서버 문구 + 점검 안내 링크, 오류 확인 번호 없음', async () => {
    vi.mocked(fetchSpendingSummary).mockRejectedValue(
      new ApiError({ kind: 'http', status: 503, code: 'SERVICE_MAINTENANCE', serverMessage: '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', retryAfterSeconds: 600, traceId: 't-m' }),
    )
    const { wrapper } = await open()
    const kpiArea = wrapper.find('.tx-kpi')
    expect(kpiArea.text()).toContain('조회 기간의 합계를 불러오지 못했습니다.')
    expect(kpiArea.text()).toContain('서비스 점검 중입니다.')
    expect(kpiArea.find('a[href="/maintenance"]').text()).toBe('점검 안내 보기')
    expect(wrapper.text()).not.toContain('오류 확인 번호')
    expect(fetchTransactionPage).not.toHaveBeenCalled()
  })

  it('목록 점검 503도 점검 안내 링크, 오류 확인 번호 없음', async () => {
    vi.mocked(fetchTransactionPage).mockRejectedValue(
      new ApiError({ kind: 'http', status: 503, code: 'SERVICE_MAINTENANCE', serverMessage: '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.', traceId: 't-m' }),
    )
    const { wrapper } = await open()
    expect(wrapper.find('.tx-list a[href="/maintenance"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('오류 확인 번호')
    expect(wrapper.find('.tx-metric').exists()).toBe(true)
  })
})

describe('거래 내역 보완: 건수 표시(B2)', () => {
  it('다음 페이지가 있으면 "N건 불러옴 · 더 있음", 마지막까지 정상으로 받으면 "전체 N건"', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx(), tx()], 'c1')).mockResolvedValueOnce(page([tx()]))
    const { wrapper } = await open()
    expect(wrapper.find('.tx-list__count').text()).toBe('2건 불러옴 · 더 있음')
    expect(wrapper.text()).not.toContain('전체 2건')
    await click(wrapper, '더 보기')
    expect(wrapper.find('.tx-list__count').text()).toBe('전체 3건')
  })

  it('첫 페이지가 곧 마지막이면 "전체 N건"', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    expect(wrapper.find('.tx-list__count').text()).toBe('전체 1건')
  })

  it('다음 페이지 실패 중에는 전체 건수로 단정하지 않는다', async () => {
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()], 'c1'))
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't-m' }))
    const { wrapper } = await open()
    await click(wrapper, '더 보기')
    expect(wrapper.find('.tx-list__count').text()).toBe('1건 불러옴 · 더 있음')
  })

  it('중복 응답을 걸러 낸 적이 있으면 마지막 페이지라도 "N건 불러옴"(전체로 단정하지 않음)', async () => {
    const a = tx()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([a], 'c1')).mockResolvedValueOnce(page([a, tx()]))
    const { wrapper } = await open()
    await click(wrapper, '더 보기')
    expect(rows(wrapper)).toHaveLength(2)
    expect(wrapper.find('.tx-list__count').text()).toBe('2건 불러옴')
  })

  it('필터를 바꾸면 건수도 새 조회 기준으로 처음부터', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx(), tx()], 'c1')).mockResolvedValueOnce(page([tx()]))
    const { wrapper } = await open()
    await click(wrapper, '지출')
    expect(wrapper.find('.tx-list__count').text()).toBe('전체 1건')
  })
})

describe('거래 내역 보완: 지출 유형 필터(B4)', () => {
  it('이름은 "지출 유형", 수입 탭에서는 비활성·이유 안내, 적용돼 있던 조건은 요청에서 빠진다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    const label = wrapper.find(`form.tx-filters label`)
    expect(label.text()).toBe('지출 유형')
    await wrapper.findAll('form.tx-filters select')[0]!.setValue('FIXED')
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(listCall(1)[0]).toMatchObject({ expenseType: 'FIXED' })
    expect(wrapper.find('.tx-filter-toggle__count').text()).toBe('1')
    await click(wrapper, '수입')
    expect(listCall(2)[0]).toEqual({ from: '2026-12-01', to: '2026-12-22', txType: 'INCOME' })
    const etype = wrapper.findAll('form.tx-filters select')[0]!
    expect(etype.attributes('disabled')).toBeDefined()
    expect((etype.element as HTMLSelectElement).value).toBe('')
    const helpId = etype.attributes('aria-describedby')!
    expect(wrapper.find(`#${helpId}`).text()).toBe('수입 거래에는 지출 유형이 없어 선택할 수 없습니다.')
    expect(wrapper.find('.tx-filter-toggle__count').exists()).toBe(false)
    await click(wrapper, '지출')
    expect(etype.attributes('disabled')).toBeUndefined()
    expect(listCall(3)[0]).toEqual({ from: '2026-12-01', to: '2026-12-22', txType: 'EXPENSE' })
  })
})

describe('거래 내역 보완: 모바일 필터 패널(B7)', () => {
  function narrow(matches: boolean) {
    Object.defineProperty(window, 'matchMedia', {
      configurable: true,
      writable: true,
      value: (q: string) => ({ matches, media: q, addEventListener() {}, removeEventListener() {} }),
    })
  }
  afterEach(() => {
    delete (window as { matchMedia?: unknown }).matchMedia
  })

  // 2026-12-22 사용자 승인 보완: 첫 작성본은 즉시 응답이라 접기·포커스 이동이 끝난 뒤에 blur()를 불러 실패했다(진단 기록 stop-b7-focus/diag-result.txt).
  // 실제 브라우저 순서(요청 → [필터 적용] 비활성으로 포커스가 body로 빠짐 → 응답)를 지연 응답으로 재현한다. 시간 지연은 쓰지 않는다.
  it('모바일에서 적용이 성공하면 패널을 접고, 적용 중 포커스가 빠졌어도 [필터] 버튼으로 포커스를 돌린다', async () => {
    narrow(true)
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    const toggle = wrapper.find('.tx-filter-toggle')
    await toggle.trigger('click')
    await wrapper.findAll('form.tx-filters select')[2]!.setValue('true')
    ;(wrapper.find('form.tx-filters button[type="submit"]').element as HTMLButtonElement).focus()
    // 2026-12-22 사용자 승인 테스트 보완(2차 중단 진단: jsdom은 이미 비활성인 버튼의 blur()를 무시한다).
    // 요청 → 포커스 유실 → 응답 순서: 제출(요청은 동기로 나감) 직후, 다시 그려져 버튼이 비활성이 되기 전에 포커스를 뺀다.
    const submitted = wrapper.find('form.tx-filters').trigger('submit')
    expect(fetchTransactionPage).toHaveBeenCalledTimes(2)
    ;(document.activeElement as HTMLElement).blur()
    expect(document.activeElement).toBe(document.body)
    await submitted
    // 응답 전: 패널은 그대로, [필터 적용]은 비활성, 포커스는 body.
    expect(toggle.attributes('aria-expanded')).toBe('true')
    expect(wrapper.find('form.tx-filters button[type="submit"]').attributes('disabled')).toBeDefined()
    expect(document.activeElement).toBe(document.body)
    d.resolve(page([tx()]))
    await flushPromises()
    expect(toggle.attributes('aria-expanded')).toBe('false')
    expect((wrapper.find('form.tx-filters').element as HTMLElement).style.display).toBe('none')
    expect(document.activeElement).toBe(toggle.element)
  })

  it('모바일에서 적용이 실패하면 패널과 입력값을 그대로 둔다', async () => {
    narrow(true)
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()]))
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't' }))
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.find('form.tx-filters input[type="search"]').setValue('동네')
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.tx-filter-toggle').attributes('aria-expanded')).toBe('true')
    expect((wrapper.find('form.tx-filters input[type="search"]').element as HTMLInputElement).value).toBe('동네')
  })

  it('응답을 기다리는 동안 사용자가 다른 곳으로 포커스를 옮겼으면 [필터] 버튼으로 가져오지 않는다', async () => {
    narrow(true)
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.findAll('form.tx-filters select')[2]!.setValue('true')
    ;(wrapper.find('form.tx-filters button[type="submit"]').element as HTMLButtonElement).focus()
    await wrapper.find('form.tx-filters').trigger('submit')
    const elsewhere = button(wrapper, '지난달')!.element as HTMLButtonElement
    elsewhere.focus()
    d.resolve(page([tx()]))
    await flushPromises()
    expect(wrapper.find('.tx-filter-toggle').attributes('aria-expanded')).toBe('false')
    expect(document.activeElement).toBe(elsewhere)
  })

  it('PC에서는 적용해도 패널을 접지 않는다', async () => {
    narrow(false)
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.findAll('form.tx-filters select')[2]!.setValue('true')
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(wrapper.find('.tx-filter-toggle').attributes('aria-expanded')).toBe('true')
  })
})

describe('거래 내역 보완: 분석 대기 안내(D1)', () => {
  const NOTE = '분석이 끝나면 지출 유형과 이상 지출 표시가 바뀔 수 있습니다.'

  it('analysisPending이고 지출 거래가 보이면 목록 카드에만 안내, KPI에는 없음', async () => {
    vi.mocked(fetchSpendingSummary).mockResolvedValue(summary('THIS_MONTH', { analysisPending: true }))
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    expect(wrapper.find('.tx-list').text()).toContain(NOTE)
    expect(wrapper.find('.tx-kpi').text()).not.toContain('분석')
    expect(fetchSpendingSummary).toHaveBeenCalledTimes(1)
  })

  it('수입 거래만 보이고 분석 관련 필터가 없으면 안내하지 않는다', async () => {
    vi.mocked(fetchSpendingSummary).mockResolvedValue(summary('THIS_MONTH', { analysisPending: true }))
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx({ txType: 'INCOME', category: 'Paycheck', expenseType: null })]))
    const { wrapper } = await open()
    await click(wrapper, '수입')
    expect(wrapper.text()).not.toContain(NOTE)
  })

  it('이상 지출 필터 결과가 비어 있어도 분석 대기면 안내한다(결과가 바뀔 수 있음)', async () => {
    vi.mocked(fetchSpendingSummary).mockResolvedValue(summary('THIS_MONTH', { analysisPending: true }))
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockResolvedValueOnce(page([]))
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.findAll('form.tx-filters select')[2]!.setValue('true')
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain(NOTE)
  })

  it('analysisPending=false면 안내하지 않는다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    expect(wrapper.text()).not.toContain(NOTE)
  })
})

describe('거래 내역 보완: KPI 금액 표시(A1·B1)', () => {
  it('세 값은 같은 클래스(같은 크기·굵기), 16자리·음수·0도 생략 없이 원래 문자열 그대로', async () => {
    vi.mocked(fetchSpendingSummary).mockResolvedValue(
      summary('THIS_MONTH', { incomeTotal: 0, totalSpent: Number.MAX_SAFE_INTEGER, netAmount: -Number.MAX_SAFE_INTEGER }),
    )
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    const values = wrapper.findAll('.tx-metric__value')
    expect(values.map((v) => v.text())).toEqual(['0원', '9,007,199,254,740,991원', '−9,007,199,254,740,991원'])
    expect(new Set(values.map((v) => v.classes().join(' '))).size).toBe(1)
    // 줄바꿈 자리는 쉼표 뒤(<wbr>)뿐이고, 마지막 숫자 묶음과 "원"은 한 조각이다.
    const segs = values[2]!.findAll('.kpi-amount__seg').map((s) => s.text())
    expect(segs.join('')).toBe('−9,007,199,254,740,991원')
    expect(segs[segs.length - 1]).toBe('740,991원')
    expect(values[2]!.findAll('wbr')).toHaveLength(segs.length - 1)
    expect(values[2]!.find('.kpi-amount--expense').exists()).toBe(true)
  })
})

describe('거래 내역 보완: 포커스가 잘못 옮겨지지 않음(B7 추가)', () => {
  function narrow() {
    Object.defineProperty(window, 'matchMedia', { configurable: true, writable: true, value: (q: string) => ({ matches: true, media: q }) })
  }
  afterEach(() => {
    delete (window as { matchMedia?: unknown }).matchMedia
  })

  it('적용 응답 전에 다른 기간을 고르면 늦은 응답은 버려져 패널·포커스를 건드리지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()]))
      .mockReturnValueOnce(d.promise)
      .mockResolvedValue(page([tx({ description: '지난달 거래' })]))
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.findAll('form.tx-filters select')[2]!.setValue('true')
    ;(wrapper.find('form.tx-filters button[type="submit"]').element as HTMLButtonElement).focus()
    await wrapper.find('form.tx-filters').trigger('submit')
    const pill = button(wrapper, '지난달')!
    ;(pill.element as HTMLButtonElement).focus()
    await click(wrapper, '지난달')
    d.resolve(page([tx({ description: '늦은 응답' })]))
    await flushPromises()
    expect(wrapper.text()).not.toContain('늦은 응답')
    expect(wrapper.find('.tx-filter-toggle').attributes('aria-expanded')).toBe('true')
    expect(document.activeElement).toBe(pill.element)
  })

  it('적용 응답 전에 세션이 끝나면 늦은 응답으로 포커스를 옮기지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.findAll('form.tx-filters select')[2]!.setValue('true')
    ;(wrapper.find('form.tx-filters button[type="submit"]').element as HTMLButtonElement).focus()
    // 2026-12-22 사용자 승인 테스트 보완: 버튼이 비활성이 되기 전에 포커스를 뺀다(요청 → 포커스 유실 → 세션 종료 → 늦은 응답).
    const submitted = wrapper.find('form.tx-filters').trigger('submit')
    expect(fetchTransactionPage).toHaveBeenCalledTimes(2)
    ;(document.activeElement as HTMLElement).blur()
    expect(document.activeElement).toBe(document.body)
    await submitted
    advanceEpoch()
    await flushPromises()
    d.resolve(page([tx({ description: '이전 계정 거래' })]))
    await flushPromises()
    expect(wrapper.text()).not.toContain('이전 계정 거래')
    expect(document.activeElement).toBe(document.body)
  })

  it('적용 응답 전에 화면을 떠나면 늦은 응답으로 포커스를 옮기지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper, router } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.findAll('form.tx-filters select')[2]!.setValue('true')
    ;(wrapper.find('form.tx-filters button[type="submit"]').element as HTMLButtonElement).focus()
    await wrapper.find('form.tx-filters').trigger('submit')
    ;(document.activeElement as HTMLElement).blur()
    await router.push('/home')
    await flushPromises()
    d.resolve(page([tx()]))
    await flushPromises()
    expect(wrapper.find('.tx-filter-toggle').exists()).toBe(false)
    expect(document.activeElement).toBe(document.body)
  })
})

describe('거래 내역 보완: 화면 낭독기 상태 영역(N1)', () => {
  const status = (w: VueWrapper) => w.find('.tx-list [role="status"]').text()

  it('새 조회가 실패하면 이전 성공 건수가 남지 않고, 오류는 alert 하나로만 읽힌다', async () => {
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx(), tx()]))
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't' }))
    const { wrapper } = await open()
    expect(status(wrapper)).toBe('전체 2건')
    await click(wrapper, '지출')
    expect(status(wrapper)).toBe('')
    expect(wrapper.findAll('.tx-list [role="alert"]')).toHaveLength(1)
  })

  it('새 조회가 대기(503)로 실패해도 이전 건수가 남지 않는다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockRejectedValueOnce(statusUnavailable())
    const { wrapper } = await open()
    expect(status(wrapper)).toBe('전체 1건')
    await click(wrapper, '수입')
    expect(status(wrapper)).toBe('')
  })

  it('조회 중에는 비어 있고, 성공하면 최신 결과의 건수만 넣는다', async () => {
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx(), tx(), tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    expect(status(wrapper)).toBe('전체 3건')
    await click(wrapper, '지출')
    expect(status(wrapper)).toBe('')
    d.resolve(page([tx()], 'c1'))
    await flushPromises()
    expect(status(wrapper)).toBe('1건 불러옴 · 더 있음')
  })

  it('합계(S1) 실패로 목록을 부르지 못하면 비어 있다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    expect(status(wrapper)).toBe('전체 1건')
    vi.mocked(fetchSpendingSummary).mockRejectedValueOnce(
      new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't' }),
    )
    await click(wrapper, '지난달')
    expect(status(wrapper)).toBe('')
  })

  it('다음 페이지 실패 때는 이미 불러온 목록의 건수를 유지한다', async () => {
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx(), tx()], 'c1'))
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't' }))
    const { wrapper } = await open()
    await click(wrapper, '더 보기')
    expect(rows(wrapper)).toHaveLength(2)
    expect(status(wrapper)).toBe('2건 불러옴 · 더 있음')
    expect(wrapper.find('.tx-more [role="alert"]').exists()).toBe(true)
  })

  it('직접 선택으로 바꾸면(아직 조회 전) 이전 건수를 비운다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    expect(status(wrapper)).toBe('전체 1건')
    await click(wrapper, '직접 선택')
    expect(status(wrapper)).toBe('')
  })
})

// ── 2026-12-22 사용자 승인 보완: 모바일 필터 적용 실패 시 포커스 복귀(B7 실패) ──
describe('거래 내역 보완: 모바일 필터 적용 실패 포커스(B7 실패)', () => {
  function narrow(matches = true) {
    Object.defineProperty(window, 'matchMedia', { configurable: true, writable: true, value: (q: string) => ({ matches, media: q }) })
  }
  afterEach(() => {
    delete (window as { matchMedia?: unknown }).matchMedia
  })
  const serverError = () => new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't-f' })
  const tooMany = () =>
    new ApiError({ kind: 'http', status: 429, code: 'TOO_MANY_REQUESTS', serverMessage: '요청이 많습니다.', retryAfterSeconds: 30 })

  /** 패널을 열고 검색어를 넣은 뒤 [필터 적용]에서 제출한다. 요청이 나간 직후·버튼이 비활성이 되기 전에 포커스를 뺀다(실제 브라우저 순서). */
  async function applyWithFocusLoss(wrapper: VueWrapper) {
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.find('form.tx-filters input[type="search"]').setValue('동네')
    ;(wrapper.find('form.tx-filters button[type="submit"]').element as HTMLButtonElement).focus()
    const submitted = wrapper.find('form.tx-filters').trigger('submit')
    expect(fetchTransactionPage).toHaveBeenCalledTimes(2)
    ;(document.activeElement as HTMLElement).blur()
    expect(document.activeElement).toBe(document.body)
    await submitted
  }

  it('실패하고 포커스가 body로 빠졌으면 사용할 수 있는 [다시 시도]로 옮기고, 패널·입력값은 유지한다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await applyWithFocusLoss(wrapper)
    d.reject(serverError())
    await flushPromises()
    const retryBtn = wrapper.find('.tx-list__failure button')
    expect(retryBtn.text()).toBe('다시 시도')
    expect(retryBtn.attributes('disabled')).toBeUndefined()
    expect(document.activeElement).toBe(retryBtn.element)
    expect(wrapper.find('.tx-filter-toggle').attributes('aria-expanded')).toBe('true')
    expect((wrapper.find('form.tx-filters input[type="search"]').element as HTMLInputElement).value).toBe('동네')
  })

  it('대기(429)로 [다시 시도]가 비활성이면 실패 안내 영역으로 옮기고, 비활성된 [필터 적용]으로는 옮기지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await applyWithFocusLoss(wrapper)
    d.reject(tooMany())
    await flushPromises()
    const box = wrapper.find('.tx-list__failure')
    expect(box.find('button').attributes('disabled')).toBeDefined()
    expect(document.activeElement).toBe(box.element)
    expect(box.attributes('tabindex')).toBe('-1')
    expect(box.attributes('aria-labelledby')).toBe('tx-list-title')
    expect(document.activeElement).not.toBe(wrapper.find('form.tx-filters button[type="submit"]').element)
    expect(wrapper.find('.tx-filter-toggle').attributes('aria-expanded')).toBe('true')
  })

  it('실패 안내는 경고 영역 하나로만 읽히고, 포커스 대상(버튼·영역)에는 경고 역할을 겹쳐 두지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await applyWithFocusLoss(wrapper)
    d.reject(serverError())
    await flushPromises()
    const box = wrapper.find('.tx-list__failure')
    expect(box.findAll('[role="alert"]')).toHaveLength(1)
    expect(box.attributes('role')).toBe('group')
    expect(box.find('button').attributes('role')).toBeUndefined()
    expect(wrapper.find('.tx-list [role="status"]').text()).toBe('')
  })

  it('응답을 기다리는 동안 사용자가 다른 곳으로 옮겼으면 실패해도 그대로 둔다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await applyWithFocusLoss(wrapper)
    const elsewhere = button(wrapper, '지출')!.element as HTMLButtonElement
    elsewhere.focus()
    d.reject(serverError())
    await flushPromises()
    expect(document.activeElement).toBe(elsewhere)
  })

  it('적용할 때 포커스가 패널 밖이었으면 실패해도 옮기지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    await wrapper.find('form.tx-filters input[type="search"]').setValue('동네')
    ;(document.activeElement as HTMLElement | null)?.blur()
    await wrapper.find('form.tx-filters').trigger('submit')
    d.reject(serverError())
    await flushPromises()
    expect(document.activeElement).toBe(document.body)
  })

  // 2026-12-23 A1 승인: PC도 [필터 적용]에서 적용하면 포커스를 옮긴다(아래 A1 묶음). 여기는 요청 중 포커스가 빠진 경우이며 단언은 그대로다.
  it('PC에서는 요청 중 포커스가 다른 곳(body)으로 빠졌으면 실패해도 옮기지 않는다', async () => {
    narrow(false)
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await applyWithFocusLoss(wrapper)
    d.reject(serverError())
    await flushPromises()
    expect(document.activeElement).toBe(document.body)
  })

  it('실패 응답 전에 다른 기간을 고르면 늦은 실패는 버려져 포커스를 옮기지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()]))
      .mockReturnValueOnce(d.promise)
      .mockResolvedValue(page([tx({ description: '지난달 거래' })]))
    const { wrapper } = await open()
    await applyWithFocusLoss(wrapper)
    await click(wrapper, '지난달')
    ;(document.activeElement as HTMLElement | null)?.blur()
    d.reject(serverError())
    await flushPromises()
    expect(wrapper.find('.tx-list__failure').exists()).toBe(false)
    expect(document.activeElement).toBe(document.body)
  })

  it('실패 응답 전에 세션(계정)이 바뀌면 포커스를 옮기지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await applyWithFocusLoss(wrapper)
    advanceEpoch()
    await flushPromises()
    d.reject(serverError())
    await flushPromises()
    expect(wrapper.find('.tx-list__failure').exists()).toBe(false)
    expect(document.activeElement).toBe(document.body)
  })

  it('실패 응답 전에 화면을 떠나면 포커스를 옮기지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockResolvedValueOnce(page([tx()])).mockReturnValueOnce(d.promise)
    const { wrapper, router } = await open()
    await applyWithFocusLoss(wrapper)
    await router.push('/home')
    await flushPromises()
    d.reject(serverError())
    await flushPromises()
    expect(wrapper.find('.tx-filter-toggle').exists()).toBe(false)
    expect(document.activeElement).toBe(document.body)
  })

  it('실패 뒤 [다시 시도]는 요청 1건이고 성공하면 목록을 보여 주며, 적용 성공과 달리 패널을 접지 않는다', async () => {
    narrow()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()]))
      .mockReturnValueOnce(d.promise)
      .mockResolvedValueOnce(page([tx({ description: '동네 마트 재시도' })]))
    const { wrapper } = await open()
    await applyWithFocusLoss(wrapper)
    d.reject(serverError())
    await flushPromises()
    expect(document.activeElement).toBe(wrapper.find('.tx-list__failure button').element)
    await wrapper.find('.tx-list__failure button').trigger('click')
    await flushPromises()
    expect(fetchTransactionPage).toHaveBeenCalledTimes(3)
    expect(listCall(2)[0]).toMatchObject({ q: '동네' })
    expect(wrapper.text()).toContain('동네 마트 재시도')
    expect(wrapper.find('.tx-filter-toggle').attributes('aria-expanded')).toBe('true')
  })
})

// ── 2026-12-23 사용자 별도 승인 보완 A1: 요청 때문에 누른 버튼이 사라지거나 비활성이 될 때 키보드 위치 유지 ──
describe('거래 내역 보완: 다시 시도·더 보기·필터·기간의 포커스(A1)', () => {
  const serverError = () => new ApiError({ kind: 'http', status: 500, code: 'INTERNAL_ERROR', serverMessage: '서버 오류', traceId: 't-a1' })
  const tooMany = () =>
    new ApiError({ kind: 'http', status: 429, code: 'TOO_MANY_REQUESTS', serverMessage: '요청이 많습니다.', retryAfterSeconds: 30 })
  const focused = () => document.activeElement as HTMLElement
  /** 실제 조작처럼 버튼에 포커스를 둔 뒤 누른다. */
  async function pressFocused(w: VueWrapper, text: string) {
    const el = button(w, text)!.element as HTMLButtonElement
    el.focus()
    expect(document.activeElement).toBe(el)
    el.click()
    await flushPromises()
  }

  it('목록 [다시 시도]: 요청 중과 성공 뒤에는 목록 제목, 다시 실패하면 새 [다시 시도]', async () => {
    const again = deferred<CursorPage<TransactionItem>>()
    const last = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockRejectedValueOnce(serverError()).mockReturnValueOnce(again.promise).mockReturnValueOnce(last.promise)
    const { wrapper } = await open()
    const title = wrapper.find('#tx-list-title').element
    await pressFocused(wrapper, '다시 시도')
    expect(focused()).toBe(title)
    again.reject(serverError())
    await flushPromises()
    expect(focused()).toBe(wrapper.find('.tx-list__failure button').element)
    await pressFocused(wrapper, '다시 시도')
    expect(focused()).toBe(title)
    last.resolve(page([tx()]))
    await flushPromises()
    expect(focused()).toBe(title)
  })

  it('목록 [다시 시도]가 429면 안내 영역, 대기가 끝나도 포커스를 스스로 옮기지 않는다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchTransactionPage).mockRejectedValueOnce(serverError()).mockRejectedValueOnce(tooMany())
    const { wrapper } = await open()
    await pressFocused(wrapper, '다시 시도')
    const box = wrapper.find('.tx-list__failure').element
    expect(focused()).toBe(box)
    await vi.advanceTimersByTimeAsync(31_000)
    expect(button(wrapper, '다시 시도')!.attributes('disabled')).toBeUndefined()
    expect(focused()).toBe(box)
  })

  it('합계 [다시 시도]: 요청 중과 성공 뒤에는 선택한 기간, 실패하면 새 [다시 시도], 429면 합계 안내 영역', async () => {
    const ok = deferred<SpendingSummary>()
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    vi.mocked(fetchSpendingSummary)
      .mockRejectedValueOnce(serverError())
      .mockRejectedValueOnce(serverError())
      .mockReturnValueOnce(ok.promise)
      .mockRejectedValueOnce(serverError())
      .mockRejectedValueOnce(tooMany())
    const { wrapper } = await open()
    await pressFocused(wrapper, '다시 시도')
    expect(focused()).toBe(wrapper.find('.tx-kpi__state button').element)
    await pressFocused(wrapper, '다시 시도')
    const month = button(wrapper, '이번 달')!.element
    expect(focused()).toBe(month)
    ok.resolve(summary('THIS_MONTH'))
    await flushPromises()
    expect(focused()).toBe(month)
    // 기간을 바꾼 요청의 500은 누른 기간 버튼을 그대로 쓸 수 있으므로 옮기지 않는다.
    await pressFocused(wrapper, '지난달')
    expect(focused()).toBe(button(wrapper, '지난달')!.element)
    await pressFocused(wrapper, '다시 시도')
    expect(focused()).toBe(wrapper.find('.tx-kpi__state').element)
    expect(focused().getAttribute('aria-label')).toBe('기간 합계')
  })

  it('요청 중에 사용자가 옮긴 포커스는 성공·실패 모두 가져오지 않는다', async () => {
    const first = deferred<CursorPage<TransactionItem>>()
    const second = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockRejectedValueOnce(serverError()).mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
    const { wrapper } = await open()
    const elsewhere = wrapper.find('.tx-filter-toggle').element as HTMLButtonElement
    await pressFocused(wrapper, '다시 시도')
    elsewhere.focus()
    first.reject(serverError())
    await flushPromises()
    expect(focused()).toBe(elsewhere)
    await pressFocused(wrapper, '다시 시도')
    elsewhere.focus()
    second.resolve(page([tx()]))
    await flushPromises()
    expect(focused()).toBe(elsewhere)
  })

  it('요청 중 계정이 바뀌거나 화면을 떠나면 늦은 실패로 포커스를 옮기지 않는다', async () => {
    const first = deferred<CursorPage<TransactionItem>>()
    const second = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage).mockRejectedValueOnce(serverError()).mockReturnValueOnce(first.promise)
    const a = await open()
    await pressFocused(a.wrapper, '다시 시도')
    const before = focused()
    advanceEpoch()
    await flushPromises()
    first.reject(serverError())
    await flushPromises()
    expect(a.wrapper.find('.tx-list__failure').exists()).toBe(false)
    expect(focused()).toBe(before)
    a.wrapper.unmount()

    vi.mocked(fetchTransactionPage).mockRejectedValueOnce(serverError()).mockReturnValueOnce(second.promise)
    const b = await open()
    await pressFocused(b.wrapper, '다시 시도')
    await b.router.push('/home')
    await flushPromises()
    second.reject(serverError())
    await flushPromises()
    expect(focused()).toBe(document.body)
  })

  it('[더 보기]: 요청 중·실패·재시도·다음 쪽이 더 있을 때 같은 버튼에 남고, 마지막 쪽이면 새로 나온 첫 거래', async () => {
    const d = deferred<CursorPage<TransactionItem>>()
    const last = tx({ description: '마지막 쪽 첫 거래' })
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()], 'c1'))
      .mockReturnValueOnce(d.promise)
      .mockResolvedValueOnce(page([tx()], 'c2'))
      .mockResolvedValueOnce(page([last, tx()]))
    const { wrapper } = await open()
    const more = button(wrapper, '더 보기')!.element as HTMLButtonElement
    await pressFocused(wrapper, '더 보기')
    expect(more.disabled).toBe(false)
    expect(more.getAttribute('aria-disabled')).toBe('true')
    expect(focused()).toBe(more)
    more.click()
    expect(fetchTransactionPage).toHaveBeenCalledTimes(2)
    d.reject(serverError())
    await flushPromises()
    expect(more.textContent?.trim()).toBe('다시 시도')
    expect(more.getAttribute('aria-disabled')).toBeNull()
    expect(focused()).toBe(more)
    await pressFocused(wrapper, '다시 시도')
    expect(rows(wrapper)).toHaveLength(2)
    expect(focused()).toBe(more)
    await pressFocused(wrapper, '더 보기')
    expect(more.isConnected).toBe(false)
    expect(focused().id).toBe(`tx-open-${last.id}`)
  })

  it('[더 보기] 실패 안내가 [다시 시도]를 하단 메뉴 밑으로 밀면 안내 영역만 스크롤하고, 스크롤·포커스로 벗어났으면 그대로 둔다', async () => {
    const d: ReturnType<typeof deferred<CursorPage<TransactionItem>>>[] = []
    vi.mocked(fetchTransactionPage).mockImplementation((_q, cursor) => {
      if (!cursor) return Promise.resolve(page([tx()], 'c1'))
      d.push(deferred<CursorPage<TransactionItem>>())
      return d[d.length - 1]!.promise
    })
    const { wrapper } = await open()
    const box = wrapper.find('.tx-more').element as HTMLElement
    const more = button(wrapper, '더 보기')!.element as HTMLButtonElement
    const scroll = vi.fn<() => void>()
    box.scrollIntoView = scroll
    const at = (el: HTMLElement, top: number, bottom: number) => {
      el.getBoundingClientRect = () => ({ top, bottom, left: 0, right: 100, width: 100, height: bottom - top, x: 0, y: top }) as DOMRect
    }
    const h = window.innerHeight
    const failNext = async (n: number) => {
      d[n]!.reject(serverError())
      await flushPromises()
    }

    at(more, h - 100, h - 50)
    at(box, h - 120, h + 40)
    await pressFocused(wrapper, '더 보기')
    await failNext(0)
    expect(scroll).toHaveBeenCalledExactlyOnceWith({ block: 'nearest' })
    expect(focused()).toBe(more)

    // 이미 모두 보이면 스크롤하지 않는다.
    at(box, h - 200, h - 20)
    await pressFocused(wrapper, '다시 시도')
    await failNext(1)
    expect(scroll).toHaveBeenCalledTimes(1)

    // 기다리는 사이 사용자가 스크롤로 벗어났다.
    await pressFocused(wrapper, '다시 시도')
    at(more, h + 500, h + 550)
    at(box, h + 480, h + 640)
    await failNext(2)
    expect(scroll).toHaveBeenCalledTimes(1)

    // 다른 요소로 포커스를 옮겼다.
    at(more, h - 100, h - 50)
    at(box, h - 120, h + 40)
    await pressFocused(wrapper, '다시 시도')
    const elsewhere = wrapper.find('.tx-name__open').element as HTMLButtonElement
    elsewhere.focus()
    await failNext(3)
    expect(scroll).toHaveBeenCalledTimes(1)
    expect(focused()).toBe(elsewhere)

    // 계정이 바뀐 뒤 늦게 온 실패.
    await pressFocused(wrapper, '다시 시도')
    advanceEpoch()
    await failNext(4)
    expect(scroll).toHaveBeenCalledTimes(1)
  })

  it('[더 보기]: 429면 안내 영역, 마지막 쪽이 모두 중복이면 마지막 거래, 사용자가 옮겼으면 그대로', async () => {
    vi.useFakeTimers()
    const only = tx()
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([only], 'c1'))
      .mockRejectedValueOnce(tooMany())
      .mockResolvedValueOnce(page([only]))
      .mockResolvedValueOnce(page([tx()], 'c1'))
      .mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    await pressFocused(wrapper, '더 보기')
    expect(focused()).toBe(wrapper.find('.tx-more').element)
    await vi.advanceTimersByTimeAsync(31_000)
    await pressFocused(wrapper, '다시 시도')
    expect(focused().id).toBe(`tx-open-${only.id}`)
    await click(wrapper, '지출')
    await pressFocused(wrapper, '더 보기')
    const elsewhere = wrapper.find('.tx-name__open').element as HTMLButtonElement
    elsewhere.focus()
    d.resolve(page([tx()]))
    await flushPromises()
    expect(focused()).toBe(elsewhere)
  })

  it('PC [필터 적용]: 요청 중과 성공 뒤에는 [필터], 실패하면 [다시 시도]. 검색란에서 Enter로 적용하면 검색란에 남는다', async () => {
    const d = deferred<CursorPage<TransactionItem>>()
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()]))
      .mockReturnValueOnce(d.promise)
      .mockRejectedValueOnce(serverError())
      .mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    const toggle = wrapper.find('.tx-filter-toggle')
    const search = wrapper.find('form.tx-filters input[type="search"]')
    const submit = wrapper.find('form.tx-filters button[type="submit"]').element as HTMLButtonElement
    await toggle.trigger('click')
    await search.setValue('동네')
    submit.focus()
    await wrapper.find('form.tx-filters').trigger('submit')
    expect(focused()).toBe(toggle.element)
    d.resolve(page([tx()]))
    await flushPromises()
    expect(focused()).toBe(toggle.element)
    expect(toggle.attributes('aria-expanded')).toBe('true')
    await search.setValue('마트')
    submit.focus()
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(focused()).toBe(wrapper.find('.tx-list__failure button').element)
    await search.setValue('역')
    ;(search.element as HTMLInputElement).focus()
    await wrapper.find('form.tx-filters').trigger('submit')
    await flushPromises()
    expect(focused()).toBe(search.element)
  })

  it('기간·유형 버튼 조회가 429면 비활성이 된 버튼 대신 안내 영역으로 옮긴다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchTransactionPage)
      .mockResolvedValueOnce(page([tx()]))
      .mockRejectedValueOnce(tooMany())
      .mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    await pressFocused(wrapper, '지출')
    expect(focused()).toBe(wrapper.find('.tx-list__failure').element)
    await vi.advanceTimersByTimeAsync(31_000)
    vi.mocked(fetchSpendingSummary).mockRejectedValueOnce(tooMany())
    await pressFocused(wrapper, '지난달')
    expect(focused()).toBe(wrapper.find('.tx-kpi__state').element)
  })

  it('카테고리 [다시 시도]: 요청 중과 실패 뒤에는 같은 버튼, 성공하면 카테고리 선택. 안내문과 버튼은 따로 둔다(B3)', async () => {
    const fail = deferred<CategoryItem[]>()
    const ok = deferred<CategoryItem[]>()
    vi.mocked(fetchCategories).mockRejectedValueOnce(new ApiError({ kind: 'network' })).mockReturnValueOnce(fail.promise).mockReturnValueOnce(ok.promise)
    vi.mocked(fetchTransactionPage).mockResolvedValue(page([tx()]))
    const { wrapper } = await open()
    await wrapper.find('.tx-filter-toggle').trigger('click')
    const select = wrapper.findAll('form.tx-filters select')[1]!
    const help = wrapper.find(`#${select.attributes('aria-describedby')!}`)
    expect(help.text()).toBe('카테고리 목록을 불러오지 못했습니다.')
    expect(help.find('button').exists()).toBe(false)
    const retryBtn = button(wrapper, '다시 시도')!.element as HTMLButtonElement
    await pressFocused(wrapper, '다시 시도')
    expect(focused()).toBe(retryBtn)
    expect(retryBtn.getAttribute('aria-disabled')).toBe('true')
    retryBtn.click()
    expect(fetchCategories).toHaveBeenCalledTimes(2)
    fail.reject(new ApiError({ kind: 'network' }))
    await flushPromises()
    expect(focused()).toBe(retryBtn)
    expect(retryBtn.textContent?.trim()).toBe('다시 시도')
    await pressFocused(wrapper, '다시 시도')
    ok.resolve(CATS)
    await flushPromises()
    expect(retryBtn.isConnected).toBe(false)
    expect(focused()).toBe(select.element)
  })
})
