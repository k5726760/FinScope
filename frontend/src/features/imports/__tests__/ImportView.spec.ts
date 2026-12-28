import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { SentBytes, UploadResult } from '@/api/endpoints/imports'
import type { ImportDetail } from '@/api/types'
import { advanceEpoch } from '@/app/session'
import { useAuthStore } from '@/stores/auth'
import ImportView from '../ImportView.vue'
import { POLL_INTERVAL_MS, POLL_LIMIT_MS } from '../useImportPolling'

vi.mock('@/api/endpoints/imports', () => ({
  uploadImport: vi.fn<typeof import('@/api/endpoints/imports').uploadImport>(),
  fetchImport: vi.fn<typeof import('@/api/endpoints/imports').fetchImport>(),
  fetchImportPage: vi.fn<typeof import('@/api/endpoints/imports').fetchImportPage>(),
}))
import { fetchImport, fetchImportPage, uploadImport } from '@/api/endpoints/imports'

function detail(over: Partial<ImportDetail> = {}): ImportDetail {
  return {
    importId: 12,
    sourceType: 'DOMESTIC_CARD',
    originalFilename: '카드.csv',
    status: 'COMPLETED',
    exchangeRate: null,
    totalRows: 806,
    insertedCount: 800,
    skippedDuplicateCount: 6,
    failedCount: 0,
    failedRows: [],
    periodStart: '2026-11-01',
    periodEnd: '2026-11-30',
    warnings: [],
    warningCount: 0,
    errorMessage: null,
    createdAt: '2026-12-23T10:00:00+09:00',
    completedAt: '2026-12-23T10:00:05+09:00',
    ...over,
  }
}

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((a, b) => {
    resolve = a
    reject = b
  })
  return { promise, resolve, reject }
}

let wrapper: VueWrapper

async function open() {
  setActivePinia(createPinia())
  useAuthStore().token = 'a.b.c'
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/transactions/import', component: ImportView },
      { path: '/:p(.*)*', component: { template: '<div />' } },
    ],
  })
  await router.push('/transactions/import')
  wrapper = mount({ template: '<RouterView />' }, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return router
}

async function pick(file: File = new File(['x'], '카드.csv', { lastModified: 1 })) {
  const input = wrapper.get('input[type="file"]')
  Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
  await input.trigger('change')
}

async function fill(type = 'DOMESTIC_CARD') {
  await wrapper.get(`input[value="${type}"]`).trigger('change')
  await pick()
}

const askUpload = async () => {
  await wrapper.get('form').trigger('submit')
  await flushPromises()
}
const confirmButton = () => document.querySelector<HTMLButtonElement>('.confirm__submit')
const dialogText = () => document.querySelector('[role="dialog"]')?.textContent ?? null
/** 업로드를 누르고, 확인 대화상자가 열리면 [업로드]로 보낸다(P7-11C2). 결과를 모르는 업로드의 [다시 시도]에는 대화상자가 없다. */
const submit = async () => {
  await askUpload()
  confirmButton()?.click()
  await flushPromises()
}
const button = (text: string) => wrapper.findAll('button').find((b) => b.text() === text)
const keyOf = (i: number) => vi.mocked(uploadImport).mock.calls[i]![1]
const accepted: UploadResult = { kind: 'accepted', importId: 12 }

beforeEach(() => {
  vi.mocked(uploadImport).mockReset().mockResolvedValue(accepted)
  vi.mocked(fetchImport).mockReset().mockResolvedValue(detail())
  vi.mocked(fetchImportPage).mockReset().mockResolvedValue({ items: [], nextCursor: null, hasNext: false })
})
afterEach(() => {
  wrapper.unmount()
  document.body.innerHTML = ''
  vi.restoreAllMocks()
  vi.useRealTimers()
})

