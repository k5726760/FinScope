import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/api/http', () => ({
  request: vi.fn<typeof import('@/api/http').request>(),
  getShared: vi.fn<typeof import('@/api/http').getShared>(),
}))
import { request } from '@/api/http'
import { ApiContractError } from '@/api/contract'
import { ApiError } from '@/api/errors'
import { fetchImport, fetchImportPage, parseImportDetail, uploadImport } from '@/api/endpoints/imports'
import { toPollFailure, toUploadFailure } from '../feedback'
import { MAX_FILE_BYTES, convertExample, emptyImportForm, fileError, formatBytes, formatRate, importFingerprint, parseRate, rateError, rateRange, rateToSend, sentPercent, validateImport } from '../importForm'
import type { ImportSummary } from '@/api/types'
import { batchErrorText, historyCounts, historyStatus, rowReasonText, sourceTypeLabel, waitReason, warningText } from '../texts'

const DETAIL = {
  importId: 12,
  sourceType: 'KAGGLE_SAMPLE',
  originalFilename: '2019-07.csv',
  status: 'COMPLETED',
  exchangeRate: '1345.0000',
  totalRows: 806,
  insertedCount: 800,
  skippedDuplicateCount: 3,
  failedCount: 3,
  failedRows: [{ row: 17, reason: 'INVALID_AMOUNT' }],
  periodStart: '2019-07-01',
  periodEnd: '2019-07-31',
  warnings: [
    { type: 'POSSIBLE_MANUAL_DUPLICATE', row: 52, transactionId: 901 },
    { type: 'REFUND_UNMATCHED', row: 40, reason: 'AMOUNT_MISMATCH' },
  ],
  warningCount: 2,
  errorMessage: null,
  createdAt: '2026-12-23T10:00:00+09:00',
  completedAt: '2026-12-23T10:00:05+09:00',
}

const csv = (name = 'a.csv', body = 'x') => new File([body], name, { lastModified: 1 })
const http = (status: number, code: string, over: Partial<ConstructorParameters<typeof ApiError>[0]> = {}) => new ApiError({ kind: 'http', status, code, serverMessage: '서버 문구', ...over })

beforeEach(() => {
  vi.mocked(request).mockReset()
})

describe('업로드 요청', () => {
  it('multipart로 file·sourceType·exchangeRate와 멱등 키를 보내고 202를 접수로 읽는다', async () => {
    vi.mocked(request).mockResolvedValue({ data: { importId: 12, status: 'PENDING', duplicateOf: null }, status: 202, headers: {} })
    const r = await uploadImport({ file: csv(), sourceType: 'KAGGLE_SAMPLE', exchangeRate: '1345' }, 'key-1')
    expect(r).toEqual({ kind: 'accepted', importId: 12 })
    const [method, url, opts] = vi.mocked(request).mock.calls[0]!
    expect([method, url, opts?.headers]).toEqual(['POST', '/me/imports', { 'Idempotency-Key': 'key-1' }])
    const form = opts!.data as FormData
    expect((form.get('file') as File).name).toBe('a.csv')
    expect([form.get('sourceType'), form.get('exchangeRate')]).toEqual(['KAGGLE_SAMPLE', '1345'])
  })

  it('국내 카드는 환율 항목을 아예 보내지 않는다', async () => {
    vi.mocked(request).mockResolvedValue({ data: { importId: 12, status: 'PENDING', duplicateOf: null }, status: 202, headers: {} })
    await uploadImport({ file: csv(), sourceType: 'DOMESTIC_CARD', exchangeRate: null }, 'k')
    expect((vi.mocked(request).mock.calls[0]![2]!.data as FormData).has('exchangeRate')).toBe(false)
  })

  it('200 duplicateOf는 기존 업로드 id로 읽는다', async () => {
    vi.mocked(request).mockResolvedValue({ data: { importId: 7, status: 'COMPLETED', duplicateOf: 7 }, status: 200, headers: {} })
    expect(await uploadImport({ file: csv(), sourceType: 'DOMESTIC_CARD', exchangeRate: null }, 'k')).toEqual({ kind: 'duplicate', importId: 7 })
  })

  it('전송 진행은 받은 바이트 그대로 넘기고 전체 크기를 모르면 null', async () => {
    vi.mocked(request).mockImplementation(async (_m, _u, opts) => {
      opts?.onUploadProgress?.({ loaded: 30, total: 100, bytes: 30, lengthComputable: true })
      opts?.onUploadProgress?.({ loaded: 60, bytes: 30, lengthComputable: false })
      return { data: { importId: 1, status: 'PENDING', duplicateOf: null }, status: 202, headers: {} } as never
    })
    const seen: unknown[] = []
    await uploadImport({ file: csv(), sourceType: 'DOMESTIC_CARD', exchangeRate: null }, 'k', { onSent: (s) => seen.push(s) })
    expect(seen).toEqual([{ loaded: 30, total: 100 }, { loaded: 60, total: null }])
  })

  it.each([
    [202, { importId: 12, status: 'PENDING', duplicateOf: 3 }],
    [200, { importId: 12, status: 'COMPLETED', duplicateOf: null }],
    [202, { importId: 0, status: 'PENDING', duplicateOf: null }],
    [202, null],
  ])('계약과 다른 응답(%s)은 오류', async (status, data) => {
    vi.mocked(request).mockResolvedValue({ data, status, headers: {} })
    await expect(uploadImport({ file: csv(), sourceType: 'DOMESTIC_CARD', exchangeRate: null }, 'k')).rejects.toBeInstanceOf(ApiContractError)
  })
})

