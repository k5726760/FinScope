import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { h } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { CategoryItem, TransactionDetail } from '@/api/types'
import TransactionCreateDialog from '../TransactionCreateDialog.vue'
import TransactionDetailDialog from '../TransactionDetailDialog.vue'

vi.mock('@/api/endpoints/transactions', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/endpoints/transactions')>()
  return {
    ...real,
    fetchTransactionPage: vi.fn<typeof real.fetchTransactionPage>(),
    createTransaction: vi.fn<typeof real.createTransaction>(),
    fetchTransaction: vi.fn<typeof real.fetchTransaction>(),
    updateTransaction: vi.fn<typeof real.updateTransaction>(),
    deleteTransaction: vi.fn<typeof real.deleteTransaction>(),
    confirmExpenseType: vi.fn<typeof real.confirmExpenseType>(),
  }
})
import {
  confirmExpenseType,
  createTransaction,
  deleteTransaction,
  fetchTransaction,
  fetchTransactionPage,
  updateTransaction,
} from '@/api/endpoints/transactions'

const TODAY = '2026-12-22'
const CATS: CategoryItem[] = [
  { code: 'Groceries', displayName: '장보기' },
  { code: 'Restaurants', displayName: '외식' },
  { code: 'Paycheck', displayName: '급여' },
]

function detail(over: Partial<TransactionDetail> = {}): TransactionDetail {
  return {
    id: 7,
    transactedOn: '2026-12-20',
    description: '점심 식사',
    amount: 12_000,
    txType: 'EXPENSE',
    entryKind: 'NORMAL',
    category: 'Restaurants',
    accountName: '현금',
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

const http = (status: number, code: string, extra: Partial<ConstructorParameters<typeof ApiError>[0]> = {}) =>
  new ApiError({ kind: 'http', status, code, serverMessage: `서버 ${code}`, traceId: 't-1', ...extra })

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function router() {
  return createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }] })
}

const mounted: VueWrapper[] = []
async function mountCreate() {
  const w = mount(TransactionCreateDialog, {
    props: { categories: CATS, categoriesFailed: false, today: TODAY },
    global: { plugins: [router()] },
    attachTo: document.body,
  })
  mounted.push(w)
  await flushPromises()
  return w
}
async function mountDetail(over: Record<string, unknown> = {}) {
  const w = mount(TransactionDetailDialog, {
    props: { transactionId: 7, categories: CATS, categoriesFailed: false, today: TODAY, ...over },
    global: { plugins: [router()] },
    attachTo: document.body,
  })
  mounted.push(w)
  await flushPromises()
  return w
}

const dlg = () => document.querySelector('[role="dialog"]') as HTMLElement
// 접근 가능한 이름으로 찾는다(aria-label이 있으면 그 이름, 없으면 글자). P7-5B B1: [변경]의 이름은 "지출 유형 변경".
const btn = (text: string) =>
  Array.from(dlg().querySelectorAll('button')).find((b) => (b.getAttribute('aria-label') ?? b.textContent?.trim()) === text) as HTMLButtonElement | undefined
async function press(text: string) {
  const b = btn(text)
  if (!b) throw new Error(`no button ${text}`)
  b.click()
  await flushPromises()
}
function input(label: string): HTMLInputElement | HTMLSelectElement {
  const l = Array.from(dlg().querySelectorAll('label')).find((x) => x.textContent?.trim().startsWith(label))
  if (!l) throw new Error(`no label ${label}`)
  return document.getElementById(l.getAttribute('for')!) as HTMLInputElement
}
async function type(label: string, value: string) {
  const el = input(label)
  el.value = value
  el.dispatchEvent(new Event(el.tagName === 'SELECT' ? 'change' : 'input'))
  await flushPromises()
}
async function fillValid() {
  await type('거래 내용', '동네 마트')
  await type('금액', '38400')
  await type('카테고리', 'Groceries')
}
async function submitCreate() {
  ;(dlg().querySelector('form') as HTMLFormElement).dispatchEvent(new Event('submit', { cancelable: true }))
  await flushPromises()
}

beforeEach(() => {
  for (const f of [fetchTransactionPage, createTransaction, fetchTransaction, updateTransaction, deleteTransaction, confirmExpenseType]) vi.mocked(f).mockReset()
  vi.mocked(fetchTransactionPage).mockResolvedValue({ items: [], nextCursor: null, hasNext: false })
})

afterEach(() => {
  while (mounted.length > 0) mounted.pop()!.unmount()
  document.body.innerHTML = ''
})

