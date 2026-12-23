import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, type EffectScope } from 'vue'
import { ApiError } from '@/api/errors'
import type { ImportDetail, ImportStatus } from '@/api/types'
import { advanceEpoch } from '@/app/session'
import { POLL_INTERVAL_MS, POLL_LIMIT_MS, useImportPolling } from '../useImportPolling'

vi.mock('@/api/endpoints/imports', () => ({ fetchImport: vi.fn<typeof import('@/api/endpoints/imports').fetchImport>() }))
import { fetchImport } from '@/api/endpoints/imports'

const calls = () => vi.mocked(fetchImport).mock.calls.length

function detail(status: ImportStatus): ImportDetail {
  return {
    importId: 12,
    sourceType: 'DOMESTIC_CARD',
    originalFilename: 'a.csv',
    status,
    exchangeRate: null,
    totalRows: null,
    insertedCount: 0,
    skippedDuplicateCount: 0,
    failedCount: 0,
    failedRows: [],
    periodStart: null,
    periodEnd: null,
    warnings: [],
    warningCount: 0,
    errorMessage: null,
    createdAt: '2026-12-23T10:00:00+09:00',
    completedAt: null,
  }
}

let hidden = false
function setHidden(v: boolean): void {
  hidden = v
  document.dispatchEvent(new Event('visibilitychange'))
}

let scope: EffectScope
let p: ReturnType<typeof useImportPolling>

beforeEach(() => {
  vi.useFakeTimers()
  hidden = false
  vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden)
  vi.mocked(fetchImport).mockReset().mockResolvedValue(detail('PROCESSING'))
  scope = effectScope()
  p = scope.run(() => useImportPolling())!
})
afterEach(() => {
  scope.stop()
  vi.restoreAllMocks()
  vi.useRealTimers()
})