describe('상태 응답', () => {
  it('계약대로 읽고 경고의 reason이 없으면 null', () => {
    const d = parseImportDetail(DETAIL)!
    expect(d.insertedCount).toBe(800)
    expect(d.warnings).toEqual([
      { type: 'POSSIBLE_MANUAL_DUPLICATE', row: 52, reason: null },
      { type: 'REFUND_UNMATCHED', row: 40, reason: 'AMOUNT_MISMATCH' },
    ])
  })

  it.each([
    ['모르는 상태', { status: 'RUNNING' }],
    ['음수 건수', { insertedCount: -1 }],
    ['실패 행 모양', { failedRows: [{ row: '17', reason: 'X' }] }],
    ['경고 목록 없음', { warnings: null }],
    ['날짜 형식', { periodStart: '2019/07/01' }],
  ])('%s이면 null', (_n, over) => {
    expect(parseImportDetail({ ...DETAIL, ...over })).toBeNull()
  })

  it('다른 업로드의 응답이 오면 오류', async () => {
    vi.mocked(request).mockResolvedValue({ data: DETAIL, status: 200, headers: {} })
    await expect(fetchImport(13)).rejects.toBeInstanceOf(ApiContractError)
    await expect(fetchImport(12)).resolves.toMatchObject({ importId: 12 })
  })
})

