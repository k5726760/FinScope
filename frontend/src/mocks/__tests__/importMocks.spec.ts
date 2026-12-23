// 개발용 CSV Mock의 실패 행 번호가 백엔드 계약(머리글을 뺀 레코드 순번, 1부터)과 맞는지. 실제 백엔드 검증이 아니다.
import { describe, expect, it } from 'vitest'
import { handleImportMock } from '../importMocks'

interface Row {
  row: number
}
interface Detail {
  importId: number
  status: string
  totalRows: number
  failedCount: number
  insertedCount: number
  skippedDuplicateCount: number
  failedRows: Row[]
  warnings: Row[]
}

const get = (url: string) => handleImportMock('get', url, undefined, undefined, 'mock.user-a.dev', true, false, { limit: 50 })!

describe('개발용 CSV 업로드 Mock', () => {
  const list = (get('/me/imports').data as { items: { importId: number }[] }).items
  const details = list.map((x) => get(`/me/imports/${x.importId}`).data as Detail)

  it('실패·경고 행 번호는 1 이상 전체 행 수 이하이고, 실패 행은 겹치지 않으며 최대 100건', () => {
    expect(details).toHaveLength(45)
    for (const d of details) {
      for (const r of [...d.failedRows, ...d.warnings]) {
        expect(r.row).toBeGreaterThanOrEqual(1)
        expect(r.row).toBeLessThanOrEqual(d.totalRows)
      }
      expect(new Set(d.failedRows.map((r) => r.row)).size).toBe(d.failedRows.length)
      expect(d.failedRows).toHaveLength(Math.min(100, d.failedCount))
    }
  })

  it('실패율 초과는 저장 0건·50% 초과, 긴 행 번호와 큰 건수 경계는 그대로 남아 있다', () => {
    const failed = details.find((d) => d.status === 'FAILED' && d.failedCount > 0)!
    expect(failed).toMatchObject({ totalRows: 40, failedCount: 28, insertedCount: 0 })
    expect(failed.failedCount * 2).toBeGreaterThan(failed.totalRows)
    const many = details.find((d) => d.failedCount > 1000)!
    expect(many).toMatchObject({ totalRows: 49_420, failedCount: 1_204, insertedCount: 48_210, skippedDuplicateCount: 6 })
    expect(many.failedRows[many.failedRows.length - 1]!.row).toBe(48_216)
  })
})
