// 12개월·5년 차트와 비교 차트: 월 글자 간격, 점 표시, 날짜 표시, 두 선의 값과 구분, 표. 홈 차트의 기본값이 그대로인지도 본다.
import { mount } from '@vue/test-utils'
import type { ChartConfiguration, Plugin } from 'chart.js'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { MonthlyBalance } from '@/api/types'
import BalanceCompareCanvas from '../BalanceCompareCanvas.vue'
import BalanceLineCanvas from '../BalanceLineCanvas.vue'
import ChartWithTable from '../ChartWithTable.vue'
import { markerPadding, markerPlugin, monthTickText } from '../longChart'

type Line = ChartConfiguration<'line'>
const fake = vi.hoisted(() => ({ configs: [] as unknown[] }))
vi.mock('chart.js', () => {
  class Chart {
    static register() {}
    update() {}
    destroy() {}
    constructor(_: unknown, config: unknown) {
      fake.configs.push(config)
    }
  }
  return { Chart, LineController: {}, LineElement: {}, PointElement: {}, CategoryScale: {}, LinearScale: {}, Filler: {}, Tooltip: {} }
})
const last = () => fake.configs[fake.configs.length - 1] as Line
const months = (n: number) => Array.from({ length: n }, (_, i) => `${2026 + Math.floor((11 + i) / 12)}-${String(((11 + i) % 12) + 1).padStart(2, '0')}`)
const series = (n: number, value: (i: number) => number): MonthlyBalance[] => months(n).map((month, i) => ({ month, endBalance: value(i) }))

beforeEach(() => {
  fake.configs.length = 0
  HTMLCanvasElement.prototype.getContext = vi.fn<() => unknown>(() => ({})) as never
})

describe('월 글자', () => {
  const shown = (n: number, width: number) => months(n).map((_, i) => monthTickText(months(n), i, width)).filter((t) => t !== null)
  it('넓으면 13개를 모두, 좁으면 같은 간격으로 보이고 해가 바뀔 때 연도를 붙인다', () => {
    expect(shown(13, 700)).toHaveLength(13)
    expect(shown(13, 700).slice(0, 3)).toEqual([['12월', '2026년'], ['1월', '2027년'], '2월'])
    expect(shown(13, 254)).toEqual([['12월', '2026년'], ['4월', '2027년'], '8월', '12월'])
  })
  it('60개월은 1월만 보이고 5개다', () => {
    expect(shown(60, 700)).toEqual([2027, 2028, 2029, 2030, 2031].map((y) => ['1월', `${y}년`]))
  })
})

describe('잔액 차트', () => {
  it('홈처럼 속성을 넘기지 않으면 점·축 설정이 그대로이고 표시 부품이 없다', () => {
    mount(BalanceLineCanvas, { props: { points: series(7, (i) => i) } })
    expect(last().data.datasets[0]).toMatchObject({ pointRadius: 4 })
    expect(last().plugins).toBeUndefined()
    expect(last().options!.scales!.x!.ticks).toEqual({ autoSkip: false, maxRotation: 0, color: '', padding: 4 })
  })
  it('60개월이면 점을 숨기고 값은 모두 넘긴다. 13개월은 점을 보인다', () => {
    mount(BalanceLineCanvas, { props: { points: series(60, (i) => 100 - i * 3), long: true } })
    expect(last().data.datasets[0]!.data).toEqual(Array.from({ length: 60 }, (_, i) => 100 - i * 3))
    expect(last().data.datasets[0]).toMatchObject({ pointRadius: 0, pointHoverRadius: 6 })
    mount(BalanceLineCanvas, { props: { points: series(13, () => 0), long: true } })
    expect(last().data.datasets[0]).toMatchObject({ pointRadius: 4 })
  })
  it('날짜 표시는 그 달의 자리에 글자만 그리고, 없는 달은 그리지 않는다', () => {
    const ctx = { save: vi.fn<() => void>(), restore: vi.fn<() => void>(), setLineDash: vi.fn<() => void>(), beginPath: vi.fn<() => void>(), moveTo: vi.fn<(x: number, y: number) => void>(), lineTo: vi.fn<() => void>(), stroke: vi.fn<() => void>(), fillRect: vi.fn<(x: number, y: number, w: number, h: number) => void>(), fillText: vi.fn<(t: string, x: number, y: number) => void>(), measureText: () => ({ width: 100 }) }
    const plugin = markerPlugin([{ month: '2027-12', label: '소진 예상 12월 9일' }, { month: '2030-01', label: '없는 달' }], months(13), { danger: 'red', surface: 'white', font: 'x' } as never)
    const chart = { ctx, chartArea: { top: 0, bottom: 100, left: 50, right: 300 }, scales: { x: { getPixelForValue: (i: number) => 50 + i * 20 } } }
    ;(plugin as Required<Pick<Plugin<'line'>, 'afterDatasetsDraw'>>).afterDatasetsDraw(chart as never, {} as never, {} as never, false as never)
    expect(ctx.moveTo.mock.calls).toEqual([[290, 0]])
    expect(ctx.fillText.mock.calls.map((c) => c[0])).toEqual(['소진 예상 12월 9일'])
    const [x, , w] = ctx.fillRect.mock.calls[0]!
    expect(x + w).toBeLessThanOrEqual(300)
  })
  it('날짜 글자는 그림 위에 줄을 나눠 두고, 그만큼만 자리를 비운다', () => {
    const boxes: number[] = []
    const ctx = { save() {}, restore() {}, setLineDash() {}, beginPath() {}, moveTo() {}, lineTo() {}, stroke() {}, fillText() {}, fillRect: (_x: number, y: number, _w: number, h: number) => boxes.push(y, y + h), measureText: () => ({ width: 100 }) }
    const two = [{ month: '2026-12', label: '기존' }, { month: '2030-01', label: '없는 달' }, { month: '2026-12', label: '변경' }]
    const top = markerPadding(two, months(13))
    const chart = { ctx, chartArea: { top, bottom: 300, left: 50, right: 300 }, scales: { x: { getPixelForValue: () => 50 } } }
    const plugin = markerPlugin(two, months(13), { danger: 'red', surface: 'white', font: 'x' } as never)
    ;(plugin as Required<Pick<Plugin<'line'>, 'afterDatasetsDraw'>>).afterDatasetsDraw(chart as never, {} as never, {} as never, false as never)
    expect(boxes).toHaveLength(4)
    expect(boxes[0]).toBeGreaterThanOrEqual(0)
    expect(boxes[2]).toBeGreaterThanOrEqual(boxes[1]!)
    expect(boxes[3]).toBeLessThanOrEqual(top - 8)
    const padding = (markers: typeof two) => {
      mount(BalanceLineCanvas, { props: { points: series(13, () => 0), long: true, markers } })
      return (last().options!.layout!.padding as { top: number }).top
    }
    expect([padding([]), padding(two)]).toEqual([8, top])
  })
})