describe('사전 검사', () => {
  it('파일: 10MB 경계, 확장자(대소문자 무시), 빈 파일, 이름 255자', () => {
    expect(fileError({ name: 'a.csv', size: MAX_FILE_BYTES })).toBeNull()
    expect(fileError({ name: 'a.csv', size: MAX_FILE_BYTES + 1 })).toBe('CSV 파일은 최대 10MB까지 업로드할 수 있습니다.')
    expect(fileError({ name: 'A.CSV', size: 1 })).toBeNull()
    expect(fileError({ name: 'a.xlsx', size: 1 })).toBe('CSV(.csv) 파일만 업로드할 수 있습니다.')
    expect(fileError({ name: 'a.csv', size: 0 })).toBe('빈 파일은 업로드할 수 없습니다.')
    expect(fileError({ name: `${'가'.repeat(251)}.csv`, size: 1 })).toBeNull()
    expect(fileError({ name: `${'가'.repeat(252)}.csv`, size: 1 })).toBe('파일 이름은 255자 이하여야 합니다.')
  })

  it('환율: 0 초과, 정수 8자리·소수 4자리', () => {
    for (const ok of ['1345', '0.0001', '99999999.9999', ' 1345 ', '1,345', '1,345.5', '99,999,999.9999']) expect(rateError(ok)).toBeNull()
    for (const bad of ['0', '0.0000', '-1', '13,45', '1,34', ',345', '1,,345', '1345,000', '123,456,789', '0,000', '123456789', '1.23456', '1e3', 'abc', '1.']) expect(rateError(bad)).toBe('환율은 0보다 큰 숫자로, 정수 8자리·소수 4자리 이내로 입력해 주세요.')
    expect(rateError(' ')).toBe('원화 환산에 필요한 환율을 입력해 주세요.')
  })

  it('환율: 쉼표만 지우고 소수를 그대로 보내며, 환산 예시는 서버처럼 원 단위 반올림(HALF_UP)', () => {
    expect([parseRate(' 1,345.50 '), parseRate('0.0001'), parseRate('13,45')]).toEqual(['1345.50', '0.0001', null])
    expect(convertExample('1345')).toBe('13,450')
    expect(convertExample('1345.05')).toBe('13,451') // 13,450.5원
    expect(convertExample('1345.0499')).toBe('13,450') // 13,450.499원
    expect(convertExample('99999999.9999')).toBe('1,000,000,000')
  })

  it('환율 주의 기준: 500원 미만, 3,000원 초과(경계 값은 경고하지 않음)', () => {
    expect(['499.9999', '500', '1345', '3000', '3000.0001'].map(rateRange)).toEqual(['low', 'usual', 'usual', 'usual', 'high'])
  })

  it('환율은 캐글 샘플일 때만 검사하고 보낸다', () => {
    const form = { ...emptyImportForm(), sourceType: 'DOMESTIC_CARD' as const, exchangeRate: 'abc', file: csv() }
    expect(validateImport(form)).toEqual({})
    expect(rateToSend(form)).toBeNull()
    expect(validateImport({ ...form, sourceType: 'KAGGLE_SAMPLE' }).exchangeRate).toBeTruthy()
    expect(Object.keys(validateImport(emptyImportForm()))).toEqual(['sourceType', 'file'])
  })

  it('입력이 하나라도 다르면 제출 비교값이 달라진다', () => {
    const base = importFingerprint(csv(), 'KAGGLE_SAMPLE', '1345')
    expect(importFingerprint(csv(), 'KAGGLE_SAMPLE', '1345')).toBe(base)
    expect(importFingerprint(csv('b.csv'), 'KAGGLE_SAMPLE', '1345')).not.toBe(base)
    expect(importFingerprint(csv(), 'KAGGLE_SAMPLE', '1346')).not.toBe(base)
    expect(importFingerprint(csv(), 'DOMESTIC_CARD', null)).not.toBe(base)
  })

  it('전송 비율은 내림이고 다 보내기 전에는 100%가 되지 않는다', () => {
    expect(sentPercent(999, 1000)).toBe(99)
    expect(sentPercent(1000, 1000)).toBe(100)
    expect(sentPercent(10, null)).toBeNull()
  })

  it('파일 크기 표시', () => {
    expect([formatBytes(812), formatBytes(2048), formatBytes(MAX_FILE_BYTES), formatBytes(MAX_FILE_BYTES - 1)]).toEqual(['812바이트', '2KB', '10.0MB', '9.9MB'])
  })
})

describe('환율 표시', () => {
  it('뒤의 0만 떼고 값은 바꾸지 않는다', () => {
    expect(['1345.0000', '1345.5000', '12345678.1234', '0.0001', '1300', 'x'].map(formatRate)).toEqual(['1,345', '1,345.5', '12,345,678.1234', '0.0001', '1,300', 'x'])
  })
})

