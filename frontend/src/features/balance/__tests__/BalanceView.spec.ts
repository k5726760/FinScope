// 잔액 전망 화면: 상태별 표시, 요청 횟수, 12개월·5년 전환, 예상 지출 상세, 분석 대기, 포커스.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { handleAnalysisMock } from '@/mocks/analysisMocks'
import { useAuthStore } from '@/stores/auth'
import { formatWon } from '@/utils/format'
import type { RunwayResponse } from '@/api/types'
import BalanceView from '../BalanceView.vue'
import { A, B, button, count, error, FAIL, facts, find, FORECAST, IRREGULAR, open, pass, patched, PROFILE, RUNWAY, settle, setup, state, teardown, text } from './pageHarness'

interface CanvasProps { points: { month: string; endBalance: number }[]; long: boolean; markers: { month: string; label: string }[] }
const canvas = vi.hoisted(() => ({ props: null as unknown }))
vi.mock('@/components/charts/BalanceLineCanvas.vue', () => ({
  default: {
    props: ['points', 'long', 'markers'],
    setup(props: unknown) {
      canvas.props = props
    },
    template: '<div class="fake-line" />',
  },
}))
const chart = () => canvas.props as CanvasProps
const runwayNow = () => handleAnalysisMock('get', RUNWAY, A, true, false)!.data as RunwayResponse
const tableRows = () => Array.from(document.querySelectorAll('tbody tr')).map((r) => [r.querySelector('th')!.firstChild!.textContent, text(r.querySelector('td')!)])

beforeEach(setup)
afterEach(teardown)

describe('정상 결과', () => {
  it('재무정보와 런웨이만 한 번씩 조회하고 지표를 명세 순서로 보여 준다', async () => {
    await open(BalanceView)
    expect(state.calls.map((c) => c.url)).toEqual([PROFILE, RUNWAY])
    const r = runwayNow()
    const kpi = document.querySelector('.balance-kpi')!
    expect(Array.from(kpi.querySelectorAll('dt')).map((e) => text(e))).toEqual(['현재 잔액', '2027년 6월 말 예상 잔액', '월 순현금흐름'])
    expect(facts(kpi)).toEqual({
      '현재 잔액': '5,000,000원',
      '2027년 6월 말 예상 잔액': formatWon(r.monthlyBalances.find((b) => b.month === '2027-06')!.endBalance),
      '월 순현금흐름': '+750,000원',
    })
  })
  it('기본 12개월(13개 월말), 전체 5년 60개월. 차트와 표가 응답과 같고 다시 조회하지 않는다', async () => {
    await open(BalanceView)
    const all = runwayNow().monthlyBalances
    expect(chart()).toMatchObject({ long: true, markers: [] })
    expect(chart().points).toEqual(all.slice(0, 13))
    button('전체 5년').click()
    await settle()
    expect(chart().points).toEqual(all)
    expect(button('전체 5년').getAttribute('aria-pressed')).toBe('true')
    button('표로 보기').click()
    await pass()
    expect(tableRows()).toEqual(all.map((b) => [`${b.month.slice(0, 4)}년 ${Number(b.month.slice(5))}월`, formatWon(b.endBalance)]))
    const region = document.querySelector('.chart-table__frame')!
    expect([region.getAttribute('tabindex'), region.getAttribute('role'), region.getAttribute('aria-label')]).toEqual(['0', 'region', '월말 예상 잔액'])
    expect(state.calls).toHaveLength(2)
  })
  it('월말 잔액이고 목표 저축액을 빼지 않았다는 안내를 항상 둔다. 예상 증가액·증가율은 없다', async () => {
    await open(BalanceView)
    expect(text()).toContain('매월 말 예상 잔액입니다. 목표 저축액은 빼지 않았습니다.')
    expect(text()).toContain('현재 수입과 지출이 유지되면 잔액이 줄지 않을 것으로 예상됩니다.')
    expect(text()).not.toMatch(/증가액|증가율|0원 이하로 내려가지만/)
  })
  it('0원 잔액과 0원 흐름을 그대로 보여 준다', async () => {
    state.override[PROFILE] = patched({ currentBalance: 0 })
    state.override[RUNWAY] = patched({ netCashflow: 0 })
    await open(BalanceView)
    expect(facts(document.querySelector('.balance-kpi')!)).toMatchObject({ '현재 잔액': '0원', '월 순현금흐름': '0원' })
  })
})

