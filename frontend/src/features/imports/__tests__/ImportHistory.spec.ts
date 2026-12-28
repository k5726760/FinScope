import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { CursorPage, ImportDetail, ImportSummary } from '@/api/types'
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

function summary(importId: number, over: Partial<ImportSummary> = {}): ImportSummary {
  return {
    importId,
    sourceType: 'DOMESTIC_CARD',
    originalFilename: `카드${importId}.csv`,
    status: 'COMPLETED',
    exchangeRate: null,
    totalRows: 806,
    insertedCount: 800,
    skippedDuplicateCount: 6,
    failedCount: 0,
    periodStart: '2026-11-01',
    periodEnd: '2026-11-30',
    warningCount: 0,
    errorMessage: null,
    createdAt: '2026-12-23T10:00:00+09:00',
    completedAt: '2026-12-23T10:00:05+09:00',
    ...over,
  }
}
const detail = (importId: number, over: Partial<ImportDetail> = {}): ImportDetail => ({ ...summary(importId), failedRows: [], warnings: [], ...over })
const page = (items: ImportSummary[], nextCursor: string | null = null): CursorPage<ImportSummary> => ({ items, nextCursor, hasNext: nextCursor !== null })
const processing = (id: number) => summary(id, { status: 'PROCESSING', totalRows: null, insertedCount: 0, skippedDuplicateCount: 0, completedAt: null })
const http = (status: number, code: string, retryAfterSeconds: number | null = null) => new ApiError({ kind: 'http', status, code, serverMessage: '서버 문구', retryAfterSeconds })