describe('useImportPolling', () => {
  it('2초마다 확인하고 완료되면 멈춘다', async () => {
    p.start(12)
    expect(calls()).toBe(0)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(calls()).toBe(1)
    expect(p.detail.value?.status).toBe('PROCESSING')
    vi.mocked(fetchImport).mockResolvedValue(detail('COMPLETED'))
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect([calls(), p.mode.value]).toEqual([2, 'done'])
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect([calls(), p.mode.value]).toEqual([2, 'done'])
  })

  it('5분이 지나면 실패가 아니라 자동 확인만 멈춘다', async () => {
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS - 1)
    expect(p.mode.value).toBe('auto')
    await vi.advanceTimersByTimeAsync(1)
    expect([p.mode.value, p.detail.value?.status, p.problem.value]).toEqual(['expired', 'PROCESSING', null])
    const n = calls()
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect(calls()).toBe(n)
  })

  it('[다시 확인]은 요청 한 번이고 아직 처리 중이면 새 5분 자동 확인을 하나만 시작한다', async () => {
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    const n = calls()
    p.check()
    p.check()
    await vi.advanceTimersByTimeAsync(0)
    expect([calls(), p.mode.value]).toEqual([n + 1, 'auto'])
    p.check()
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(calls()).toBe(n + 2)
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS - POLL_INTERVAL_MS)
    expect(p.mode.value).toBe('expired')
  })

  it('응답이 늦으면 요청을 겹쳐 보내지 않는다', async () => {
    vi.mocked(fetchImport).mockReturnValue(new Promise(() => {}))
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS * 10)
    setHidden(true)
    setHidden(false)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(calls()).toBe(1)
  })

  it('숨김 탭에서는 요청하지 않고 돌아오면 바로 한 번 확인한 뒤 이어 간다', async () => {
    p.start(12)
    setHidden(true)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(calls()).toBe(0)
    setHidden(false)
    await vi.advanceTimersByTimeAsync(0)
    expect(calls()).toBe(1)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(calls()).toBe(2)
  })

  it('숨어 있는 동안 5분이 지났으면 돌아왔을 때 한 번만 확인한다', async () => {
    p.start(12)
    setHidden(true)
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect([calls(), p.mode.value]).toEqual([0, 'expired'])
    setHidden(false)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS * 5)
    expect([calls(), p.mode.value]).toEqual([1, 'expired'])
    setHidden(true)
    setHidden(false)
    await vi.advanceTimersByTimeAsync(0)
    expect(calls()).toBe(1)
  })

  it('503 Retry-After 동안은 확인하지 않고 끝나면 이어 간다', async () => {
    vi.mocked(fetchImport).mockRejectedValueOnce(new ApiError({ kind: 'http', status: 503, code: 'SERVICE_STATUS_UNAVAILABLE', serverMessage: 'm', retryAfterSeconds: 10 }))
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(p.wait.value).toEqual({ title: 'm', initialSeconds: 10 })
    setHidden(true)
    setHidden(false)
    await vi.advanceTimersByTimeAsync(9_999)
    expect(calls()).toBe(1)
    await vi.advanceTimersByTimeAsync(1)
    expect([calls(), p.wait.value, p.mode.value]).toEqual([2, null, 'auto'])
  })

  it('연결 실패는 연속 3번이면 멈추고, 중간에 성공하면 다시 센다', async () => {
    const lost = new ApiError({ kind: 'network' })
    vi.mocked(fetchImport).mockRejectedValueOnce(lost).mockRejectedValueOnce(lost).mockResolvedValueOnce(detail('PROCESSING')).mockRejectedValue(lost)
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS * 5)
    expect(p.mode.value).toBe('auto')
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect([calls(), p.mode.value, p.problem.value?.kind]).toEqual([6, 'stopped', 'message'])
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect([calls(), p.mode.value]).toEqual([6, 'stopped'])
  })

  it('404는 바로 멈춘다', async () => {
    vi.mocked(fetchImport).mockRejectedValue(new ApiError({ kind: 'http', status: 404, code: 'RESOURCE_NOT_FOUND' }))
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect([calls(), p.mode.value, p.problem.value?.kind]).toEqual([1, 'stopped', 'notFound'])
  })

  it('화면을 나가면 요청을 취소하고 타이머를 남기지 않으며 늦은 응답을 버린다', async () => {
    let resolve!: (d: ImportDetail) => void
    vi.mocked(fetchImport).mockReturnValue(new Promise((r) => (resolve = r)))
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    const signal = vi.mocked(fetchImport).mock.calls[0]![1]!
    scope.stop()
    expect([signal.aborted, vi.getTimerCount()]).toEqual([true, 0])
    resolve(detail('COMPLETED'))
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    setHidden(false)
    expect([calls(), p.detail.value]).toEqual([1, null])
  })

  it('세션이 바뀌면 확인을 멈추고 이전 결과를 비운다', async () => {
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    advanceEpoch()
    expect([p.mode.value, p.detail.value, vi.getTimerCount()]).toEqual(['idle', null, 0])
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect(calls()).toBe(1)
  })

  it('이미 끝난 업로드는 한 번만 불러온다', async () => {
    vi.mocked(fetchImport).mockResolvedValue(detail('COMPLETED'))
    await p.load(12)
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect([calls(), p.mode.value]).toEqual([1, 'done'])
  })
})