describe('거래 등록 대화상자', () => {
  it('기본값(오늘·지출)과 입력란, 첫 포커스는 거래일', async () => {
    await mountCreate()
    expect(dlg().getAttribute('aria-modal')).toBe('true')
    expect(input('거래일').value).toBe(TODAY)
    expect((input('거래일') as HTMLInputElement).max).toBe(TODAY)
    expect((dlg().querySelector('input[value="EXPENSE"]') as HTMLInputElement).checked).toBe(true)
    expect(input('결제 수단 (선택)')).toBeTruthy()
    expect(document.activeElement).toBe(input('거래일'))
    const options = Array.from((input('카테고리') as HTMLSelectElement).options).map((o) => o.textContent)
    expect(options).toEqual(['카테고리 선택', '장보기', '외식', '급여'])
  })

  it('빈 입력으로 등록하면 요청 없이 오류를 보이고 첫 오류 입력란으로 포커스', async () => {
    await mountCreate()
    await submitCreate()
    expect(createTransaction).not.toHaveBeenCalled()
    expect(fetchTransactionPage).not.toHaveBeenCalled()
    expect(dlg().textContent).toContain('거래 내용을 입력해 주세요.')
    expect(dlg().textContent).toContain('금액을 입력해 주세요.')
    expect(document.activeElement).toBe(input('거래 내용'))
    expect(input('거래 내용').getAttribute('aria-invalid')).toBe('true')
  })

  it('비슷한 거래가 없으면 바로 등록: 같은 날짜·거래 내용으로 확인 조회 뒤 POST(키 포함)', async () => {
    vi.mocked(createTransaction).mockResolvedValue({ item: detail({ id: 99 }), possibleDuplicates: [] })
    const w = await mountCreate()
    await fillValid()
    await submitCreate()
    expect(fetchTransactionPage).toHaveBeenCalledWith({ from: TODAY, to: TODAY, q: '동네 마트' }, null, expect.any(AbortSignal))
    expect(createTransaction).toHaveBeenCalledTimes(1)
    const [body, key] = vi.mocked(createTransaction).mock.calls[0]!
    expect(body).toEqual({ transactedOn: TODAY, description: '동네 마트', amount: 38_400, txType: 'EXPENSE', category: 'Groceries', accountName: null })
    expect(key).toMatch(/^[0-9a-f-]{36}$/)
    expect(w.emitted('created')?.[0]?.[0]).toEqual({ item: detail({ id: 99 }), possibleDuplicates: [] })
  })

  it('U5: 같은 날짜·금액·유형 거래가 있으면 확인 단계(막지 않음), [그대로 등록]으로 등록', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue({
      items: [detail({ id: 3, transactedOn: TODAY, description: '동네 마트', amount: 38_400, category: 'Groceries' })],
      nextCursor: null,
      hasNext: false,
    })
    vi.mocked(createTransaction).mockResolvedValue({ item: detail({ id: 99 }), possibleDuplicates: [3] })
    await mountCreate()
    await fillValid()
    await submitCreate()
    expect(createTransaction).not.toHaveBeenCalled()
    expect(dlg().textContent).toContain('같은 날짜에 같은 금액의 거래가 있습니다.')
    expect(dlg().textContent).toContain('이미 등록한 거래인지 확인해 주세요.')
    expect(document.activeElement?.textContent?.trim()).toBe('입력 내용 확인')
    await press('그대로 등록')
    expect(createTransaction).toHaveBeenCalledTimes(1)
  })

  it('U5: [입력 내용 확인]은 입력으로 돌아가고, 같은 본문은 다시 확인하지 않는다', async () => {
    vi.mocked(fetchTransactionPage).mockResolvedValue({ items: [detail({ id: 3, transactedOn: TODAY, amount: 38_400 })], nextCursor: null, hasNext: false })
    vi.mocked(createTransaction).mockResolvedValue({ item: detail({ id: 99 }), possibleDuplicates: [] })
    await mountCreate()
    await fillValid()
    await submitCreate()
    await press('입력 내용 확인')
    expect(document.activeElement).toBe(input('거래 내용'))
    await submitCreate()
    expect(fetchTransactionPage).toHaveBeenCalledTimes(1)
    expect(createTransaction).toHaveBeenCalledTimes(1)
  })

  it('확인 조회가 실패해도(대기·점검 제외) 등록은 진행한다', async () => {
    vi.mocked(fetchTransactionPage).mockRejectedValue(http(500, 'INTERNAL_ERROR'))
    vi.mocked(createTransaction).mockResolvedValue({ item: detail({ id: 99 }), possibleDuplicates: [] })
    await mountCreate()
    await fillValid()
    await submitCreate()
    expect(createTransaction).toHaveBeenCalledTimes(1)
  })

  it('저장 중에는 입력·닫기·등록이 막혀 두 번 보내지 않는다', async () => {
    const d = deferred<Awaited<ReturnType<typeof createTransaction>>>()
    vi.mocked(createTransaction).mockReturnValue(d.promise)
    await mountCreate()
    await fillValid()
    await submitCreate()
    expect(btn('저장 중…')?.disabled).toBe(true)
    expect((dlg().querySelector('fieldset') as HTMLFieldSetElement).disabled).toBe(true)
    expect((dlg().querySelector('button[aria-label="닫기"]') as HTMLButtonElement).disabled).toBe(true)
    await submitCreate()
    expect(createTransaction).toHaveBeenCalledTimes(1)
    d.resolve({ item: detail({ id: 99 }), possibleDuplicates: [] })
    await flushPromises()
  })

  it('응답을 받지 못하면 안내 후 [다시 시도]는 같은 키, 본문을 바꾸면 새 키', async () => {
    vi.mocked(createTransaction).mockRejectedValueOnce(new ApiError({ kind: 'network' })).mockRejectedValueOnce(new ApiError({ kind: 'timeout' }))
    await mountCreate()
    await fillValid()
    await submitCreate()
    expect(dlg().textContent).toContain('응답을 받지 못해 처리 결과를 확인할 수 없습니다.')
    expect(document.activeElement?.textContent?.trim()).toBe('다시 시도')
    await submitCreate()
    const keys = vi.mocked(createTransaction).mock.calls.map((c) => c[1])
    expect(keys[1]).toBe(keys[0])
    vi.mocked(createTransaction).mockResolvedValueOnce({ item: detail({ id: 99 }), possibleDuplicates: [] })
    await type('금액', '38500')
    await submitCreate()
    expect(vi.mocked(createTransaction).mock.calls[2]![1]).not.toBe(keys[0])
  })

  it('409 IDEMPOTENCY_KEY_REUSED 뒤 다시 보내면 새 키', async () => {
    vi.mocked(createTransaction).mockRejectedValueOnce(http(409, 'IDEMPOTENCY_KEY_REUSED')).mockResolvedValueOnce({ item: detail(), possibleDuplicates: [] })
    await mountCreate()
    await fillValid()
    await submitCreate()
    expect(dlg().textContent).toContain('이전 요청과 내용이 달라 처리하지 못했습니다.')
    await submitCreate()
    const [a, b] = vi.mocked(createTransaction).mock.calls.map((c) => c[1])
    expect(b).not.toBe(a)
  })

  it('서버 입력 오류는 해당 입력란에 붙고 그 입력란으로 포커스', async () => {
    vi.mocked(createTransaction).mockRejectedValue(http(400, 'INVALID_REQUEST', { fieldErrors: [{ field: 'description', reason: 'x', message: '서버가 거부한 거래 내용' }] }))
    await mountCreate()
    await fillValid()
    await submitCreate()
    expect(dlg().textContent).toContain('서버가 거부한 거래 내용')
    expect(document.activeElement).toBe(input('거래 내용'))
  })

  it('429는 남은 시간 안내와 [등록] 비활성, 포커스는 안내 영역', async () => {
    vi.mocked(createTransaction).mockRejectedValue(http(429, 'TOO_MANY_REQUESTS', { retryAfterSeconds: 30 }))
    await mountCreate()
    await fillValid()
    await submitCreate()
    expect(btn('등록')?.disabled).toBe(true)
    expect(document.activeElement?.classList.contains('txd-feedback')).toBe(true)
  })

  it('입력한 뒤 닫으면 확인 단계, [계속 입력]은 입력을 지킨다, 입력이 없으면 바로 닫힌다', async () => {
    const w = await mountCreate()
    await type('거래 내용', '동네 마트')
    await press('취소')
    expect(dlg().textContent).toContain('입력한 내용을 저장하지 않고 닫을까요?')
    expect(document.activeElement?.textContent?.trim()).toBe('계속 입력')
    await press('계속 입력')
    expect(input('거래 내용').value).toBe('동네 마트')
    await press('취소')
    await press('저장하지 않고 닫기')
    expect(w.emitted('close')).toHaveLength(1)

    const w2 = await mountCreate()
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await flushPromises()
    expect(w2.emitted('close')).toHaveLength(1)
  })
})