function deferred<T>() {
  let resolve!: (v: T) => void
  const promise = new Promise<T>((a) => (resolve = a))
  return { promise, resolve }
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

const ids = () => wrapper.findAll('[data-import]').map((b) => Number(b.attributes('data-import')))
const item = (id: number) => wrapper.get(`[data-import="${id}"]`)
const button = (text: string) => wrapper.findAll('button').find((b) => b.text() === text)
const title = () => wrapper.get('.imp__track-title').text()
const listCalls = () => vi.mocked(fetchImportPage).mock.calls.length
const detailCalls = () => vi.mocked(fetchImport).mock.calls.map((c) => c[0])

async function press(text: string) {
  const b = button(text)!
  ;(b.element as HTMLElement).focus()
  await b.trigger('click')
  await flushPromises()
}

async function pickFile() {
  await wrapper.get('input[value="DOMESTIC_CARD"]').trigger('change')
  const input = wrapper.get('input[type="file"]')
  Object.defineProperty(input.element, 'files', { value: [new File(['x'], '새파일.csv', { lastModified: 1 })], configurable: true })
  await input.trigger('change')
}

/** 업로드를 누르고, 확인 대화상자가 열리면 [업로드]로 보낸다(P7-11C2). 결과를 모르는 업로드의 [다시 시도]에는 대화상자가 없다. */
async function submit() {
  await wrapper.get('form').trigger('submit')
  document.querySelector<HTMLButtonElement>('.confirm__submit')?.click()
}

beforeEach(() => {
  vi.mocked(uploadImport).mockReset().mockResolvedValue({ kind: 'accepted', importId: 50 })
  vi.mocked(fetchImport).mockReset().mockImplementation(async (id) => detail(id))
  vi.mocked(fetchImportPage).mockReset().mockResolvedValue(page([summary(3), summary(2), summary(1)]))
})
afterEach(() => {
  wrapper.unmount()
  document.body.innerHTML = ''
  vi.restoreAllMocks()
  vi.useRealTimers()
})

describe('이력 목록', () => {
  it('업로드 폼 아래에 서버 순서 그대로 보여 주고, 끝난 이력만 있으면 상태를 확인하지 않는다', async () => {
    await open()
    expect(ids()).toEqual([3, 2, 1])
    expect(item(3).text()).toContain('카드3.csv')
    expect(item(3).text()).toContain('2026.12.23 10:00')
    expect(item(3).text()).toContain('저장 800건')
    expect(wrapper.find('form').exists()).toBe(true)
    expect(fetchImport).not.toHaveBeenCalled()
  })

  it('이력이 없으면 없다고 알린다', async () => {
    vi.mocked(fetchImportPage).mockResolvedValue(page([]))
    await open()
    expect(wrapper.text()).toContain('업로드 이력이 없습니다.')
    expect(button('더 보기')).toBeUndefined()
  })

  it('불러오는 동안 빈 이력이라고 하지 않는다', async () => {
    vi.mocked(fetchImportPage).mockReturnValue(new Promise(() => {}))
    await open()
    expect(wrapper.text()).toContain('업로드 이력을 불러오고 있습니다.')
    expect(wrapper.text()).not.toContain('업로드 이력이 없습니다.')
  })

  it('다음 쪽은 커서로 이어 받고, 겹친 항목은 한 번만 보이며, 연달아 눌러도 한 번만 요청한다', async () => {
    vi.mocked(fetchImportPage).mockResolvedValueOnce(page([summary(5), summary(4)], 'c1'))
    await open()
    vi.mocked(fetchImportPage).mockResolvedValue(page([summary(4), summary(3)]))
    const more = button('더 보기')!
    ;(more.element as HTMLElement).focus()
    void more.trigger('click')
    void more.trigger('click')
    await flushPromises()
    expect(vi.mocked(fetchImportPage).mock.calls.map((c) => c[0])).toEqual([null, 'c1'])
    expect(ids()).toEqual([5, 4, 3])
    expect(button('더 보기')).toBeUndefined()
    expect(document.activeElement).toBe(item(3).element)
  })

  it('첫 조회 실패는 [다시 시도]로 다시 받고, 업로드 폼은 그대로 쓸 수 있다', async () => {
    vi.mocked(fetchImportPage).mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    await open()
    expect(wrapper.get('.hist [role="alert"]').text()).toContain('업로드 이력을 불러오지 못했습니다.')
    expect(wrapper.find('form').exists()).toBe(true)
    await press('다시 시도')
    expect(ids()).toEqual([3, 2, 1])
    expect(document.activeElement?.textContent).toBe('업로드 이력')
  })

  it('다음 쪽 실패는 받은 목록을 남기고 같은 커서로 다시 받는다', async () => {
    vi.mocked(fetchImportPage).mockResolvedValueOnce(page([summary(5)], 'c1'))
    await open()
    vi.mocked(fetchImportPage).mockRejectedValueOnce(http(500, 'INTERNAL_ERROR'))
    await press('더 보기')
    expect(ids()).toEqual([5])
    expect(wrapper.text()).toContain('다음 이력을 불러오지 못했습니다.')
    vi.mocked(fetchImportPage).mockResolvedValueOnce(page([summary(4)]))
    await press('다시 시도')
    expect(vi.mocked(fetchImportPage).mock.calls.map((c) => c[0])).toEqual([null, 'c1', 'c1'])
    expect(ids()).toEqual([5, 4])
  })

  it('새로고침이 실패해도 받은 목록은 남는다', async () => {
    await open()
    vi.mocked(fetchImportPage).mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    await press('새로고침')
    expect(wrapper.text()).toContain('업로드 이력을 불러오지 못했습니다.')
    expect(ids()).toEqual([3, 2, 1])
  })

  it.each([
    [429, 'TOO_MANY_REQUESTS'],
    [503, 'SERVICE_STATUS_UNAVAILABLE'],
  ])('%i은 대기 시간이 끝날 때까지 요청하지 않고, 끝나도 저절로 요청하지 않는다', async (status, code) => {
    vi.useFakeTimers()
    vi.mocked(fetchImportPage).mockRejectedValueOnce(http(status, code, 10))
    await open()
    expect(button('다시 시도')!.attributes('disabled')).toBeDefined()
    // 업로드의 [다시 시도]와 구분되는 이름(P7-11C2 R8)
    expect(button('다시 시도')!.attributes('aria-label')).toBe('다시 시도, 업로드 이력을 불러오지 못했습니다.')
    await button('다시 시도')!.trigger('click')
    await vi.advanceTimersByTimeAsync(9_000)
    expect(listCalls()).toBe(1)
    await vi.advanceTimersByTimeAsync(2_000)
    expect(listCalls()).toBe(1)
    await press('다시 시도')
    expect(listCalls()).toBe(2)
    expect(ids()).toEqual([3, 2, 1])
  })
})

describe('이력에서 결과 보기', () => {
  it('저장된 결과를 조회만 하고, 돌아오면 작성하던 입력과 포커스가 그대로다', async () => {
    const reply = deferred<ImportDetail>()
    vi.mocked(fetchImport).mockReturnValueOnce(reply.promise)
    await open()
    await pickFile()
    await item(2).trigger('click')
    expect(title()).toBe('업로드 결과를 불러오고 있습니다.')
    reply.resolve(detail(2))
    await flushPromises()
    expect(title()).toBe('거래 800건을 저장했습니다.')
    expect(wrapper.text()).not.toContain('새파일.csv')
    expect(item(2).attributes('aria-current')).toBe('true')
    expect(document.activeElement).toBe(wrapper.get('.imp__track-title').element)
    expect([detailCalls(), vi.mocked(uploadImport).mock.calls.length]).toEqual([[2], 0])
    await press('업로드 화면으로')
    expect(wrapper.get('form').text()).toContain('새파일.csv')
    expect(document.activeElement).toBe(item(2).element)
    expect(item(2).attributes('aria-current')).toBeUndefined()
  })

  it.each<[string, Partial<ImportDetail>, string, string]>([
    ['일부 실패', { failedCount: 12, insertedCount: 788, failedRows: [{ row: 17, reason: 'INVALID_DATE' }] }, '거래 788건을 저장했습니다.', '17번째'],
    ['경고', { warningCount: 1, warnings: [{ type: 'POSSIBLE_MANUAL_DUPLICATE', row: 52, reason: null }] }, '거래 800건을 저장했습니다.', '52번째'],
    ['모두 중복', { insertedCount: 0, skippedDuplicateCount: 806 }, '새로 저장한 거래가 없습니다.', '모두 이미 저장되어'],
    ['전체 실패', { status: 'FAILED', insertedCount: 0, failedCount: 28, errorMessage: 'FAILURE_RATE_EXCEEDED' }, '거래를 저장하지 못했습니다.', '절반을 넘어'],
  ])('%s 결과를 같은 결과 화면으로 구분한다', async (_n, over, heading, text) => {
    vi.mocked(fetchImport).mockResolvedValue(detail(2, over))
    await open()
    await item(2).trigger('click')
    await flushPromises()
    expect(title()).toBe(heading)
    expect(wrapper.get('.imp__track').text()).toContain(text)
    expect(button('업로드 화면으로')).toBeDefined()
  })

  it('보고 있는 업로드를 다시 눌러도 요청하지 않고, 다른 업로드로 바로 바꿀 수 있다', async () => {
    await open()
    await item(2).trigger('click')
    await flushPromises()
    await item(2).trigger('click')
    await flushPromises()
    expect(detailCalls()).toEqual([2])
    await item(1).trigger('click')
    await flushPromises()
    expect(detailCalls()).toEqual([2, 1])
    expect(wrapper.get('.imp__track').text()).toContain('카드1.csv')
  })

  it('빨리 바꿔 누르면 늦게 온 이전 결과는 버린다', async () => {
    const late = deferred<ImportDetail>()
    vi.mocked(fetchImport).mockReturnValueOnce(late.promise)
    await open()
    await item(2).trigger('click')
    await item(1).trigger('click')
    await flushPromises()
    late.resolve(detail(2, { originalFilename: '늦은결과.csv' }))
    await flushPromises()
    expect(wrapper.text()).not.toContain('늦은결과.csv')
    expect(wrapper.get('.imp__track').text()).toContain('카드1.csv')
  })

  it('결과 조회 실패는 업로드 실패로 말하지 않고 다시 확인할 수 있다', async () => {
    vi.mocked(fetchImport).mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    await open()
    await item(2).trigger('click')
    await flushPromises()
    expect(title()).toBe('업로드 결과를 불러오지 못했습니다.')
    expect(wrapper.text()).not.toContain('저장하지 못했습니다')
    await press('다시 확인')
    expect(title()).toBe('거래 800건을 저장했습니다.')
  })

  it('파일을 보내는 중에는 이력을 열지 않는다', async () => {
    vi.mocked(uploadImport).mockReturnValue(new Promise(() => {}))
    await open()
    await pickFile()
    await submit()
    expect(item(2).attributes('disabled')).toBeDefined()
    await item(2).trigger('click')
    expect(fetchImport).not.toHaveBeenCalled()
  })
})

describe('다시 들어왔을 때 이어 보기', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.mocked(fetchImportPage).mockResolvedValue(page([processing(4), summary(3)]))
    vi.mocked(fetchImport).mockResolvedValue({ ...processing(4), failedRows: [], warnings: [] })
  })

  it('처리 중인 업로드의 상태만 2초마다 확인하고, 파일은 다시 보내지 않으며, 끝나면 이력도 바뀐다', async () => {
    await open()
    expect(title()).toBe('파일을 처리하고 있습니다.')
    expect(wrapper.find('[role="progressbar"]').exists()).toBe(false)
    expect(detailCalls()).toEqual([4])
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(detailCalls()).toEqual([4, 4])
    vi.mocked(fetchImport).mockResolvedValue(detail(4))
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(title()).toBe('거래 800건을 저장했습니다.')
    expect(item(4).text()).toContain('완료')
    expect(listCalls()).toBe(1)
    expect(uploadImport).not.toHaveBeenCalled()
  })

  it('이어 볼 때도 5분이 지나면 자동 확인만 멈춘다', async () => {
    await open()
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect(title()).toBe('처리에 시간이 걸리고 있습니다.')
    const n = detailCalls().length
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect(detailCalls()).toHaveLength(n)
    expect(button('다시 확인')).toBeDefined()
  })

  it('화면을 나갔다 오면 확인을 멈췄다가 하나만 다시 시작한다', async () => {
    const router = await open()
    await router.push('/transactions')
    const n = detailCalls().length
    await vi.advanceTimersByTimeAsync(10 * POLL_INTERVAL_MS)
    expect(detailCalls()).toHaveLength(n)
    await router.push('/transactions/import')
    await vi.advanceTimersByTimeAsync(0)
    expect(title()).toBe('파일을 처리하고 있습니다.')
    await vi.advanceTimersByTimeAsync(3 * POLL_INTERVAL_MS)
    expect(detailCalls()).toHaveLength(n + 1 + 3)
    expect(uploadImport).not.toHaveBeenCalled()
  })

  it('이력이 늦게 왔을 때 이미 입력을 시작했으면 화면을 바꾸지 않는다', async () => {
    const late = deferred<CursorPage<ImportSummary>>()
    vi.mocked(fetchImportPage).mockReturnValue(late.promise)
    await open()
    await pickFile()
    late.resolve(page([processing(4)]))
    await flushPromises()
    expect(wrapper.get('form').text()).toContain('새파일.csv')
    expect(item(4).text()).toContain('처리 중')
    expect(fetchImport).not.toHaveBeenCalled()
  })

  it('처리 중인 업로드에서 돌아가면 확인을 멈추고, 다시 누르면 이어 본다', async () => {
    await open()
    await press('업로드 화면으로')
    const n = detailCalls().length
    await vi.advanceTimersByTimeAsync(5 * POLL_INTERVAL_MS)
    expect(detailCalls()).toHaveLength(n)
    await item(4).trigger('click')
    await flushPromises()
    expect(title()).toBe('파일을 처리하고 있습니다.')
    expect(detailCalls()).toHaveLength(n + 1)
  })
})