describe('부족과 소진', () => {
  it('소진: 문장, 남은 기간, 차트 표시와 표의 문구가 같은 날을 가리킨다', async () => {
    await open(BalanceView, 'depleting')
    const r = runwayNow()
    const [, m, d] = r.depletionDate!.split('-').map(Number)
    const label = `소진 예상 ${m}월 ${d}일`
    expect(text()).toContain(`${r.depletionDate!.replace(/-/g, '.')}에 잔액이 소진될 것으로 예상됩니다.`)
    expect(facts()['남은 기간']).toBe(`${r.runwayMonths}개월`)
    expect(chart().markers).toEqual([{ month: r.depletionMonth, label }])
    button('표로 보기').click()
    await pass()
    expect(Array.from(document.querySelectorAll('.chart-table__note')).map((e) => e.textContent)).toEqual([label])
  })
  it('월말이 0원보다 크면 이유를 설명하고, 0원 이하면 설명하지 않는다', async () => {
    const end = (v: number) => patched((d) => ({ monthlyBalances: (d.monthlyBalances as { month: string }[]).map((b) => (b.month === d.depletionMonth ? { ...b, endBalance: v } : b)) }))
    state.override[RUNWAY] = end(904_815)
    await open(BalanceView, 'depleting')
    expect(text()).toContain('말에는 904,815원이 될 것으로 예상됩니다.')
    state.wrapper!.unmount()
    state.override[RUNWAY] = end(-1)
    await open(BalanceView, 'depleting')
    expect(text()).not.toContain('0원 이하로 내려가지만')
  })
  it('12개월 밖의 소진일은 차트에 만들지 않고 5년에서 볼 수 있다고 알린다', async () => {
    state.override[RUNWAY] = patched({ depletionDate: '2029-03-05', depletionMonth: '2029-03', runwayDays: 802, runwayMonths: '26.3' })
    await open(BalanceView, 'depleting')
    expect(chart().markers).toEqual([])
    expect(text()).toContain('소진 예상 2029년 3월 5일은 전체 5년에서 확인할 수 있습니다.')
    button('전체 5년').click()
    await settle()
    expect(chart().markers).toEqual([{ month: '2029-03', label: '소진 예상 3월 5일' }])
    expect(text()).not.toContain('전체 5년에서 확인할 수')
  })
  it('일시 부족: 순현금흐름과 함께 부족 시작일·회복일을 보여 준다', async () => {
    await open(BalanceView, 'shortage')
    const r = runwayNow()
    expect(r.status).toBe('CASH_SHORTAGE')
    expect(facts()['부족 시작일']).toBe(r.shortageDate!.replace(/-/g, '.'))
    expect(chart().markers[0]!.label).toMatch(/^부족 예상/)
  })
  it('5년 안에 소진되지 않는 적자는 날짜를 만들지 않는다', async () => {
    await open(BalanceView, 'depletingBeyond')
    expect(text()).toContain('앞으로 5년 안에는 잔액이 소진되지 않습니다.')
    expect([chart().markers, facts()['남은 기간']]).toEqual([[], undefined])
  })
})

describe('예상 지출 상세', () => {
  it('펼칠 때 처음 한 번만 조회한다', async () => {
    await open(BalanceView)
    const b = button('예상 지출 상세')
    expect([b.getAttribute('aria-expanded'), count(FORECAST)]).toEqual(['false', 0])
    for (let i = 0; i < 3; i++) {
      b.click()
      await settle()
    }
    expect([b.getAttribute('aria-expanded'), count(FORECAST)]).toEqual(['true', 1])
    const body = document.getElementById('balance-detail-body')!
    expect(facts(body)).toMatchObject({ '월 고정비': '705,000원', '장기 예상 월 지출': '1,750,000원' })
    expect(text(body)).toContain('월세')
    expect(text(body)).toContain('매월 5일')
  })
  it('고정비를 구분할 수 없으면 0원이나 "없음"이라고 하지 않는다', async () => {
    await open(BalanceView, 'simpleAverage')
    button('예상 지출 상세').click()
    await settle()
    const body = document.getElementById('balance-detail-body')!
    expect(facts(body)['월 고정비']).toBe('고정비를 구분할 수 없습니다.')
    expect(Object.keys(facts(body))).toContain('하루 평균 지출')
    expect(text(body)).not.toContain('고정비가 없습니다.')
  })
  it('직전 달 결과면 이번 달 예상 지출은 "확인할 수 없음"이다', async () => {
    await open(BalanceView, 'snapshotPrevious')
    button('예상 지출 상세').click()
    await settle()
    expect(facts(document.getElementById('balance-detail-body')!)['2026년 12월 예상 지출']).toBe('확인할 수 없음')
  })
  it('낮은 신뢰도와 오래된 결과는 둘 다 요약에 한 번만 나오고 상세에서 되풀이하지 않는다', async () => {
    const LOW = '거래 내역이 충분하지 않아 분석 결과가 실제와 다를 수 있습니다.'
    state.override[RUNWAY] = patched((d) => ({ forecast: { ...(d.forecast as object), lowConfidence: true } }))
    state.override[FORECAST] = patched({ lowConfidence: true })
    await open(BalanceView, 'snapshotOld')
    button('예상 지출 상세').click()
    await settle()
    expect(facts(document.getElementById('balance-detail-body')!)['월 고정비']).toBe('705,000원')
    const summary = document.getElementById('balance-summary')!.closest('section')!
    expect(count(FORECAST)).toBe(1)
    for (const t of [LOW, '7일 이상 지난 분석 결과입니다.']) {
      expect(text().split(t), t).toHaveLength(2)
      expect(text(summary)).toContain(t)
    }
  })
  it('실패는 상세 안에서만 알리고 다시 시도할 수 있다', async () => {
    await open(BalanceView, 'forecastError')
    button('예상 지출 상세').click()
    await settle()
    expect(text()).toContain('예상 지출을 불러오지 못했습니다.')
    expect(document.querySelector('.fake-line')).not.toBeNull()
    button('다시 시도').click()
    await settle()
    expect([count(FORECAST), count(RUNWAY)]).toEqual([2, 1])
  })
})