describe('거래 상세 대화상자', () => {
  it('GET으로 최신 값을 받아 보여 주고, 수동 거래는 [수정][삭제], 첫 포커스는 제목', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    await mountDetail()
    expect(fetchTransaction).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(dlg().textContent).toContain('점심 식사')
    expect(dlg().textContent).toContain('외식')
    expect(dlg().textContent).toContain('직접 입력')
    expect(btn('수정')).toBeTruthy()
    expect(btn('삭제')).toBeTruthy()
    expect(document.activeElement?.tagName).toBe('H2')
  })

  it('loaded: 처음 조회가 실패하면 보내지 않고, [다시 시도]로 불러오면 한 번 보낸다', async () => {
    vi.mocked(fetchTransaction).mockRejectedValueOnce(http(500, 'INTERNAL_ERROR')).mockResolvedValueOnce({ item: detail(), etag: '"3"' })
    const w = await mountDetail()
    expect(w.emitted('loaded')).toBeUndefined()
    await press('다시 시도')
    expect(w.emitted('loaded')).toHaveLength(1)
  })

  it('loaded: 없는 거래면 보내지 않는다', async () => {
    vi.mocked(fetchTransaction).mockRejectedValue(http(404, 'RESOURCE_NOT_FOUND'))
    const w = await mountDetail()
    expect(w.emitted('loaded')).toBeUndefined()
  })

  it('loaded: 창을 닫은 뒤 도착한 응답에는 보내지 않는다', async () => {
    const d = deferred<{ item: TransactionDetail; etag: string }>()
    vi.mocked(fetchTransaction).mockReturnValue(d.promise)
    const w = await mountDetail()
    w.unmount()
    d.resolve({ item: detail(), etag: '"3"' })
    await flushPromises()
    expect(w.emitted('loaded')).toBeUndefined()
  })

  it('파일 거래는 수정·삭제 버튼 없이 안내, 지출 유형은 변경할 수 있다', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail({ source: 'CSV', editable: false, accountName: null }), etag: '"3"' })
    await mountDetail()
    expect(btn('수정')).toBeUndefined()
    expect(btn('삭제')).toBeUndefined()
    expect(dlg().textContent).toContain('파일로 가져온 거래는 수정하거나 삭제할 수 없습니다.')
    expect(dlg().textContent).toContain('지출 유형은 변경할 수 있습니다.')
    expect(btn('지출 유형 변경')).toBeTruthy()
  })

  it('카드 대금·수입은 지출 유형 변경이 없다', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail({ txType: 'INCOME', expenseType: null, category: 'Paycheck' }), etag: '"3"' })
    await mountDetail()
    expect(btn('지출 유형 변경')).toBeUndefined()
  })

  it('수정: 바뀐 필드만 If-Match와 함께 보내고, 성공하면 보기로 돌아가 [수정]에 포커스', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    vi.mocked(updateTransaction).mockResolvedValue({ item: detail({ amount: 15_000, version: 4 }), etag: '"4"' })
    const w = await mountDetail()
    await press('수정')
    expect(document.activeElement).toBe(input('거래일'))
    expect(btn('저장')?.disabled).toBe(true)
    await type('금액', '15000')
    await submitCreate()
    expect(updateTransaction).toHaveBeenCalledWith(7, { amount: 15_000 }, '"3"')
    expect(dlg().textContent).toContain('거래를 수정했습니다.')
    expect(document.activeElement?.textContent?.trim()).toBe('수정')
    expect(w.emitted('changed')?.[0]).toEqual(['updated'])
  })

  it('수정 409 충돌: [최신 내용 불러오기] → [취소] 포커스 → [최신 내용으로 바꾸기] → 최신 값과 새 ETag', async () => {
    vi.mocked(fetchTransaction)
      .mockResolvedValueOnce({ item: detail(), etag: '"3"' })
      .mockResolvedValueOnce({ item: detail({ amount: 20_000, version: 4 }), etag: '"4"' })
    vi.mocked(updateTransaction).mockRejectedValueOnce(http(409, 'CONCURRENT_MODIFICATION')).mockResolvedValueOnce({ item: detail({ version: 5 }), etag: '"5"' })
    const w = await mountDetail()
    await press('수정')
    await type('금액', '15000')
    await submitCreate()
    expect(dlg().textContent).toContain('다른 곳에서 먼저 변경되었습니다.')
    expect(document.activeElement?.textContent?.trim()).toBe('최신 내용 불러오기')
    expect(input('금액').value).toBe('15,000')
    await press('최신 내용 불러오기')
    expect(dlg().textContent).toContain('지금 입력한 내용은 저장되지 않고 최신 내용으로 바뀝니다.')
    expect(document.activeElement?.textContent?.trim()).toBe('취소')
    await press('취소')
    expect(document.activeElement?.textContent?.trim()).toBe('최신 내용 불러오기')
    await press('최신 내용 불러오기')
    await press('최신 내용으로 바꾸기')
    expect(input('금액').value).toBe('20,000')
    expect(dlg().textContent).toContain('최신 내용을 불러왔습니다.')
    expect(w.emitted('changed')?.[0]).toEqual(['refreshed'])
    expect(w.emitted('loaded')).toHaveLength(1)
    expect(document.activeElement).toBe(input('거래일'))
    await type('금액', '21000')
    await submitCreate()
    expect(vi.mocked(updateTransaction).mock.calls[1]).toEqual([7, { amount: 21_000 }, '"4"'])
  })

  it('수정 409 TRANSACTION_NOT_EDITABLE: 최신 값을 받아 읽기 전용 보기', async () => {
    vi.mocked(fetchTransaction)
      .mockResolvedValueOnce({ item: detail(), etag: '"3"' })
      .mockResolvedValueOnce({ item: detail({ editable: false, source: 'CSV' }), etag: '"3"' })
    vi.mocked(updateTransaction).mockRejectedValue(http(409, 'TRANSACTION_NOT_EDITABLE'))
    await mountDetail()
    await press('수정')
    await type('금액', '15000')
    await submitCreate()
    expect(btn('수정')).toBeUndefined()
    expect(dlg().textContent).toContain('서버 TRANSACTION_NOT_EDITABLE')
  })

  it('삭제: 확인 단계 첫 포커스 [취소], [삭제]는 If-Match로 DELETE 후 deleted 알림', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    vi.mocked(deleteTransaction).mockResolvedValue(undefined)
    const w = await mountDetail()
    await press('삭제')
    expect(dlg().querySelector('h2')?.textContent).toBe('이 거래를 삭제할까요?')
    expect(document.activeElement?.textContent?.trim()).toBe('취소')
    expect(btn('삭제')?.className).toContain('danger')
    await press('취소')
    expect(deleteTransaction).not.toHaveBeenCalled()
    expect(document.activeElement?.textContent?.trim()).toBe('삭제')
    await press('삭제')
    await press('삭제')
    expect(deleteTransaction).toHaveBeenCalledWith(7, '"3"')
    expect(w.emitted('changed')?.[0]).toEqual(['deleted'])
  })

  it('삭제 409 충돌은 확인 없이 최신 값을 다시 받아 보기로', async () => {
    vi.mocked(fetchTransaction)
      .mockResolvedValueOnce({ item: detail(), etag: '"3"' })
      .mockResolvedValueOnce({ item: detail({ accountName: '카드', version: 4 }), etag: '"4"' })
    vi.mocked(deleteTransaction).mockRejectedValue(http(409, 'CONCURRENT_MODIFICATION'))
    await mountDetail()
    await press('삭제')
    await press('삭제')
    expect(document.activeElement?.textContent?.trim()).toBe('최신 내용 불러오기')
    await press('최신 내용 불러오기')
    expect(dlg().textContent).toContain('카드')
    expect(dlg().textContent).toContain('최신 내용을 불러왔습니다.')
    expect(document.activeElement?.textContent?.trim()).toBe('수정')
  })

  it('분류 확정: 고정비·같은 가맹점 적용을 보내고 updatedCount 안내', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail({ source: 'CSV', editable: false }), etag: '"3"' })
    vi.mocked(confirmExpenseType).mockResolvedValue({ item: detail({ expenseType: 'FIXED', isUserOverridden: true, version: 4 }), etag: '"4"', updatedCount: 3 })
    const w = await mountDetail()
    await press('지출 유형 변경')
    // 현재 값(변동비)이 선택된 채로 열리고 그 항목에 포커스
    expect((document.activeElement as HTMLInputElement).value).toBe('VARIABLE')
    ;(dlg().querySelector('input[value="FIXED"]') as HTMLInputElement).click()
    ;(dlg().querySelector('input[type="checkbox"]') as HTMLInputElement).click()
    await flushPromises()
    await submitCreate()
    expect(confirmExpenseType).toHaveBeenCalledWith(7, { expenseType: 'FIXED', applyToSimilar: true }, '"3"')
    // B2: 함께 적용했을 때 건수는 서버 updatedCount 그대로
    expect(dlg().textContent).toContain('지출 유형을 확정했습니다.')
    expect(dlg().textContent).toContain('거래 내용이 같은 지출을 포함해 모두 3건이 바뀌었습니다.')
    expect(dlg().textContent).toContain('고정비 · 직접 확정')
    expect(w.emitted('changed')?.[0]).toEqual(['classified'])
  })

  it('B1: 지출 유형 값과 [변경] 버튼을 나누고, 버튼의 이름은 "지출 유형 변경"', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    await mountDetail()
    const b = btn('지출 유형 변경')!
    expect(b.textContent?.trim()).toBe('변경')
    expect(b.getAttribute('aria-label')).toBe('지출 유형 변경')
    expect(b.closest('dd')?.querySelector('.txv-list__value')?.textContent).toBe('변동비')
  })

  it('B2: 함께 적용 범위 안내를 체크 상자에 연결하고 바꿀 거래를 보여 준다(건수는 미리 보여 주지 않음)', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    await mountDetail()
    await press('지출 유형 변경')
    const box = dlg().querySelector('input[type="checkbox"]') as HTMLInputElement
    expect(box.checked).toBe(false)
    const help = document.getElementById(box.getAttribute('aria-describedby')!)
    expect(help?.textContent).toContain('거래 내용이 같은 내 다른 지출도 모두 이 유형으로 바뀝니다.')
    expect(help?.textContent).toContain('파일로 가져온 거래와 이미 직접 정한 거래도 포함됩니다.')
    expect(help?.textContent).toContain('몇 건이 바뀌는지는 확정한 뒤 알려 드립니다.')
    expect(dlg().querySelector('[aria-label="변경할 거래"]')?.textContent).toContain('점심')
    expect(dlg().textContent).not.toMatch(/\d+건/)
  })

  it('B12: 바꿀 거래는 날짜·거래 유형 → 거래 내용 → 금액 순서, 중요한 범위 안내는 건수 안내와 나뉜다', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail({ amount: 999_999_999_999 }), etag: '"3"' })
    await mountDetail()
    await press('지출 유형 변경')
    const target = dlg().querySelector('[aria-label="변경할 거래"]')!
    const parts = Array.from(target.children).map((c) => Array.from(c.classList).find((n) => n.startsWith('txv-target__')))
    expect(parts).toEqual(['txv-target__info', 'txv-target__name', 'txv-target__amount'])
    expect(target.querySelector('.txv-target__info')?.textContent).toMatch(/^\d{4}\.\d{2}\.\d{2} · 지출$/)
    expect(target.querySelector('.txv-target__name')?.textContent).toBe('점심 식사')
    // 금액은 생략·반올림 없이 그대로
    expect(target.querySelector('.txv-target__amount')?.textContent).toBe('−999,999,999,999원')
    // 접히지 않으면(측정 결과 두 줄 이하) [전체 보기]는 없다
    expect(target.querySelector('.txv-target__more')).toBeNull()
    expect((dlg().querySelector('input[type="checkbox"]') as HTMLInputElement).checked).toBe(false)
    const scope = dlg().querySelector('.txv-similar-opt__scope')
    expect(scope?.textContent).toBe('거래 내용이 같은 내 다른 지출도 모두 이 유형으로 바뀝니다. 파일로 가져온 거래와 이미 직접 정한 거래도 포함됩니다.')
    expect(scope?.nextElementSibling?.textContent).toBe('몇 건이 바뀌는지는 확정한 뒤 알려 드립니다.')
  })

  it('B12: 거래 내용이 두 줄을 넘으면 [거래 내용 전체 보기]로 펼치고 [거래 내용 접기]로 되돌린다', async () => {
    const long = '긴 거래명 '.repeat(30).trim()
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail({ description: long }), etag: '"3"' })
    // jsdom은 배치를 계산하지 않으므로, 접힌 거래 내용 칸만 글자가 넘치는 것처럼 높이를 준다.
    const sh = vi.spyOn(HTMLElement.prototype, 'scrollHeight', 'get').mockImplementation(function (this: HTMLElement) {
      return this.classList.contains('txv-target__name--clamped') ? 120 : 0
    })
    const ch = vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get').mockImplementation(function (this: HTMLElement) {
      return this.classList.contains('txv-target__name--clamped') ? 48 : 0
    })
    try {
      await mountDetail()
      await press('지출 유형 변경')
      await flushPromises()
      const name = dlg().querySelector('.txv-target__name') as HTMLElement
      expect(name.textContent).toBe(long)
      expect(name.classList.contains('txv-target__name--clamped')).toBe(true)
      const more = dlg().querySelector('.txv-target__more') as HTMLButtonElement
      expect(more.textContent?.trim()).toBe('거래 내용 전체 보기')
      expect(more.getAttribute('aria-expanded')).toBe('false')
      expect(more.getAttribute('aria-controls')).toBe(name.id)
      more.click()
      await flushPromises()
      expect(name.classList.contains('txv-target__name--clamped')).toBe(false)
      expect(more.getAttribute('aria-expanded')).toBe('true')
      expect(more.textContent?.trim()).toBe('거래 내용 접기')
      more.click()
      await flushPromises()
      expect(name.classList.contains('txv-target__name--clamped')).toBe(true)
    } finally {
      sh.mockRestore()
      ch.mockRestore()
    }
  })

  it('B2: 이 거래만 확정하면 건수 없이 안내, 바뀐 거래가 0건이면 그대로 알린다', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    vi.mocked(confirmExpenseType)
      .mockResolvedValueOnce({ item: detail({ expenseType: 'FIXED', isUserOverridden: true, version: 4 }), etag: '"4"', updatedCount: 1 })
      .mockResolvedValueOnce({ item: detail({ expenseType: 'FIXED', isUserOverridden: true, version: 4 }), etag: '"4"', updatedCount: 0 })
    await mountDetail()
    await press('지출 유형 변경')
    ;(dlg().querySelector('input[value="FIXED"]') as HTMLInputElement).click()
    await flushPromises()
    await submitCreate()
    expect(confirmExpenseType).toHaveBeenLastCalledWith(7, { expenseType: 'FIXED', applyToSimilar: false }, '"3"')
    expect(dlg().textContent).toContain('지출 유형을 확정했습니다.')
    expect(dlg().textContent).not.toContain('건이 바뀌었습니다')
    await press('지출 유형 변경')
    await submitCreate()
    expect(dlg().textContent).toContain('바뀐 거래가 없습니다.')
    expect(dlg().textContent).toContain('이미 같은 지출 유형으로 확정되어 있습니다.')
  })

  it('B2(2026-12-23): 함께 적용했는데 1건이면 "모두"·"이 거래" 없이 건수만 알린다', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    vi.mocked(confirmExpenseType).mockResolvedValueOnce({ item: detail({ expenseType: 'FIXED', isUserOverridden: true, version: 4 }), etag: '"4"', updatedCount: 1 })
    await mountDetail()
    await press('지출 유형 변경')
    ;(dlg().querySelector('input[value="FIXED"]') as HTMLInputElement).click()
    ;(dlg().querySelector('input[type="checkbox"]') as HTMLInputElement).click()
    await flushPromises()
    await submitCreate()
    expect(confirmExpenseType).toHaveBeenLastCalledWith(7, { expenseType: 'FIXED', applyToSimilar: true }, '"3"')
    expect(dlg().querySelector('.txv-notice__detail')?.textContent).toBe('거래 1건의 지출 유형이 변경되었습니다.')
  })

  it('A1·B3: 카테고리 [다시 시도]는 안내문과 따로 있고, 요청 중에도 남으며 성공하면 카테고리 선택으로 이어진다', async () => {
    const w = await mountCreate()
    await w.setProps({ categories: [], categoriesFailed: true })
    const retry = btn('다시 시도')!
    expect(document.getElementById(input('카테고리').getAttribute('aria-describedby')!)?.textContent).toBe('카테고리 목록을 불러오지 못했습니다.')
    expect(retry.closest('p')).toBeNull()
    retry.focus()
    await press('다시 시도')
    expect(w.emitted('retryCategories')).toHaveLength(1)
    await w.setProps({ categoriesLoading: true })
    expect(retry.disabled).toBe(false)
    expect(retry.getAttribute('aria-disabled')).toBe('true')
    expect(document.activeElement).toBe(retry)
    await w.setProps({ categoriesLoading: false })
    expect(document.activeElement).toBe(retry)
    await w.setProps({ categories: CATS, categoriesFailed: false })
    await flushPromises()
    expect(document.activeElement).toBe(input('카테고리'))
    // 다른 입력란으로 옮긴 뒤 성공하면 그대로 둔다.
    await w.setProps({ categoriesFailed: true })
    input('거래 내용').focus()
    await w.setProps({ categoriesFailed: false })
    await flushPromises()
    expect(document.activeElement).toBe(input('거래 내용'))
  })

  it('B6: 결제 수단이 없으면 "미입력", 값이 있으면 그대로', async () => {
    vi.mocked(fetchTransaction).mockResolvedValueOnce({ item: detail({ accountName: null }), etag: '"3"' })
    await mountDetail()
    expect(dlg().textContent).toContain('미입력')
    expect(dlg().textContent).not.toContain('없음')
    for (const w of mounted.splice(0)) w.unmount()
    vi.mocked(fetchTransaction).mockResolvedValueOnce({ item: detail({ accountName: '없음' }), etag: '"3"' })
    await mountDetail()
    expect(dlg().textContent).toContain('없음')
    expect(dlg().textContent).not.toContain('미입력')
  })

  it('B3: 하단 시트 폭에서는 [닫기][수정] 다음에 [거래 삭제](보이는 순서 = DOM 순서), 삭제 확인 첫 포커스는 [취소]', async () => {
    const original = window.matchMedia
    window.matchMedia = ((q: string) => ({ matches: q === '(max-width: 760px)', media: q, addEventListener() {}, removeEventListener() {} })) as unknown as typeof window.matchMedia
    try {
      vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
      await mountDetail()
      const names = Array.from(dlg().querySelectorAll('.dialog__foot button')).map((b) => b.textContent?.trim())
      expect(names).toEqual(['닫기', '수정', '거래 삭제'])
      await press('거래 삭제')
      expect(document.activeElement?.textContent?.trim()).toBe('취소')
    } finally {
      window.matchMedia = original
    }
  })

  it('B9: 수정 실패(500)는 "수정하지 못했다"가 주 문장, 서버 문구와 오류 확인 번호는 보조', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    vi.mocked(updateTransaction).mockRejectedValue(http(500, 'INTERNAL_ERROR', { serverMessage: '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.' }))
    await mountDetail()
    await press('수정')
    await type('결제 수단', '카드')
    await submitCreate()
    const texts = Array.from(dlg().querySelectorAll('.txv-feedback p')).map((p) => p.textContent?.trim())
    expect(texts[0]).toBe('거래를 수정하지 못했습니다.')
    expect(texts).toContain('서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
    expect(dlg().textContent).toContain('오류 확인 번호: t-1')
  })

  it('404는 안내와 [닫기]만, 부모에 missing 알림', async () => {
    vi.mocked(fetchTransaction).mockRejectedValue(http(404, 'RESOURCE_NOT_FOUND', { serverMessage: '거래 내역을 찾을 수 없습니다.' }))
    const w = await mountDetail()
    expect(dlg().textContent).toContain('거래 내역을 찾을 수 없습니다.')
    expect(document.activeElement?.textContent?.trim()).toBe('닫기')
    expect(w.emitted('changed')?.[0]).toEqual(['missing'])
  })

  it('조회 실패는 [다시 시도]로 포커스하고 다시 누르면 다시 조회', async () => {
    vi.mocked(fetchTransaction).mockRejectedValueOnce(http(500, 'INTERNAL_ERROR')).mockResolvedValueOnce({ item: detail(), etag: '"3"' })
    await mountDetail()
    expect(dlg().textContent).toContain('거래 정보를 불러오지 못했습니다.')
    expect(dlg().textContent).toContain('오류 확인 번호: t-1')
    expect(document.activeElement?.textContent?.trim()).toBe('다시 시도')
    await press('다시 시도')
    expect(fetchTransaction).toHaveBeenCalledTimes(2)
    expect(btn('수정')).toBeTruthy()
  })

  it('수정 중 입력을 바꾸고 닫으면 확인 단계', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    const w = await mountDetail()
    await press('수정')
    await type('거래 내용', '저녁 식사')
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await flushPromises()
    expect(dlg().textContent).toContain('수정한 내용을 저장하지 않고 닫을까요?')
    expect(document.activeElement?.textContent?.trim()).toBe('계속 수정')
    await press('저장하지 않고 닫기')
    expect(w.emitted('close')).toHaveLength(1)
  })
})