describe('업로드와 이력', () => {
  it('새로 올린 업로드는 접수 뒤 목록을 한 번만 다시 받아 맨 위에 나타나며, 돌아가면 이전 파일이 남지 않는다', async () => {
    vi.useFakeTimers()
    await open()
    await pickFile()
    await submit()
    await flushPromises()
    expect(wrapper.get('.imp__track').text()).toContain('새파일.csv')
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(ids()).toEqual([50, 3, 2, 1])
    expect(listCalls()).toBe(2)
    await item(2).trigger('click')
    await flushPromises()
    await press('업로드 화면으로')
    expect(wrapper.get('form').text()).toContain('선택한 파일이 없습니다.')
    expect(uploadImport).toHaveBeenCalledTimes(1)
  })

  it('처리 중인 다른 업로드가 있으면 그 상태로 갈 수 있고, 입력은 남는다', async () => {
    vi.mocked(uploadImport).mockRejectedValue(http(409, 'IMPORT_IN_PROGRESS'))
    await open()
    await pickFile()
    vi.mocked(fetchImportPage).mockResolvedValue(page([processing(4), summary(3)]))
    await submit()
    await flushPromises()
    expect(wrapper.text()).toContain('처리 중인 다른 업로드가 있습니다.')
    vi.mocked(fetchImport).mockResolvedValue({ ...processing(4), failedRows: [], warnings: [] })
    await press('처리 상태 보기')
    expect(title()).toBe('파일을 처리하고 있습니다.')
    await press('업로드 화면으로')
    expect(wrapper.get('form').text()).toContain('새파일.csv')
  })

  it('접수 여부를 모를 때 이력을 보고 돌아와도 같은 키로 다시 시도한다', async () => {
    vi.mocked(uploadImport).mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    await open()
    await pickFile()
    await submit()
    await flushPromises()
    await item(2).trigger('click')
    await flushPromises()
    await press('업로드 화면으로')
    await submit()
    await flushPromises()
    const keys = vi.mocked(uploadImport).mock.calls.map((c) => c[1])
    expect(keys).toHaveLength(2)
    expect(keys[0]).toBe(keys[1])
  })
})