describe('업로드 전 확인(P7-11C2)', () => {
  const rateInput = () => wrapper.get<HTMLInputElement>('input[name="exchangeRate"]')
  const spec = () => wrapper.get('.imp__rate').text()
  const LOCKED = '파일로 가져온 거래는 수정하거나 삭제할 수 없습니다. 단, 지출 유형은 변경할 수 있습니다.'
  async function typeRate(value: string) {
    await rateInput().trigger('focusin')
    await rateInput().setValue(value)
    await rateInput().trigger('focusout')
  }

  it('입력하는 동안에는 쉼표를 빼고, 마치면 넣는다. 소수는 자르지 않는다', async () => {
    await open()
    await fill('KAGGLE_SAMPLE')
    expect(spec()).toContain('적용 환율: 1 USD = 1,345원')
    expect(spec()).toContain('환산 예시: 10 USD = 13,450원')
    await rateInput().trigger('focusin')
    expect(rateInput().element.value).toBe('1345')
    await rateInput().setValue('1398.1234')
    await rateInput().trigger('focusout')
    expect(rateInput().element.value).toBe('1,398.1234')
    expect(spec()).toContain('환산 예시: 10 USD = 13,981원')
    await submit()
    expect(vi.mocked(uploadImport).mock.calls[0]![0].exchangeRate).toBe('1398.1234')
  })

  it('쉼표 위치가 틀리면 고치지 않고 오류로 알리며 보내지 않는다', async () => {
    await open()
    await fill('KAGGLE_SAMPLE')
    await typeRate('13,45')
    expect(rateInput().element.value).toBe('13,45')
    expect(spec()).toContain('환율은 0보다 큰 숫자로')
    expect(spec()).not.toContain('적용 환율: 1 USD')
    await askUpload()
    expect(dialogText()).toBeNull()
    expect(uploadImport).not.toHaveBeenCalled()
  })

  it('확인 전에는 보내지 않고, 취소하면 요청 없이 입력이 남고 포커스가 돌아온다', async () => {
    await open()
    await fill('KAGGLE_SAMPLE')
    await askUpload()
    for (const t of ['카드.csv', '달러 거래 내역', '1 USD = 1,345원', '10 USD = 13,450원', LOCKED]) expect(dialogText()).toContain(t)
    expect(document.querySelector('.confirm__check')).toBeNull()
    Array.from(document.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')).find((b) => b.textContent?.trim() === '취소')!.click()
    await flushPromises()
    expect(dialogText()).toBeNull()
    expect(uploadImport).not.toHaveBeenCalled()
    expect(rateInput().element.value).toBe('1,345')
    expect(document.activeElement).toBe(wrapper.get('.imp__submit').element)
  })

  it('국내 카드는 환율을 묻지 않는다', async () => {
    await open()
    await fill()
    await askUpload()
    expect(dialogText()).toContain('국내 카드 거래 내역')
    expect(dialogText()).toContain(LOCKED)
    expect(dialogText()).not.toMatch(/환율|USD/)
    confirmButton()!.click()
    await flushPromises()
    expect(vi.mocked(uploadImport).mock.calls[0]![0]).toMatchObject({ sourceType: 'DOMESTIC_CARD', exchangeRate: null })
  })

  it.each([
    ['1.345', '입력한 환율이 500원보다 낮습니다.'],
    ['13450', '입력한 환율이 3,000원보다 높습니다.'],
  ])('주의 기준 밖(%s)이면 확인란을 직접 선택하고 [업로드]를 눌러야 보낸다', async (rate, warning) => {
    await open()
    await fill('KAGGLE_SAMPLE')
    await typeRate(rate)
    expect(spec()).toContain(warning)
    await askUpload()
    expect(dialogText()).toContain(warning)
    confirmButton()!.click()
    await flushPromises()
    expect(uploadImport).not.toHaveBeenCalled()
    expect(dialogText()).toContain('환율을 확인한 뒤 선택해 주세요.')
    const check = document.querySelector<HTMLInputElement>('.confirm__check input')!
    expect(document.activeElement).toBe(check)
    check.click()
    await flushPromises()
    expect(uploadImport).not.toHaveBeenCalled()
    confirmButton()!.click()
    await flushPromises()
    expect(vi.mocked(uploadImport).mock.calls.map((c) => c[0].exchangeRate)).toEqual([rate])
  })

  it('[업로드]를 연달아 눌러도 한 번만 보낸다', async () => {
    vi.mocked(uploadImport).mockReturnValue(new Promise(() => {}))
    await open()
    await fill()
    await askUpload()
    const b = confirmButton()!
    b.click()
    b.click()
    await flushPromises()
    expect(uploadImport).toHaveBeenCalledTimes(1)
  })

  it('세션이 끝나면 확인 대화상자를 닫고 보내지 않는다', async () => {
    await open()
    await fill()
    await askUpload()
    advanceEpoch()
    await flushPromises()
    expect(dialogText()).toBeNull()
    expect(uploadImport).not.toHaveBeenCalled()
  })
})

describe('입력', () => {
  it('빈 입력은 보내지 않고 첫 오류로 포커스를 옮긴다', async () => {
    await open()
    await submit()
    expect(uploadImport).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('데이터 유형을 선택해 주세요.')
    expect(wrapper.text()).toContain('업로드할 CSV 파일을 선택해 주세요.')
    expect(document.activeElement?.getAttribute('name')).toBe('sourceType')
  })

  it('환율은 달러 거래 내역에서만 입력하고 기본값은 1,345(보낼 때는 쉼표 없음)', async () => {
    await open()
    const rate = () => wrapper.get<HTMLInputElement>('input[name="exchangeRate"]').element
    expect(rate().disabled).toBe(true)
    await fill('KAGGLE_SAMPLE')
    expect([rate().disabled, rate().value]).toEqual([false, '1,345'])
    await wrapper.get('input[value="DOMESTIC_CARD"]').trigger('change')
    expect([rate().disabled, rate().value]).toEqual([true, ''])
    await submit()
    expect(vi.mocked(uploadImport).mock.calls[0]![0]).toMatchObject({ sourceType: 'DOMESTIC_CARD', exchangeRate: null })
  })

  it('데이터 유형을 고르면 그 유형의 필수 항목만 서버 머리글과 같은 이름·순서로 안내한다', async () => {
    await open()
    expect(wrapper.find('.imp__spec').exists()).toBe(false)
    expect(wrapper.findAll('.imp__option').map((o) => o.text())).toEqual(['국내 카드 거래 내역', '달러 거래 내역'])
    const names = () => wrapper.findAll('.imp__columns li').map((li) => li.element.lastChild!.textContent!.trim())
    const expected = {
      DOMESTIC_CARD: ['이용일자', '카드명', '가맹점명', '이용금액', '업종', '취소여부'],
      KAGGLE_SAMPLE: ['Date', 'Description', 'Amount', 'Transaction Type', 'Category', 'Account Name'],
    }
    for (const type of ['DOMESTIC_CARD', 'KAGGLE_SAMPLE', 'DOMESTIC_CARD'] as const) {
      const radio = wrapper.get(`input[value="${type}"]`)
      await radio.trigger('change')
      expect(names()).toEqual(expected[type])
      expect(wrapper.get('.imp__spec').text()).toContain('필수 항목을 아래 순서대로 입력해 주세요. 아래 항목만 포함해 주세요.')
      expect(radio.attributes('aria-describedby')).toBe(wrapper.get('.imp__spec').attributes('id'))
      expect(wrapper.text()).toContain(type === 'KAGGLE_SAMPLE' ? '달러 금액을 원화로 환산할 때 사용합니다.' : '달러 거래 내역을 업로드할 때 입력합니다.')
    }
    expect(wrapper.text()).toContain('적용 환율 (1달러당 원화 금액)')
    expect(wrapper.text()).not.toContain('캐글')
  })

  it('이름이 바뀌어도 서버에는 같은 값을 보낸다', async () => {
    await open()
    await fill('KAGGLE_SAMPLE')
    await submit()
    expect(vi.mocked(uploadImport).mock.calls[0]![0]).toMatchObject({ sourceType: 'KAGGLE_SAMPLE', exchangeRate: '1345' })
  })

  it('파일 형식 오류는 고르는 즉시 파일 아래에 보여 주고 바꾸면 사라진다', async () => {
    await open()
    await pick(new File(['x'], 'a.xlsx'))
    expect(wrapper.text()).toContain('CSV(.csv) 파일만 업로드할 수 있습니다.')
    expect(wrapper.get('input[type="file"]').attributes('aria-invalid')).toBe('true')
    await pick()
    expect(wrapper.text()).not.toContain('CSV(.csv) 파일만 업로드할 수 있습니다.')
  })

  it('끌어다 놓기: 한 개는 선택, 여러 개는 오류', async () => {
    await open()
    const drop = (files: File[]) => wrapper.get('.imp__drop').trigger('drop', { dataTransfer: { types: ['Files'], files } })
    await drop([new File(['x'], '하나.csv')])
    expect(wrapper.text()).toContain('하나.csv')
    await drop([new File(['x'], 'a.csv'), new File(['x'], 'b.csv')])
    expect(wrapper.text()).toContain('파일은 한 번에 1개만 올릴 수 있습니다.')
  })

  it('정상 파일을 고른 뒤 여러 개를 놓으면 이전 파일을 보내지 않고, 키도 만들지 않으며, 다시 고르면 보낸다', async () => {
    const uuid = vi.spyOn(crypto, 'randomUUID')
    await open()
    await fill()
    await wrapper.get('.imp__drop').trigger('drop', { dataTransfer: { types: ['Files'], files: [new File(['x'], 'a.csv'), new File(['x'], 'b.csv')] } })
    await submit()
    await submit()
    expect(uploadImport).not.toHaveBeenCalled()
    expect(wrapper.get('.imp__file').text()).not.toContain('카드.csv')
    expect(uuid).not.toHaveBeenCalled()
    expect(wrapper.get('.imp__file').text()).toContain('파일은 한 번에 1개만 올릴 수 있습니다.')
    expect(document.activeElement).toBe(wrapper.get('input[type="file"]').element)
    await pick()
    expect(wrapper.find('.imp__error').exists()).toBe(false)
    await submit()
    expect(uploadImport).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['확장자', () => new File(['x'], 'a.xlsx')],
    ['빈 파일', () => new File([], 'a.csv')],
    ['크기', () => Object.defineProperty(new File(['x'], 'a.csv'), 'size', { value: 10 * 1024 * 1024 + 1 })],
    ['이름 길이', () => new File(['x'], `${'가'.repeat(252)}.csv`)],
  ])('정상 파일을 고른 뒤 잘못된 파일(%s)을 놓으면 보내지 않고 키도 만들지 않는다', async (_, make) => {
    const uuid = vi.spyOn(crypto, 'randomUUID')
    await open()
    await fill()
    await wrapper.get('.imp__drop').trigger('drop', { dataTransfer: { types: ['Files'], files: [make()] } })
    await submit()
    expect(wrapper.find('.imp__file .imp__error').exists()).toBe(true)
    expect(uploadImport).not.toHaveBeenCalled()
    expect(uuid).not.toHaveBeenCalled()
  })
})

describe('전송', () => {
  it('실제 전송 바이트만 진행률로 보이고, 다 보내면 진행률 없이 접수를 기다린다', async () => {
    const d = deferred<UploadResult>()
    let onSent!: (s: SentBytes) => void
    vi.mocked(uploadImport).mockImplementation((_i, _k, o) => {
      onSent = o!.onSent!
      return d.promise
    })
    await open()
    await fill()
    await submit()
    expect(wrapper.text()).toContain('파일을 보내고 있습니다.')
    expect(wrapper.find('[role="progressbar"]').exists()).toBe(false)
    onSent({ loaded: 512, total: 2048 })
    await flushPromises()
    expect(wrapper.get('[role="progressbar"]').attributes('aria-valuenow')).toBe('25')
    onSent({ loaded: 2048, total: 2048 })
    await flushPromises()
    expect(wrapper.text()).toContain('파일을 모두 보냈습니다.')
    expect(wrapper.find('[role="progressbar"]').exists()).toBe(false)
    await submit()
    expect(uploadImport).toHaveBeenCalledTimes(1)
    d.resolve(accepted)
    await flushPromises()
    expect(wrapper.get('h2').text()).toBe('파일을 접수했습니다.')
    expect(document.activeElement).toBe(wrapper.get('h2').element)
  })

  it('전체 크기를 모르면 비율을 만들지 않는다', async () => {
    vi.mocked(uploadImport).mockImplementation((_i, _k, o) => {
      o!.onSent!({ loaded: 2048, total: null })
      return new Promise(() => {})
    })
    await open()
    await fill()
    await submit()
    expect(wrapper.find('[role="progressbar"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('2KB')
    expect(wrapper.text()).not.toContain('%')
  })

  it('응답 없음은 같은 키로, 서버가 거부한 뒤에는 새 키로 다시 보낸다', async () => {
    vi.mocked(uploadImport)
      .mockRejectedValueOnce(new ApiError({ kind: 'network' }))
      .mockRejectedValueOnce(new ApiError({ kind: 'http', status: 409, code: 'IMPORT_IN_PROGRESS' }))
    await open()
    await fill()
    await submit()
    expect(wrapper.get('[role="alert"]').text()).toContain('업로드 결과를 확인하지 못했습니다.')
    expect(button('다시 시도')).toBeTruthy()
    await submit()
    expect(keyOf(1)).toBe(keyOf(0))
    expect(wrapper.get('[role="alert"]').text()).toContain('처리 중인 다른 업로드가 있습니다.')
    await submit()
    expect(keyOf(2)).not.toBe(keyOf(1))
  })

  it('응답 없음 뒤에 입력을 바꾸면 새 키', async () => {
    vi.mocked(uploadImport).mockRejectedValueOnce(new ApiError({ kind: 'timeout' }))
    await open()
    await fill()
    await submit()
    await pick(new File(['yy'], '다른.csv'))
    expect(button('다시 시도')).toBeUndefined()
    await submit()
    expect(keyOf(1)).not.toBe(keyOf(0))
  })

  it('서버의 파일 오류는 파일 아래에 표시하고 포커스를 옮긴다', async () => {
    vi.mocked(uploadImport).mockRejectedValue(new ApiError({ kind: 'http', status: 400, code: 'INVALID_FILE_FORMAT', serverMessage: '형식이 일치하지 않습니다.' }))
    await open()
    await fill()
    await submit()
    expect(wrapper.get('.imp__file').text()).toContain('형식이 일치하지 않습니다.')
    expect(document.activeElement).toBe(wrapper.get('input[type="file"]').element)
  })

  it('429는 Retry-After 동안 보내지 못한다', async () => {
    vi.useFakeTimers()
    vi.mocked(uploadImport).mockRejectedValueOnce(new ApiError({ kind: 'http', status: 429, code: 'TOO_MANY_REQUESTS', retryAfterSeconds: 15 }))
    await open()
    await fill()
    await submit()
    expect(button('업로드')!.attributes('disabled')).toBeDefined()
    await submit()
    expect(uploadImport).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(15_000)
    expect(button('업로드')!.attributes('disabled')).toBeUndefined()
  })

  it('전송 중 화면을 나가려 하면 확인하고, 나가면 전송을 취소한다', async () => {
    vi.mocked(uploadImport).mockReturnValue(new Promise(() => {}))
    const router = await open()
    await fill()
    await submit()
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false)
    await router.push('/transactions')
    expect(router.currentRoute.value.path).toBe('/transactions/import')
    confirm.mockReturnValue(true)
    await router.push('/transactions')
    expect(router.currentRoute.value.path).toBe('/transactions')
    expect(vi.mocked(uploadImport).mock.calls[0]![2]!.signal!.aborted).toBe(true)
  })
})

describe('처리 상태와 결과', () => {
  async function run(...replies: ImportDetail[]) {
    vi.useFakeTimers()
    for (const r of replies) vi.mocked(fetchImport).mockResolvedValueOnce(r)
    const router = await open()
    await fill()
    await submit()
    return router
  }
  const tick = () => vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)

  it('접수 → 처리 중(진행률 없음) → 완료를 다른 문장으로 보여 준다', async () => {
    await run(detail({ status: 'PROCESSING', totalRows: null, insertedCount: 0 }), detail())
    expect(wrapper.get('h2').text()).toBe('파일을 접수했습니다.')
    await tick()
    expect(wrapper.get('h2').text()).toBe('파일을 처리하고 있습니다.')
    expect(wrapper.find('[role="progressbar"]').exists()).toBe(false)
    expect(wrapper.text()).not.toMatch(/\d%/)
    await tick()
    expect(wrapper.get('h2').text()).toBe('거래 800건을 저장했습니다.')
    expect(wrapper.get('a[href="/transactions"]').text()).toBe('거래 내역 보기')
    expect(wrapper.get('[role="status"]').text()).toBe('거래 800건을 저장했습니다.')
  })

  it('일부 실패: 10건만 보이고 펼치면 전부, 행 번호는 머리글을 뺀 순서라고 알린다', async () => {
    const failedRows = Array.from({ length: 12 }, (_, i) => ({ row: i + 5, reason: 'INVALID_DATE' }))
    await run(detail({ insertedCount: 788, failedCount: 12, failedRows }))
    await tick()
    expect(wrapper.text()).toContain('오류가 있는 12개 행을 건너뛰었습니다.')
    expect(wrapper.findAll('tbody tr')).toHaveLength(10)
    expect(wrapper.get('tbody tr').text()).toBe('5번째날짜 형식이 올바르지 않습니다.')
    expect(wrapper.text()).toContain('첫 줄 머리글을 뺀 데이터 순서')
    await button('나머지 2건 보기')!.trigger('click')
    expect(wrapper.findAll('tbody tr')).toHaveLength(12)
    expect(button('접기')!.attributes('aria-expanded')).toBe('true')
  })

  it('일부 실패·경고 건수를 제목 바로 아래에 따로 보여 주고 함께 알린다', async () => {
    await run(detail({ insertedCount: 788, failedCount: 1204, failedRows: [], warningCount: 3, warnings: [] }))
    await tick()
    expect(wrapper.get('h2').text()).toBe('거래 788건을 저장했습니다.')
    expect(wrapper.findAll('.imp__state .imp__notices li').map((n) => n.text())).toEqual(['오류로 건너뛴 행 1,204개', '확인이 필요한 항목 3건'])
    expect(wrapper.get('[role="status"]').text()).toBe('거래 788건을 저장했습니다. 오류로 건너뛴 행 1,204개 확인이 필요한 항목 3건')
  })

  it.each<[string, Partial<ImportDetail>, string, string[]]>([
    ['정상 완료', {}, '거래 800건을 저장했습니다.', []],
    ['경고만', { warningCount: 2 }, '거래 800건을 저장했습니다.', ['확인이 필요한 항목 2건']],
    ['저장 0건·일부 실패', { insertedCount: 0, failedCount: 1 }, '새로 저장한 거래가 없습니다.', ['오류로 건너뛴 행 1개']],
    ['전체 실패', { status: 'FAILED', insertedCount: 0, failedCount: 28, errorMessage: 'FAILURE_RATE_EXCEEDED' }, '거래를 저장하지 못했습니다.', []],
  ])('건수 안내: %s', async (_, over, title, notices) => {
    await run(detail(over))
    await tick()
    expect(wrapper.get('h2').text()).toBe(title)
    expect(wrapper.findAll('.imp__notices li').map((n) => n.text())).toEqual(notices)
  })

  it('100건을 넘으면 서버가 준 만큼만 보인다고 알린다', async () => {
    const failedRows = Array.from({ length: 100 }, (_, i) => ({ row: i + 1, reason: 'INVALID_DATE' }))
    await run(detail({ failedCount: 1204, failedRows }))
    await tick()
    expect(wrapper.text()).toContain('전체 1,204건 중 앞의 100건만 볼 수 있습니다.')
  })

  it('경고는 저장된 거래라는 안내와 함께 보여 준다', async () => {
    await run(detail({ warningCount: 1, warnings: [{ type: 'POSSIBLE_MANUAL_DUPLICATE', row: 52, reason: null }] }))
    await tick()
    expect(wrapper.text()).toContain('확인이 필요한 항목이 1건 있습니다.')
    expect(wrapper.text()).toContain('거래는 저장되었습니다.')
    expect(wrapper.text()).toContain('직접 등록한 거래와 중복일 수 있습니다.')
  })

  it.each(['AMOUNT_MISMATCH', 'ORIGINAL_NOT_FOUND', 'ALREADY_REFUNDED'])('환불을 연결하지 못하면(%s) 연결 조건을 보장 없이 안내한다', async (reason) => {
    await run(detail({ warningCount: 1, warnings: [{ type: 'REFUND_UNMATCHED', row: 61, reason }] }))
    await tick()
    const help = wrapper.get('.result__refund')
    expect(help.findAll('li').map((li) => li.text())).toEqual([
      '환불 거래와 카드, 가맹점, 금액이 같은 지출',
      '환불일 당일을 포함해 이전 90일 이내의 거래',
      '직접 등록하지 않고 CSV 파일로 저장한 거래',
      '다른 환불 거래와 연결되지 않은 거래',
    ])
    expect(help.text()).toContain('아래 조건을 모두 충족하는 원거래가 있어야 연결할 수 있습니다.')
    expect(help.text()).toContain('원거래 금액은 지출에서 제외되지 않습니다.')
    expect(wrapper.text()).not.toContain('자동으로 연결됩니다')
  })

  it('환불 경고가 없으면 연결 조건을 보여 주지 않는다', async () => {
    await run(detail({ warningCount: 1, warnings: [{ type: 'POSSIBLE_MANUAL_DUPLICATE', row: 52, reason: null }] }))
    await tick()
    expect(wrapper.find('.result__refund').exists()).toBe(false)
  })

  it('FAILED만 실패로 보여 주고 다시 업로드할 수 있다', async () => {
    await run(detail({ status: 'FAILED', insertedCount: 0, totalRows: 40, failedCount: 28, failedRows: [{ row: 1, reason: 'INVALID_AMOUNT' }], errorMessage: 'FAILURE_RATE_EXCEEDED', periodStart: null, periodEnd: null }))
    await tick()
    expect(wrapper.get('h2').text()).toBe('거래를 저장하지 못했습니다.')
    expect(wrapper.text()).toContain('절반을 넘어')
    expect(wrapper.text()).not.toContain('건너뛰었습니다')
    await button('다시 업로드')!.trigger('click')
    await flushPromises()
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.text()).toContain('선택한 파일이 없습니다.')
  })

  it('모두 중복이면 새로 저장한 거래가 없다고 알린다', async () => {
    await run(detail({ insertedCount: 0, skippedDuplicateCount: 806 }))
    await tick()
    expect(wrapper.get('h2').text()).toBe('새로 저장한 거래가 없습니다.')
  })

  it('이미 가져온 파일은 이전 결과를 한 번 불러와 보여 준다', async () => {
    vi.mocked(uploadImport).mockResolvedValue({ kind: 'duplicate', importId: 7 })
    await run()
    expect(vi.mocked(fetchImport).mock.calls.map((c) => c[0])).toEqual([7])
    expect(wrapper.get('h2').text()).toBe('이미 가져온 파일입니다.')
    expect(wrapper.text()).toContain('이번에는 새로 저장하지 않았습니다.')
    expect(wrapper.text()).not.toContain('저장했습니다.')
  })

  it('5분이 지나면 실패라고 하지 않고 [다시 확인]을 준다', async () => {
    vi.mocked(fetchImport).mockResolvedValue(detail({ status: 'PROCESSING' }))
    await run()
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect(wrapper.get('h2').text()).toBe('처리에 시간이 걸리고 있습니다.')
    expect(wrapper.text()).toContain('업로드가 실패한 것은 아닙니다.')
    expect(wrapper.text()).not.toContain('저장하지 못했습니다')
    vi.mocked(fetchImport).mockResolvedValue(detail())
    const recheck = button('다시 확인')!
    ;(recheck.element as HTMLElement).focus()
    await recheck.trigger('click')
    await flushPromises()
    expect(wrapper.get('h2').text()).toBe('거래 800건을 저장했습니다.')
    expect(document.activeElement).toBe(wrapper.get('h2').element)
  })

  it('[다시 확인]이 503으로 비활성이 되면 포커스를 제목으로 옮긴다', async () => {
    vi.mocked(fetchImport).mockRejectedValueOnce(new ApiError({ kind: 'http', status: 400, code: 'INVALID_REQUEST' }))
    await run()
    await tick()
    expect(wrapper.get('h2').text()).toBe('처리 상태를 확인하지 못했습니다.')
    vi.mocked(fetchImport).mockRejectedValueOnce(new ApiError({ kind: 'http', status: 503, code: 'SERVICE_STATUS_UNAVAILABLE', serverMessage: 'm', retryAfterSeconds: 10 }))
    const recheck = button('다시 확인')!
    ;(recheck.element as HTMLElement).focus()
    await recheck.trigger('click')
    await flushPromises()
    expect(button('다시 확인')!.attributes('disabled')).toBeDefined()
    expect(document.activeElement).toBe(wrapper.get('h2').element)
  })

  it('화면을 나가면 더 확인하지 않는다', async () => {
    vi.mocked(fetchImport).mockResolvedValue(detail({ status: 'PROCESSING' }))
    const router = await run()
    await tick()
    await router.push('/transactions')
    const n = vi.mocked(fetchImport).mock.calls.length
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect(vi.mocked(fetchImport).mock.calls.length).toBe(n)
  })

  it('세션이 바뀌면 결과와 고른 파일을 비운다', async () => {
    await run(detail())
    await tick()
    advanceEpoch()
    await flushPromises()
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('카드.csv')
  })
})