describe('비교 차트', () => {
  const current = series(13, (i) => 1_000 + i)
  const changed = series(13, (i) => 1_000 - i * 200)
  it('두 응답의 값을 그대로 쓰고 점선·실선과 점 모양으로 구분한다', () => {
    const w = mount(BalanceCompareCanvas, { props: { current, changed, markers: [] } })
    const [after, before] = last().data.datasets
    expect([after!.label, after!.data, before!.label, before!.data]).toEqual(['변경 소득', changed.map((b) => b.endBalance), '기존 소득', current.map((b) => b.endBalance)])
    expect([(after as { borderDash?: number[] }).borderDash, (before as { borderDash?: number[] }).borderDash, (before as { pointStyle?: string }).pointStyle]).toEqual([undefined, [6, 4], 'rectRot'])
    expect(w.find('canvas').attributes('aria-label')).toBe('월말 예상 잔액 비교 차트. 2027년 12월 말 기존 소득 1,012원, 변경 소득 −1,400원.')
  })
  it('툴팁은 월말 이름과 두 소득의 서버 금액이다', () => {
    mount(BalanceCompareCanvas, { props: { current, changed, markers: [] } })
    const cb = last().options!.plugins!.tooltip!.callbacks!
    const item = (datasetIndex: number) => ({ dataIndex: 12, datasetIndex }) as never
    expect(cb.title!.call({} as never, [item(0)])).toBe('2027년 12월 말')
    expect([1, 0].map((i) => cb.label!.call({} as never, item(i)))).toEqual(['기존 소득 1,012원', '변경 소득 −1,400원'])
  })
  it.each([
    ['모두 0원', () => 0],
    ['모두 음수', (i: number) => -100 - i],
    ['큰 금액', (i: number) => 9_007_199_254_740_000 + i],
  ])('%s이어도 축 안에 모든 값이 들어간다', (_, f) => {
    mount(BalanceCompareCanvas, { props: { current: series(13, f), changed: series(13, f), markers: [] } })
    const y = last().options!.scales!.y as { min: number; max: number }
    for (let i = 0; i < 13; i++) expect(f(i) >= y.min && f(i) <= y.max).toBe(true)
  })
})

describe('표', () => {
  it('열이 3개면 둘째 값을, 기본은 2열이고 스크롤 영역이 아니다', async () => {
    const rows = [{ key: 'a', name: '1월', value: '1원', second: { value: '−2원', negative: true }, notes: ['소진 예상 1월 3일'] }]
    const w = mount(ChartWithTable, { props: { caption: '비교', columns: ['월', '기존', '변경'], rows, failed: true } })
    expect(w.findAll('tbody td').map((t) => [t.text(), t.classes('chart-table__negative')])).toEqual([['1원', false], ['−2원', true]])
    expect(w.find('tbody th').text()).toBe('1월소진 예상 1월 3일')
    const plain = mount(ChartWithTable, { props: { caption: '표', columns: ['월', '값'], rows: [{ key: 'a', name: '1월', value: '1원' }], failed: true } })
    expect([plain.findAll('th').length, plain.findAll('td').length, plain.find('[tabindex]').exists(), plain.find('.chart-table__note').exists()]).toEqual([3, 1, false, false])
  })
})