describe('접수 직후 이력 갱신', () => {
  const EMPTY = '업로드 이력이 없습니다.'

  async function upload() {
    await pickFile()
    await submit()
    await flushPromises()
  }

  it('빈 이력이었으면 받는 동안 불러오는 중으로 바꾸고, 서버가 준 항목을 보여 준다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchImportPage).mockResolvedValueOnce(page([]))
    await open()
    expect(wrapper.text()).toContain(EMPTY)
    const reply = deferred<CursorPage<ImportSummary>>()
    vi.mocked(fetchImportPage).mockReturnValueOnce(reply.promise)
    await upload()
    expect(title()).toBe('파일을 접수했습니다.')
    expect(wrapper.get('.hist').text()).toContain('업로드 이력을 불러오고 있습니다.')
    expect(wrapper.text()).not.toContain(EMPTY)
    expect(ids()).toEqual([])
    reply.resolve(page([processing(50)]))
    await flushPromises()
    expect(ids()).toEqual([50])
    expect([listCalls(), vi.mocked(uploadImport).mock.calls.length]).toEqual([2, 1])
  })

  it('이미 받는 중이면 겹쳐 요청하지 않고, 끝난 뒤 한 번만 더 받는다', async () => {
    vi.useFakeTimers()
    const before = deferred<CursorPage<ImportSummary>>()
    vi.mocked(fetchImportPage).mockReturnValueOnce(before.promise)
    await open()
    await upload()
    expect(listCalls()).toBe(1)
    vi.mocked(fetchImportPage).mockResolvedValue(page([processing(50), summary(3)]))
    before.resolve(page([]))
    await flushPromises()
    expect(listCalls()).toBe(2)
    expect(ids()).toEqual([50, 3])
    expect(title()).toBe('파일을 접수했습니다.')
  })

  it('대기 시간 중에 접수되면 이력을 요청하지 않고, 대기가 끝나도 저절로 요청하지 않는다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchImport).mockResolvedValue({ ...processing(50), failedRows: [], warnings: [] })
    vi.mocked(fetchImportPage).mockRejectedValueOnce(http(429, 'TOO_MANY_REQUESTS', 10))
    await open()
    await upload()
    expect(title()).toBe('파일을 접수했습니다.')
    await vi.advanceTimersByTimeAsync(12_000)
    expect(listCalls()).toBe(1)
    await press('다시 시도')
    expect(listCalls()).toBe(2)
  })

  it('이력 조회만 실패하면 접수는 성공으로 두고, 빈 이력이라고 하지 않는다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchImportPage).mockResolvedValueOnce(page([]))
    await open()
    vi.mocked(fetchImportPage).mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    await upload()
    expect(title()).toBe('파일을 접수했습니다.')
    expect(wrapper.get('.hist [role="alert"]').text()).toContain('업로드 이력을 불러오지 못했습니다.')
    expect(wrapper.text()).not.toContain(EMPTY)
    expect(wrapper.text()).not.toContain('업로드하지 못했습니다')
    vi.mocked(fetchImportPage).mockResolvedValue(page([processing(50)]))
    await press('새로고침')
    expect(ids()).toEqual([50])
    expect(uploadImport).toHaveBeenCalledTimes(1)
  })

  it('받은 목록에 접수한 파일이 아직 없으면 빈 이력과 구분해 알린다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchImportPage).mockResolvedValue(page([]))
    await open()
    await upload()
    expect(wrapper.text()).not.toContain(EMPTY)
    expect(wrapper.text()).toContain('방금 접수한 파일이 아직 이력에 없습니다.')
    expect(ids()).toEqual([])
  })

  it('접수되지 않았거나 이미 가져온 파일이면 이력을 다시 받지 않는다', async () => {
    vi.mocked(uploadImport).mockRejectedValueOnce(http(500, 'INTERNAL_ERROR'))
    await open()
    await upload()
    expect(listCalls()).toBe(1)
    vi.mocked(uploadImport).mockResolvedValueOnce({ kind: 'duplicate', importId: 3 })
    await submit()
    await flushPromises()
    expect(title()).toBe('이미 가져온 파일입니다.')
    expect(listCalls()).toBe(1)
  })
})

