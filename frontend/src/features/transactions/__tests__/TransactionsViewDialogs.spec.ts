import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { CategoryItem, SpendingPeriod, SpendingSummary, TransactionDetail } from '@/api/types'
import { advanceEpoch } from '@/app/session'
import { useAuthStore } from '@/stores/auth'
import TransactionsView from '../TransactionsView.vue'

vi.mock('@/api/endpoints/transactions', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/endpoints/transactions')>()
  return {
    ...real,
    fetchTransactionPage: vi.fn<typeof real.fetchTransactionPage>(),
    createTransaction: vi.fn<typeof real.createTransaction>(),
    fetchTransaction: vi.fn<typeof real.fetchTransaction>(),
    deleteTransaction: vi.fn<typeof real.deleteTransaction>(),
  }
})
vi.mock('@/api/endpoints/spending', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/endpoints/spending')>()
  return { ...real, fetchSpendingSummary: vi.fn<typeof real.fetchSpendingSummary>() }
})
vi.mock('@/api/endpoints/categories', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/endpoints/categories')>()
  return { ...real, fetchCategories: vi.fn<typeof real.fetchCategories>() }
})
import { createTransaction, deleteTransaction, fetchTransaction, fetchTransactionPage } from '@/api/endpoints/transactions'
import { fetchSpendingSummary } from '@/api/endpoints/spending'
import { fetchCategories } from '@/api/endpoints/categories'

const CATS: CategoryItem[] = [{ code: 'Restaurants', displayName: '외식' }]

function summary(period: SpendingPeriod): SpendingSummary {
  return {
    period,
    from: '2026-12-01',
    to: '2026-12-22',
    today: '2026-12-22',
    incomeTotal: 0,
    totalSpent: 12_000,
    netAmount: -12_000,
    analysisPending: false,
    computedAt: '2026-12-22T10:00:00+09:00',
  }
}

function detail(over: Partial<TransactionDetail> = {}): TransactionDetail {
  return {
    id: 7,
    transactedOn: '2026-12-20',
    description: '점심 식사',
    amount: 12_000,
    txType: 'EXPENSE',
    entryKind: 'NORMAL',
    category: 'Restaurants',
    accountName: null,
    source: 'MANUAL',
    expenseType: 'VARIABLE',
    isExcluded: false,
    exclusionReason: null,
    isAnomaly: false,
    editable: true,
    version: 3,
    isUserOverridden: false,
    originalAmount: null,
    originalCurrency: null,
    ...over,
  }
}