describe('오류 분류', () => {
  it('접수: 파일·필드 오류는 해당 입력에, 진행 중·키 재사용·대기·점검을 구분한다', () => {
    expect(toUploadFailure(http(400, 'INVALID_FILE_FORMAT'))).toEqual({ kind: 'field', field: 'file', message: '서버 문구' })
    expect(toUploadFailure(http(413, 'FILE_TOO_LARGE'))).toMatchObject({ kind: 'field', field: 'file' })
    expect(toUploadFailure(http(400, 'INVALID_REQUEST', { fieldErrors: [{ field: 'exchangeRate', reason: 'x', message: '환율 문구' }] }))).toEqual({ kind: 'field', field: 'exchangeRate', message: '환율 문구' })
    expect(toUploadFailure(http(409, 'IMPORT_IN_PROGRESS'))).toEqual({ kind: 'inProgress' })
    expect(toUploadFailure(http(409, 'IDEMPOTENCY_KEY_REUSED'))).toMatchObject({ kind: 'keyReused' })
    expect(toUploadFailure(http(429, 'TOO_MANY_REQUESTS', { retryAfterSeconds: 9 }))).toMatchObject({ kind: 'wait', seconds: 9 })
    expect(toUploadFailure(http(503, 'SERVICE_MAINTENANCE'))).toMatchObject({ kind: 'maintenance' })
    expect(toUploadFailure(http(403, 'EMAIL_NOT_VERIFIED'))).toEqual({ kind: 'ignore' })
    expect(toUploadFailure(new ApiError({ kind: 'stale' }))).toEqual({ kind: 'ignore' })
  })

  it('접수: 데이터 유형 이름이 들어간 서버 문구는 화면과 같은 이름으로 보여 준다', () => {
    const f = (field: string, reason: string) => toUploadFailure(http(400, 'INVALID_REQUEST', { fieldErrors: [{ field, reason, message: '캐글 샘플 데이터 또는 국내 카드 데이터' }] }))
    expect(f('sourceType', 'must be KAGGLE_SAMPLE or DOMESTIC_CARD')).toEqual({ kind: 'field', field: 'sourceType', message: '데이터 유형을 선택해 주세요.' })
    expect(f('exchangeRate', 'must be empty for KRW files')).toEqual({ kind: 'field', field: 'exchangeRate', message: '국내 카드 거래 내역은 원화이므로 환율을 입력할 수 없습니다.' })
    expect([sourceTypeLabel('DOMESTIC_CARD'), sourceTypeLabel('KAGGLE_SAMPLE')]).toEqual(['국내 카드 거래 내역', '달러 거래 내역'])
  })

  it('접수: 응답 없음·5xx·계약 위반은 결과를 알 수 없음', () => {
    for (const e of [new ApiError({ kind: 'network' }), new ApiError({ kind: 'timeout' }), http(500, 'INTERNAL_ERROR'), new ApiContractError('x')]) expect(toUploadFailure(e).kind).toBe('unknown')
  })

  it('확인: 404·일시 장애·계약 위반을 구분한다', () => {
    expect(toPollFailure(http(404, 'RESOURCE_NOT_FOUND')).kind).toBe('notFound')
    expect(toPollFailure(new ApiError({ kind: 'network' })).kind).toBe('transient')
    expect(toPollFailure(http(500, 'INTERNAL_ERROR')).kind).toBe('transient')
    expect(toPollFailure(new ApiContractError('x')).kind).toBe('fatal')
  })
})

describe('코드별 문구', () => {
  it('아는 코드는 권장 문구, 모르는 코드는 코드를 함께 보여 준다', () => {
    expect(batchErrorText('NO_DATA_ROWS')).toBe('파일에 거래 데이터가 없습니다.')
    expect(rowReasonText('INVALID_DATE')).toBe('날짜 형식이 올바르지 않습니다.')
    expect(warningText({ type: 'REFUND_UNMATCHED', reason: 'ALREADY_REFUNDED' })).toBe('해당 원거래가 이미 다른 환불 거래와 연결되어 있습니다.')
    expect(warningText({ type: 'REFUND_UNMATCHED', reason: 'AMOUNT_MISMATCH' })).toBe('원거래와 환불 금액이 일치하지 않아 연결하지 못했습니다. 부분 환불은 지원하지 않습니다.')
    expect(warningText({ type: 'REFUND_UNMATCHED', reason: 'ORIGINAL_NOT_FOUND' })).toBe(
      '환불에 해당하는 원거래를 찾지 못했습니다. 원거래가 포함된 파일을 올리면 매칭 조건에 따라 자동으로 연결될 수 있습니다.',
    )
    expect(rowReasonText('NEW_CODE')).toContain('NEW_CODE')
    expect(rowReasonText('toString')).toContain('toString')
    expect(batchErrorText('NEW')).toContain('NEW')
  })
})