describe('대기 안내 문구', () => {
  const LATER = '잠시 후 다시'
  const busy = (s: number | null) => new ApiError({ kind: 'http', status: 503, code: 'SERVICE_STATUS_UNAVAILABLE', serverMessage: '상태를 확인할 수 없습니다. 잠시 후 다시 시도해 주세요.', retryAfterSeconds: s })

  it('이력: 무엇이 실패했는지와 남은 시간을 보이고, 끝나면 다시 불러올 수 있다고 바꾼다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchImportPage).mockRejectedValueOnce(busy(10))
    await open()
    const box = () => wrapper.get('.hist').text()
    expect(box()).toContain('업로드 이력을 불러오지 못했습니다.')
    expect(box()).toContain('상태를 확인할 수 없습니다.')
    expect(box()).toContain('10초 후')
    expect(box()).not.toContain(LATER)
    await vi.advanceTimersByTimeAsync(10_000)
    expect(box()).toContain('이제 다시 불러올 수 있습니다.')
    expect(box()).not.toContain('초 후')
    expect(listCalls()).toBe(1)
  })

  it('서버가 시간을 주지 않으면 서버 문구를 그대로 둔다', async () => {
    vi.mocked(fetchImportPage).mockRejectedValueOnce(busy(null))
    await open()
    expect(wrapper.get('.hist').text()).toContain('상태를 확인할 수 없습니다. 잠시 후 다시 시도해 주세요.')
    expect(wrapper.text()).not.toContain('이제 다시')
    expect(button('다시 시도')!.attributes('disabled')).toBeUndefined()
  })

  it('업로드: 접수 거절을 업로드 실패로 알리고, 끝나면 다시 업로드할 수 있다고 하며 저절로 보내지 않는다', async () => {
    vi.useFakeTimers()
    vi.mocked(uploadImport).mockRejectedValueOnce(busy(10))
    await open()
    await pickFile()
    await submit()
    await flushPromises()
    const box = () => wrapper.get('.imp__feedback').text()
    expect(box()).toContain('파일을 업로드하지 못했습니다.')
    expect(box()).not.toContain(LATER)
    await vi.advanceTimersByTimeAsync(10_000)
    expect(box()).toContain('이제 다시 업로드할 수 있습니다.')
    expect(uploadImport).toHaveBeenCalledTimes(1)
  })

  it('상태 확인: 처리 중에는 업로드 실패로 말하지 않고 다음 자동 확인 시간을 보인다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchImport).mockRejectedValue(busy(10))
    await open()
    await pickFile()
    await submit()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    const box = wrapper.get('.imp__track').text()
    expect(box).toContain('처리 상태를 확인하지 못했습니다.')
    expect(box).toContain('다음 자동 확인:')
    expect(box).not.toContain(LATER)
    expect(box).not.toContain('업로드하지 못했습니다')
  })

  it('상태 확인: 멈춘 뒤에는 다시 확인 가능 시간을 보이고, 끝나면 다시 확인할 수 있다고 하며 저절로 확인하지 않는다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchImport).mockRejectedValue(busy(10))
    await open()
    await item(2).trigger('click')
    await flushPromises()
    const box = () => wrapper.get('.imp__track').text()
    expect(title()).toBe('업로드 결과를 불러오지 못했습니다.')
    expect(box()).toContain('다시 확인 가능:')
    await vi.advanceTimersByTimeAsync(10_000)
    expect(box()).toContain('이제 다시 확인할 수 있습니다.')
    expect(box()).not.toContain(LATER)
    expect(detailCalls()).toEqual([2])
  })

  it('5분 상한: 대기 중에는 남은 시간만, 끝나면 다시 확인하라는 문장만 보인다', async () => {
    vi.useFakeTimers()
    vi.mocked(fetchImportPage).mockResolvedValue(page([processing(4)]))
    vi.mocked(fetchImport).mockResolvedValue({ ...processing(4), failedRows: [], warnings: [] })
    await open()
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS - 5_000)
    vi.mocked(fetchImport).mockRejectedValue(busy(60))
    await vi.advanceTimersByTimeAsync(5_000)
    const action = '지금 상태를 보려면 다시 확인을 눌러 주세요.'
    const box = () => wrapper.get('.imp__track').text()
    expect(title()).toBe('처리에 시간이 걸리고 있습니다.')
    expect(box()).toContain('업로드가 실패한 것은 아닙니다.')
    expect(box()).toContain('다시 확인 가능:')
    expect(box()).not.toContain(action)
    const n = detailCalls().length
    await vi.advanceTimersByTimeAsync(60_000)
    expect(box()).toContain(action)
    expect(box()).not.toContain('다시 확인 가능:')
    expect(box()).not.toContain(LATER)
    expect(detailCalls()).toHaveLength(n)
  })
})