describe('저장하지 않은 입력 보호(P7-11C2 M3)', () => {
  afterEach(() => vi.mocked(window.confirm).mockRestore())
  const LEAVE = '저장하지 않은 변경 내용이 있습니다. 이 화면을 나가시겠습니까?'
  /** 새로고침·탭 닫기 때 브라우저가 보내는 이벤트. 막았으면 true */
  function unloadBlocked(): boolean {
    const e = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(e)
    return e.defaultPrevented
  }
  async function mountInRoute(kind: 'create' | 'edit') {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    const props = { categories: CATS, categoriesFailed: false, today: TODAY }
    const Page = {
      render: () => (kind === 'create' ? h(TransactionCreateDialog, props) : h(TransactionDetailDialog, { ...props, transactionId: 7 })),
    }
    const r = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/transactions', component: Page },
        { path: '/:p(.*)*', component: { template: '<div />' } },
      ],
    })
    await r.push('/home')
    await r.push('/transactions')
    const w = mount({ template: '<RouterView />' }, { global: { plugins: [r] }, attachTo: document.body })
    mounted.push(w)
    await flushPromises()
    if (kind === 'edit') await press('수정')
    return r
  }

  it.each(['create', 'edit'] as const)('%s: 바꾼 내용이 없으면 묻지 않는다', async (kind) => {
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const r = await mountInRoute(kind)
    expect(unloadBlocked()).toBe(false)
    await r.push('/alerts')
    expect(r.currentRoute.value.path).toBe('/alerts')
    expect(ask).not.toHaveBeenCalled()
  })

  it.each(['create', 'edit'] as const)('%s: 바꾼 뒤 이동·뒤로 가기는 확인하고, 취소하면 입력이 남는다', async (kind) => {
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const r = await mountInRoute(kind)
    await type('거래 내용', '저녁 식사')
    expect(unloadBlocked()).toBe(true)
    await r.push('/alerts')
    r.back()
    await flushPromises()
    expect(ask.mock.calls).toEqual([[LEAVE], [LEAVE]])
    expect(r.currentRoute.value.path).toBe('/transactions')
    expect(input('거래 내용').value).toBe('저녁 식사')
    ask.mockReturnValue(true)
    await r.push('/alerts')
    expect(r.currentRoute.value.path).toBe('/alerts')
    expect(unloadBlocked()).toBe(false)
  })

  it('값을 원래대로 돌리면 묻지 않는다', async () => {
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const r = await mountInRoute('edit')
    await type('거래 내용', '저녁 식사')
    await type('거래 내용', '점심 식사')
    expect(unloadBlocked()).toBe(false)
    await r.push('/alerts')
    expect(ask).not.toHaveBeenCalled()
  })

  it('저장에 성공한 뒤에는 묻지 않는다', async () => {
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false)
    vi.mocked(updateTransaction).mockResolvedValue({ item: detail({ description: '저녁 식사', version: 4 }), etag: '"4"', possibleDuplicates: [] } as never)
    const r = await mountInRoute('edit')
    await type('거래 내용', '저녁 식사')
    await submitCreate()
    expect(unloadBlocked()).toBe(false)
    await r.push('/alerts')
    expect(ask).not.toHaveBeenCalled()
  })

  it.each(['/login', '/verify-required', '/maintenance'])('로그아웃·점검 같은 강제 이동(%s)은 막지 않는다', async (path) => {
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const r = await mountInRoute('edit')
    await type('거래 내용', '저녁 식사')
    await r.push(path)
    expect(r.currentRoute.value.path).toBe(path)
    expect(ask).not.toHaveBeenCalled()
  })
})