let wrapper: VueWrapper | null = null
async function open() {
  setActivePinia(createPinia())
  useAuthStore().token = 'a.b.c'
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/transactions', component: TransactionsView },
      { path: '/:p(.*)*', component: { template: '<div />' } },
    ],
  })
  await router.push('/transactions')
  await router.isReady()
  wrapper = mount({ template: '<RouterView />' }, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

const dialog = () => document.querySelector('[role="dialog"]') as HTMLElement | null

beforeEach(() => {
  for (const f of [fetchTransactionPage, createTransaction, fetchTransaction, deleteTransaction, fetchSpendingSummary, fetchCategories]) vi.mocked(f).mockReset()
  vi.mocked(fetchCategories).mockResolvedValue(CATS)
  vi.mocked(fetchSpendingSummary).mockImplementation(async (p) => summary(p))
  vi.mocked(fetchTransactionPage).mockResolvedValue({ items: [detail()], nextCursor: null, hasNext: false })
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
})

describe('거래 내역: 등록·상세 연결(P7-5B)', () => {
  it('[＋ 거래 등록]은 대화상자를 열고, 닫으면 그 버튼으로 포커스를 돌려준다', async () => {
    const w = await open()
    const register = w.findAll('button').find((b) => b.text() === '＋ 거래 등록')!
    ;(register.element as HTMLButtonElement).focus()
    await register.trigger('click')
    await flushPromises()
    expect(dialog()?.querySelector('h2')?.textContent).toBe('거래 등록')
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await flushPromises()
    expect(dialog()).toBeNull()
    expect(document.activeElement).toBe(register.element)
  })

  it('등록 성공: 대화상자를 닫고 목록 위 안내(role=status), 합계·목록을 1쪽부터 다시 받는다', async () => {
    vi.mocked(createTransaction).mockResolvedValue({ item: detail({ id: 50 }), possibleDuplicates: [7] })
    const w = await open()
    vi.mocked(fetchTransactionPage).mockClear()
    vi.mocked(fetchSpendingSummary).mockClear()
    await w.findAll('button').find((b) => b.text() === '＋ 거래 등록')!.trigger('click')
    await flushPromises()
    const d = dialog()!
    const set = (sel: string, v: string, ev = 'input') => {
      const el = d.querySelector(sel) as HTMLInputElement
      el.value = v
      el.dispatchEvent(new Event(ev))
    }
    const idOf = (label: string) => Array.from(d.querySelectorAll('label')).find((l) => l.textContent!.trim().startsWith(label))!.getAttribute('for')!
    set(`#${CSS.escape(idOf('거래 내용'))}`, '저녁')
    set(`#${CSS.escape(idOf('금액'))}`, '9000')
    set(`#${CSS.escape(idOf('카테고리'))}`, 'Restaurants', 'change')
    await flushPromises()
    ;(d.querySelector('form') as HTMLFormElement).dispatchEvent(new Event('submit', { cancelable: true }))
    await flushPromises()
    expect(dialog()).toBeNull()
    const notice = w.find('.tx-notice')
    expect(notice.attributes('role')).toBe('status')
    expect(notice.text()).toContain('거래를 등록했습니다.')
    expect(notice.text()).toContain('같은 날짜에 금액과 거래 내용이 같은 거래가 1건 더 있습니다.')
    expect(fetchSpendingSummary).toHaveBeenCalledTimes(1)
    // 확인 조회 1회 + 다시 받기 1회(커서 없음 = 1쪽)
    const listCalls = vi.mocked(fetchTransactionPage).mock.calls
    expect(listCalls[listCalls.length - 1]![1]).toBeNull()
    // 다른 조회 조건으로 바꾸면 안내를 비운다.
    await w.findAll('button').find((b) => b.text() === '지출')!.trigger('click')
    await flushPromises()
    expect(w.find('.tx-notice').text()).toBe('')
  })

  it('행의 거래 내용 버튼(이름에 "상세 보기")으로 상세를 열고, 닫으면 그 행으로 포커스', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    const w = await open()
    const openBtn = w.find('#tx-open-7')
    expect(openBtn.text()).toContain('점심 식사')
    expect(openBtn.text()).toContain('상세 보기')
    ;(openBtn.element as HTMLButtonElement).focus()
    await openBtn.trigger('click')
    await flushPromises()
    expect(fetchTransaction).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(dialog()?.querySelector('h2')?.textContent).toBe('거래 상세')
    ;(Array.from(dialog()!.querySelectorAll('button')).find((b) => b.textContent?.trim() === '닫기') as HTMLButtonElement).click()
    await flushPromises()
    expect(dialog()).toBeNull()
    expect(document.activeElement?.id).toBe('tx-open-7')
  })

  it('행 아무 곳이나 눌러도 상세가 열린다', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    const w = await open()
    await w.find('.tx-row:not(.tx-row--head) .tx-amount').trigger('click')
    await flushPromises()
    expect(fetchTransaction).toHaveBeenCalledTimes(1)
  })

  it('삭제 성공: 대화상자를 닫고 안내, 목록 제목으로 포커스, 다시 받는다', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    vi.mocked(deleteTransaction).mockResolvedValue(undefined)
    const w = await open()
    await w.find('#tx-open-7').trigger('click')
    await flushPromises()
    vi.mocked(fetchTransactionPage).mockResolvedValue({ items: [], nextCursor: null, hasNext: false })
    const press = async (t: string) => {
      ;(Array.from(dialog()!.querySelectorAll('button')).find((b) => b.textContent?.trim() === t) as HTMLButtonElement).click()
      await flushPromises()
    }
    await press('삭제')
    await press('삭제')
    expect(deleteTransaction).toHaveBeenCalledWith(7, '"3"')
    expect(dialog()).toBeNull()
    expect(w.find('.tx-notice').text()).toContain('거래를 삭제했습니다.')
    expect(document.activeElement?.id).toBe('tx-list-title')
    expect(w.findAll('.tx-row:not(.tx-row--head)')).toHaveLength(0)
  })

  it('세션이 끝나면 열린 대화상자를 닫는다', async () => {
    const w = await open()
    await w.findAll('button').find((b) => b.text() === '＋ 거래 등록')!.trigger('click')
    await flushPromises()
    expect(dialog()).not.toBeNull()
    advanceEpoch()
    await flushPromises()
    expect(dialog()).toBeNull()
  })
})