describe('세션 전환', () => {
  it('이력·결과를 비우고, 늦게 온 이전 계정의 이력과 결과를 버린다', async () => {
    const lateList = deferred<CursorPage<ImportSummary>>()
    const lateDetail = deferred<ImportDetail>()
    await open()
    vi.mocked(fetchImportPage).mockReturnValue(lateList.promise)
    vi.mocked(fetchImport).mockReturnValue(lateDetail.promise)
    await item(2).trigger('click')
    await press('새로고침')
    const signals = [vi.mocked(fetchImportPage).mock.lastCall![1], vi.mocked(fetchImport).mock.lastCall![1]]
    advanceEpoch()
    await flushPromises()
    expect(signals.map((s) => s?.aborted)).toEqual([true, true])
    expect([ids(), wrapper.find('form').exists()]).toEqual([[], true])
    lateList.resolve(page([processing(9)]))
    lateDetail.resolve(detail(2))
    await flushPromises()
    expect(ids()).toEqual([])
    expect(wrapper.find('.imp__track').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('카드2.csv')
  })

  it('첫 조회 중에 바뀌면 이전 계정의 처리 중 업로드를 이어 보지 않는다', async () => {
    const late = deferred<CursorPage<ImportSummary>>()
    vi.mocked(fetchImportPage).mockReturnValue(late.promise)
    await open()
    advanceEpoch()
    late.resolve(page([processing(9)]))
    await flushPromises()
    expect(fetchImport).not.toHaveBeenCalled()
    expect(wrapper.find('form').exists()).toBe(true)
  })
})