describe('수정 결과를 알 수 없을 때(P7-11C2 M4)', () => {
  async function uncertainEdit() {
    vi.mocked(fetchTransaction).mockResolvedValueOnce({ item: detail(), etag: '"3"' })
    vi.mocked(updateTransaction).mockRejectedValueOnce(new ApiError({ kind: 'timeout' }))
    const w = await mountDetail()
    await press('수정')
    await type('거래 내용', '저녁 식사')
    await submitCreate()
    expect(dlg().textContent).toContain('응답을 받지 못해 처리 결과를 확인할 수 없습니다.')
    expect(document.activeElement?.textContent?.trim()).toBe('최신 내용 불러오기')
    return w
  }

  it('지출 유형 변경의 결과를 몰라도 [최신 내용 불러오기]로 포커스하고, 다시 보내지 않고 조회만 한다', async () => {
    vi.mocked(fetchTransaction).mockResolvedValue({ item: detail(), etag: '"3"' })
    vi.mocked(confirmExpenseType).mockReset().mockRejectedValueOnce(new ApiError({ kind: 'timeout' }))
    await mountDetail()
    await press('지출 유형 변경')
    ;(dlg().querySelector('input[value="FIXED"]') as HTMLInputElement).click()
    await flushPromises()
    await submitCreate()
    expect(dlg().textContent).toContain('응답을 받지 못해 처리 결과를 확인할 수 없습니다.')
    expect(document.activeElement?.textContent?.trim()).toBe('최신 내용 불러오기')
    await press('최신 내용 불러오기')
    expect(fetchTransaction).toHaveBeenCalledTimes(2)
    expect(confirmExpenseType).toHaveBeenCalledTimes(1)
    expect(dlg().textContent).toContain('최신 내용을 불러왔습니다.')
  })

  it('최신 내용이 입력과 다르면 입력을 지우지 않고 비교해 보여 주며, 저절로 다시 보내지 않는다', async () => {
    const w = await uncertainEdit()
    vi.mocked(fetchTransaction).mockResolvedValueOnce({ item: detail({ version: 5, amount: 13_000 }), etag: '"5"' })
    await press('최신 내용 불러오기')
    expect(fetchTransaction).toHaveBeenCalledTimes(2)
    expect(updateTransaction).toHaveBeenCalledTimes(1)
    expect(dlg().textContent).toContain('저장된 내용이 입력한 내용과 다릅니다.')
    expect(dlg().querySelector('dl[aria-label="저장된 내용"]')?.textContent).toContain('13,000원')
    expect(dlg().textContent).not.toMatch(/저장했습니다|저장되지 않았습니다/)
    expect(input('거래 내용').value).toBe('저녁 식사')
    expect(w.emitted('changed')).toEqual([['updated']])
    // 다시 저장은 사용자가 눌렀을 때만, 확인한 최신 버전으로 보낸다.
    vi.mocked(updateTransaction).mockRejectedValueOnce(http(409, 'CONCURRENT_MODIFICATION'))
    await submitCreate()
    expect(updateTransaction).toHaveBeenCalledTimes(2)
    expect(vi.mocked(updateTransaction).mock.calls[1]).toContain('"5"')
  })

  it('[최신 내용으로 바꾸기]를 눌러야 입력을 바꾼다', async () => {
    await uncertainEdit()
    vi.mocked(fetchTransaction).mockResolvedValueOnce({ item: detail({ version: 5, description: '회식' }), etag: '"5"' })
    await press('최신 내용 불러오기')
    ;(dlg().querySelector('.txv-take') as HTMLButtonElement).click()
    await flushPromises()
    expect(input('거래 내용').value).toBe('회식')
    expect(updateTransaction).toHaveBeenCalledTimes(1)
  })

  it('최신 내용이 입력과 같으면 같다고만 알리고 성공으로 단정하지 않는다', async () => {
    await uncertainEdit()
    vi.mocked(fetchTransaction).mockResolvedValueOnce({ item: detail({ version: 4, description: '저녁 식사' }), etag: '"4"' })
    await press('최신 내용 불러오기')
    expect(dlg().textContent).toContain('저장된 내용이 입력한 내용과 같습니다.')
    expect(dlg().textContent).not.toMatch(/저장했습니다|수정했습니다/)
    expect(dlg().querySelector('.txv-take')).toBeNull()
  })

  it('조회 실패는 결과 불명과 따로 알리고 입력을 남기며, 다시 확인할 수 있다', async () => {
    await uncertainEdit()
    vi.mocked(fetchTransaction).mockRejectedValueOnce(http(500, 'INTERNAL_ERROR'))
    await press('최신 내용 불러오기')
    expect(dlg().textContent).toContain('응답을 받지 못해 처리 결과를 확인할 수 없습니다.')
    expect(dlg().textContent).toContain('최신 내용을 불러오지 못했습니다.')
    expect(input('거래 내용').value).toBe('저녁 식사')
    expect(document.activeElement?.textContent?.trim()).toBe('최신 내용 불러오기')
    expect(updateTransaction).toHaveBeenCalledTimes(1)
  })

  it('429면 대기 시간 동안 다시 조회하지 못한다', async () => {
    await uncertainEdit()
    vi.mocked(fetchTransaction).mockRejectedValueOnce(http(429, 'TOO_MANY_REQUESTS', { retryAfterSeconds: 30 }))
    await press('최신 내용 불러오기')
    expect(btn('최신 내용 불러오기')!.disabled).toBe(true)
    expect(dlg().textContent).toContain('최신 내용을 불러오지 못했습니다.')
    btn('최신 내용 불러오기')!.click()
    expect(fetchTransaction).toHaveBeenCalledTimes(2)
  })

  it('거래가 없으면 없다고 알리고 저장할 수 없다', async () => {
    await uncertainEdit()
    vi.mocked(fetchTransaction).mockRejectedValueOnce(http(404, 'RESOURCE_NOT_FOUND'))
    await press('최신 내용 불러오기')
    expect(dlg().textContent).toContain('서버 RESOURCE_NOT_FOUND')
    expect(btn('저장')).toBeUndefined()
    expect(updateTransaction).toHaveBeenCalledTimes(1)
  })

  it('연달아 눌러도 한 번만 조회한다', async () => {
    await uncertainEdit()
    const d = deferred<Awaited<ReturnType<typeof fetchTransaction>>>()
    vi.mocked(fetchTransaction).mockReturnValueOnce(d.promise)
    const b = btn('최신 내용 불러오기')!
    b.click()
    b.click()
    await flushPromises()
    expect(fetchTransaction).toHaveBeenCalledTimes(2)
    d.resolve({ item: detail({ version: 4 }), etag: '"4"' })
    await flushPromises()
  })
})
