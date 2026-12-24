// 도넛과 월별 막대가 Chart에 넘기는 값. 실제 그림은 브라우저에서 확인한다.
import { mount, type VueWrapper } from '@vue/test-utils'
import type { ChartConfiguration } from 'chart.js'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import CategoryDonutCanvas from '../CategoryDonutCanvas.vue'
import MonthlyBarCanvas from '../MonthlyBarCanvas.vue'

const fake = vi.hoisted(() => ({ made: [] as { config: unknown; destroy: () => void }[], registered: [] as string[], fail: false }))
vi.mock('chart.js', () => {
  class Chart {
    static register(...items: { id: string }[]) {
      fake.registered.push(...items.map((i) => i.id))
    }
    data: unknown
    options: unknown
    update = vi.fn<() => void>()
    destroy = vi.fn<() => void>()
    constructor(_el: unknown, public config: { data: unknown; options: unknown }) {
      if (fake.fail) throw new Error('차트 생성 실패')
      this.data = config.data
      this.options = config.options
      fake.made.push(this)
    }
  }
  const names = ['BarController', 'BarElement', 'DoughnutController', 'ArcElement', 'CategoryScale', 'LinearScale', 'Tooltip']
  return { Chart, ...Object.fromEntries(names.map((id) => [id, { id }])) }
})

let wrapper: VueWrapper
beforeEach(() => {
  fake.made.length = 0
  fake.fail = false
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue({} as never)
})
afterEach(() => {
  wrapper.unmount()
  vi.restoreAllMocks()
})
const config = <T extends 'bar' | 'doughnut'>() => fake.made[fake.made.length - 1]!.config as ChartConfiguration<T>
const bars = (...amounts: number[]) => amounts.map((amount, i) => ({ month: `2026-${String(7 + i).padStart(2, '0')}`, name: `${7 + i}월`, amount, partial: i === amounts.length - 1 }))
const openBars = (...amounts: number[]) => (wrapper = mount(MonthlyBarCanvas, { props: { bars: bars(...amounts), label: '요약' } }))

describe('월별 막대', () => {
  it('받은 값을 순서대로 넘기고 0원에서 시작한다. 끝나지 않은 달만 옅게 칠한다', () => {
    openBars(0, 0, 1_505_900, 1_591_900, 1_931_900, 1_406_900)
    const c = config<'bar'>()
    expect(c.data.datasets[0]!.data).toEqual([0, 0, 1_505_900, 1_591_900, 1_931_900, 1_406_900])
    expect(c.data.labels).toEqual([['7월', '2026년'], '8월', '9월', '10월', '11월', '12월'])
    expect([c.options!.scales!.y!.min, c.options!.scales!.y!.max]).toEqual([0, 2_000_000])
    expect(c.options!.scales!.x!.ticks).toMatchObject({ autoSkip: true, maxRotation: 0 }) // 좁은 폭에서 월 글자가 맞붙지 않게
    const colors = c.data.datasets[0]!.backgroundColor as string[]
    expect([new Set(colors.slice(0, 5)).size, colors[5] !== colors[0]]).toEqual([1, true])
  })

  it('모두 0원이거나 아주 큰 금액이어도 축이 0원에서 시작한다', () => {
    openBars(0, 0, 0)
    expect([config<'bar'>().options!.scales!.y!.min, Number(config<'bar'>().options!.scales!.y!.max) > 0]).toEqual([0, true])
    wrapper.unmount()
    openBars(987_654_321_098, 900_000_000_000)
    expect([config<'bar'>().options!.scales!.y!.min, Number(config<'bar'>().options!.scales!.y!.max) >= 987_654_321_098]).toEqual([0, true])
  })

  it('툴팁은 받은 달 이름과 원 단위 금액이다', () => {
    openBars(1_505_900, 1_406_900)
    const cb = config<'bar'>().options!.plugins!.tooltip!.callbacks as unknown as { title: (i: { dataIndex: number }[]) => string; label: (i: { dataIndex: number }) => string }
    expect([cb.title([{ dataIndex: 1 }]), cb.label({ dataIndex: 1 })]).toEqual(['8월', '1,406,900원'])
  })

  it('끝나지 않은 달에만 점선 테두리를 그린다(높이가 없으면 그리지 않음)', () => {
    openBars(1_505_900, 1_406_900)
    const plugin = config<'bar'>().plugins![0]!
    const draw = (base: number) => {
      const ctx = { save: vi.fn<() => void>(), restore: vi.fn<() => void>(), setLineDash: vi.fn<(v: number[]) => void>(), strokeRect: vi.fn<(...v: number[]) => void>() }
      const bar = (x: number) => ({ getProps: () => ({ x, y: 40, base, width: 20 }) })
      plugin.afterDatasetsDraw!({ ctx, getDatasetMeta: () => ({ data: [bar(10), bar(50)] }) } as never, {} as never, {} as never, false as never)
      return ctx
    }
    const drawn = draw(100)
    expect(drawn.strokeRect).toHaveBeenCalledTimes(1)
    expect(drawn.strokeRect.mock.calls[0]).toEqual([40.75, 40.75, 18.5, 59.25])
    expect(draw(40).strokeRect).not.toHaveBeenCalled()
  })
})

describe('카테고리 도넛', () => {
  const amounts = Array.from({ length: 20 }, (_, i) => 1_000 * (20 - i))
  it('카테고리 20개를 합치지 않고 조각 20개로 넘긴다', () => {
    wrapper = mount(CategoryDonutCanvas, { props: { amounts, colors: amounts.map(() => '#d5dce3'), label: '요약' } })
    expect(config<'doughnut'>().data.datasets[0]!.data).toEqual(amounts)
    expect(wrapper.find('canvas').attributes()).toMatchObject({ role: 'img', 'aria-label': '요약' })
  })

  it('가리킨 조각의 순서만 알리고, 벗어나면 비운다', () => {
    wrapper = mount(CategoryDonutCanvas, { props: { amounts, colors: [], label: '' } })
    const tooltip = config<'doughnut'>().options!.plugins!.tooltip as unknown as { external: (a: unknown) => void }
    tooltip.external({ tooltip: { opacity: 1, dataPoints: [{ dataIndex: 7 }] } })
    tooltip.external({ tooltip: { opacity: 0, dataPoints: [{ dataIndex: 7 }] } })
    expect(wrapper.emitted('point')).toEqual([[7], [null]])
  })

  it('그릴 수 없으면 알린다', () => {
    fake.fail = true
    wrapper = mount(CategoryDonutCanvas, { props: { amounts, colors: [], label: '' } })
    expect(wrapper.emitted('failed')).toHaveLength(1)
  })

  it('필요한 구성 요소만 등록한다', () => {
    wrapper = mount(CategoryDonutCanvas, { props: { amounts, colors: [], label: '' } })
    expect([...new Set(fake.registered)].sort()).toEqual(['ArcElement', 'BarController', 'BarElement', 'CategoryScale', 'DoughnutController', 'LinearScale', 'Tooltip'])
  })
})