describe('이력', () => {
  const { failedRows: _f, warnings: _w, ...SUMMARY } = DETAIL
  const page = (over: object = {}) => ({ items: [SUMMARY], nextCursor: 'c1', hasNext: true, ...over })
  const reply = (data: unknown) => vi.mocked(request).mockResolvedValue({ data, status: 200, headers: {} })

  it('조회(GET)만 하고 limit 20을 항상 명시하며 커서는 그대로 돌려보낸다', async () => {
    reply(page())
    expect(await fetchImportPage(null)).toEqual({ items: [SUMMARY], nextCursor: 'c1', hasNext: true })
    await fetchImportPage('c1')
    const calls = vi.mocked(request).mock.calls
    expect(calls.map((c) => [c[0], c[1], c[2]?.params])).toEqual([
      ['GET', '/me/imports', { limit: 20 }],
      ['GET', '/me/imports', { limit: 20, cursor: 'c1' }],
    ])
    expect(calls.every((c) => c[2]?.data === undefined && c[2]?.headers === undefined)).toBe(true)
  })

  it('마지막 쪽은 커서가 없다', async () => {
    reply(page({ nextCursor: null, hasNext: false }))
    expect(await fetchImportPage('c1')).toMatchObject({ nextCursor: null, hasNext: false })
  })

  it.each([
    ['다음 쪽이 있는데 커서 없음', page({ nextCursor: null })],
    ['항목 모양', page({ items: [{ ...SUMMARY, status: 'RUNNING' }] })],
    ['목록 없음', { nextCursor: null, hasNext: false }],
    ['빈 응답', null],
  ])('계약과 다르면 오류: %s', async (_n, data) => {
    reply(data)
    await expect(fetchImportPage(null)).rejects.toBeInstanceOf(ApiContractError)
  })

  const s = (over: Partial<ImportSummary>): ImportSummary => ({ ...(SUMMARY as ImportSummary), skippedDuplicateCount: 0, failedCount: 0, warningCount: 0, ...over })
  it.each<[string, Partial<ImportSummary>, string[]]>([
    ['처리 대기', { status: 'PENDING', insertedCount: 0 }, []],
    ['처리 중', { status: 'PROCESSING', insertedCount: 0 }, []],
    ['완료', { insertedCount: 1200 }, ['저장 1200건']],
    ['일부 실패', { failedCount: 3, warningCount: 2, skippedDuplicateCount: 6 }, ['저장 800건', '중복 6건', '오류 3개', '확인 필요 2건']],
    ['확인 필요', { warningCount: 2 }, ['저장 800건', '확인 필요 2건']],
    ['모두 중복', { insertedCount: 0, skippedDuplicateCount: 806 }, ['저장 0건', '중복 806건']],
    ['실패', { status: 'FAILED', insertedCount: 0, failedCount: 28, errorMessage: 'FAILURE_RATE_EXCEEDED' }, ['저장 0건', '오류 28개']],
  ])('상태 구분: %s', (label, over, counts) => {
    expect(historyStatus(s(over)).label).toBe(label)
    expect(historyCounts(s(over), String)).toEqual(counts)
  })

  it.each([
    ['요청이 많습니다. 잠시 후 다시 시도해 주세요.', '요청이 많습니다.'],
    ['상태를 확인할 수 없습니다. 잠시 후 다시 확인해 주세요.', '상태를 확인할 수 없습니다.'],
    ['잠시 후 다시 시도해 주세요.', '잠시 후 다시 시도해 주세요.'],
    ['완료 후 다시 시도해 주세요.', '완료 후 다시 시도해 주세요.'],
  ])('대기 안내의 이유: %s', (message, reason) => {
    expect(waitReason(message)).toBe(reason)
  })
})