describe.each([
  [429, 'TOO_MANY_REQUESTS'],
  [503, 'SERVICE_STATUS_UNAVAILABLE'],
])('5분 상한과 서버 대기 시간(%i)', (status, code) => {
  const busy = (seconds: number) => new ApiError({ kind: 'http', status, code, serverMessage: 'm', retryAfterSeconds: seconds })
  /** 자동 확인이 끝나기 2초 전에 60초 대기를 받는다. */
  async function expireWhileWaiting(): Promise<number> {
    p.start(12)
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS - POLL_INTERVAL_MS * 2)
    vi.mocked(fetchImport).mockRejectedValueOnce(busy(60))
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(p.limited.value).toBe(true)
    return calls()
  }

  it('상한이 지나도 대기 시간을 지우지 않고, 끝날 때까지 [다시 확인]으로 요청하지 않는다', async () => {
    const n = await expireWhileWaiting()
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect([p.mode.value, p.limited.value, p.remaining.value, p.wait.value?.title]).toEqual(['expired', true, 58, 'm'])
    p.check()
    await vi.advanceTimersByTimeAsync(57_999)
    p.check()
    await vi.advanceTimersByTimeAsync(0)
    expect(calls()).toBe(n)
    await vi.advanceTimersByTimeAsync(60_000)
    expect([calls(), p.mode.value, p.limited.value]).toEqual([n, 'expired', false])
    p.check()
    await vi.advanceTimersByTimeAsync(0)
    expect([calls(), p.mode.value, p.wait.value]).toEqual([n + 1, 'auto', null])
  })

  it('숨긴 동안 상한이 지났어도 대기 중에 돌아오면 요청하지 않고, 대기 뒤에 돌아오면 한 번만 확인한다', async () => {
    const n = await expireWhileWaiting()
    setHidden(true)
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS * 2)
    setHidden(false)
    await vi.advanceTimersByTimeAsync(0)
    expect([calls(), p.mode.value, p.limited.value]).toEqual([n, 'expired', true])
    setHidden(true)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(calls()).toBe(n)
    setHidden(false)
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    expect([calls(), p.mode.value]).toEqual([n + 1, 'expired'])
  })

  it('상한 뒤 돌아와서 한 번 확인한 응답의 대기 시간도 지킨다', async () => {
    p.start(12)
    setHidden(true)
    await vi.advanceTimersByTimeAsync(POLL_LIMIT_MS)
    vi.mocked(fetchImport).mockRejectedValueOnce(busy(30))
    setHidden(false)
    await vi.advanceTimersByTimeAsync(0)
    expect([calls(), p.mode.value, p.limited.value, p.wait.value?.initialSeconds]).toEqual([1, 'expired', true, 30])
    p.check()
    setHidden(true)
    setHidden(false)
    await vi.advanceTimersByTimeAsync(30_000)
    expect([calls(), p.mode.value]).toEqual([1, 'expired'])
    p.check()
    await vi.advanceTimersByTimeAsync(0)
    expect(calls()).toBe(2)
  })
})

describe('이력에서 다른 업로드를 열 때', () => {
  const busy = () => new ApiError({ kind: 'http', status: 503, code: 'SERVICE_STATUS_UNAVAILABLE', serverMessage: 'm', retryAfterSeconds: 30 })

  it('이전 업로드의 확인을 끝내고 하나만 확인하며, 이전 응답은 버린다', async () => {
    let late!: (d: ImportDetail) => void
    vi.mocked(fetchImport).mockReturnValueOnce(new Promise((r) => (late = r)))
    void p.load(12)
    vi.mocked(fetchImport).mockResolvedValue({ ...detail('PROCESSING'), importId: 9 })
    await p.load(9)
    late(detail('COMPLETED'))
    await vi.advanceTimersByTimeAsync(0)
    expect([p.mode.value, p.detail.value?.importId]).toEqual(['auto', 9])
    await vi.advanceTimersByTimeAsync(POLL_INTERVAL_MS)
    expect(vi.mocked(fetchImport).mock.calls.map((c) => c[0])).toEqual([12, 9, 9])
  })

  it('돌아갔다가 다시 열어도 서버 대기 시간이 끝날 때까지 요청하지 않는다', async () => {
    vi.mocked(fetchImport).mockRejectedValueOnce(busy())
    await p.load(12)
    expect(calls()).toBe(1)
    p.reset()
    await p.load(9)
    expect([calls(), p.mode.value, p.limited.value, p.wait.value?.title]).toEqual([1, 'stopped', true, 'm'])
    p.check()
    expect(calls()).toBe(1)
    await vi.advanceTimersByTimeAsync(30_000)
    expect([calls(), p.limited.value]).toEqual([1, false])
    p.check()
    await vi.advanceTimersByTimeAsync(0)
    expect(vi.mocked(fetchImport).mock.lastCall![0]).toBe(9)
  })

  it('대기 중에 새로 접수된 업로드의 첫 확인도 대기 시간 뒤에 한다', async () => {
    vi.mocked(fetchImport).mockRejectedValueOnce(busy())
    await p.load(12)
    p.start(13)
    await vi.advanceTimersByTimeAsync(29_999)
    expect(calls()).toBe(1)
    await vi.advanceTimersByTimeAsync(1)
    expect(calls()).toBe(2)
  })

  it('세션이 바뀌면 대기 시간도 지운다', async () => {
    vi.mocked(fetchImport).mockRejectedValueOnce(busy())
    await p.load(12)
    advanceEpoch()
    expect([p.limited.value, p.wait.value, p.mode.value]).toEqual([false, null, 'idle'])
  })
})