describe('결과를 보여 줄 수 없는 상태', () => {
  it('미등록: 안내와 등록 이동만 보이고 런웨이를 요청하지 않는다', async () => {
    await open(BalanceView, 'normal', B)
    expect(text()).toBe('재무정보를 등록하면 잔액 전망과 예산을 확인할 수 있습니다.내 재무정보 등록')
    expect(document.querySelector('a[href="/finance"]')).not.toBeNull()
    expect(state.calls.map((c) => c.url)).toEqual([PROFILE])
  })
  it.each([
    ['거래 부족', 'insufficient', '분석을 하려면 최소 30일의 거래 데이터가 필요합니다.'],
    ['범위 초과', 'outOfRange', '계산 결과가 표시할 수 있는 금액 범위를 넘었습니다.'],
  ] as const)('%s: 현재 잔액은 보이고 서버 문구만 둔다([다시 시도] 없음)', async (_, scenario, message) => {
    await open(BalanceView, scenario)
    expect(facts()['현재 잔액']).toBe('5,000,000원')
    expect(facts()['월 순현금흐름']).toBe('확인할 수 없음')
    expect(text()).toContain(message)
    expect(find('다시 시도')).toBeUndefined()
  })
  it('런웨이만 실패하면 그 카드만, 둘 다 실패하면 위에서 한 번만 다시 시도한다', async () => {
    await open(BalanceView, 'runwayError')
    expect(facts()['현재 잔액']).toBe('5,000,000원')
    expect(document.querySelectorAll('.card-failure')).toHaveLength(1)
    state.wrapper!.unmount()
    state.override[PROFILE] = FAIL
    await open(BalanceView, 'runwayError')
    expect(document.querySelectorAll('.card-failure')).toHaveLength(1)
    state.override = {}
    const before = state.calls.length
    button('다시 시도').focus()
    button('다시 시도').click()
    await settle()
    expect(state.calls.slice(before).map((c) => c.url)).toEqual([PROFILE, RUNWAY])
    expect(document.activeElement).not.toBe(document.body)
  })
  it('재무정보만 실패하면 전망은 보여 준다', async () => {
    state.override[PROFILE] = FAIL
    await open(BalanceView)
    expect(facts()['현재 잔액']).toBe('확인할 수 없음')
    expect(facts()['월 순현금흐름']).toBe('+750,000원')
  })
  it('429면 서버가 정한 시간 동안 다시 시도할 수 없다', async () => {
    state.override[RUNWAY] = () => error(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다.', {}, { 'retry-after': '30' })
    await open(BalanceView)
    expect(button('다시 시도').disabled).toBe(true)
    await pass(30_000)
    expect(button('다시 시도').disabled).toBe(false)
    expect(count(RUNWAY)).toBe(1)
  })
})

describe('분석 대기와 계정', () => {
  it('완료되면 자동으로 결과를 보여 주고 알린다', async () => {
    await open(BalanceView, 'pendingThenReady')
    expect(text()).toContain('거래 내역을 분석하고 있습니다.')
    expect(document.getElementById('balance-summary')).toBeNull()
    await pass(9_000)
    await settle()
    expect(document.querySelector('.fake-line')).not.toBeNull()
    expect(document.querySelector('[role="status"]')!.textContent).toBe('분석 결과가 표시되었습니다.')
  })
  it('60초 뒤 자동 확인을 멈추고 직접 확인할 수 있다', async () => {
    await open(BalanceView, 'pending')
    await pass(61_000)
    const n = count(RUNWAY)
    await pass(20_000)
    expect(count(RUNWAY)).toBe(n)
    button('다시 확인하기').click()
    await settle()
    expect(count(RUNWAY)).toBe(n + 1)
  })
  it('로그아웃하면 늦은 응답을 버리고 값을 남기지 않는다', async () => {
    let release = () => {}
    state.override[RUNWAY] = (_, real) => new Promise((r) => (release = () => r(real())))
    await open(BalanceView)
    useAuthStore().endSession()
    release()
    await settle()
    expect(text()).not.toMatch(/\d원/)
  })
  it('비정기 소득: 확정 기준 값 옆에 예상 소득 기준을 보조로 둔다', async () => {
    state.override[RUNWAY] = patched({ expectedMonthlyIncome: 1_000_000, expectedNetCashflow: 300_000 })
    await open(BalanceView, 'normal', IRREGULAR)
    expect(text()).toContain('예상 소득 기준 +300,000원')
    expect(text()).toContain('잔액 기준일이 35일 넘게 지났습니다.')
  })
})
