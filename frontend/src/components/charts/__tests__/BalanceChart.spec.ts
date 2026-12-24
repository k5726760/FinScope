// 차트 생성·갱신·제거, 표 전환, 차트를 그릴 수 없을 때. 실제 그림은 브라우저에서 확인하고 여기서는 Chart에 넘긴 값과 호출만 본다.
import { mount, type VueWrapper } from '@vue/test-utils'
import type { ChartConfiguration } from 'chart.js'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { MonthlyBalance } from '@/api/types'
import BalanceChart from '../BalanceChart.vue'

interface FakeChart {
  config: ChartConfiguration<'line'>
  data: ChartConfiguration<'line'>['data']
  options: ChartConfiguration<'line'>['options']
  update: ReturnType<typeof vi.fn>
  destroy: ReturnType<typeof vi.fn>
}
const fake = vi.hoisted(() => ({ made: [] as unknown[], registered: [] as string[], fail: false }))

vi.mock('chart.js', () => {
  class Chart {
    static register(...items: { id: string }[]) {
      fake.registered.push(...items.map((i) => i.id))
    }
    data: unknown
    options: unknown
    update = vi.fn<(mode?: string) => void>()
    destroy = vi.fn<() => void>()
    constructor(_el: unknown, public config: { data: unknown; options: unknown }) {
      if (fake.fail) throw new Error('차트 생성 실패')
      this.data = config.data
      this.options = config.options
      fake.made.push(this)
    }
  }
  const part = (id: string) => ({ id })
  return {
    Chart,
    LineController: part('line'),
    LineElement: part('lineElement'),
    PointElement: part('point'),
    CategoryScale: part('category'),
    LinearScale: part('linear'),
    Filler: part('filler'),
    Tooltip: part('tooltip'),
  }
})

const charts = () => fake.made as FakeChart[]
const alive = () => charts().filter((c) => c.destroy.mock.calls.length === 0)
const series = (...values: number[]): MonthlyBalance[] =>
  values.map((endBalance, i) => ({ month: `${2026 + Math.floor((11 + i) / 12)}-${String(((11 + i) % 12) + 1).padStart(2, '0')}`, endBalance }))
const SEVEN = series(5_000_000, 4_100_001, 3_200_002, 1_300_003, 400_004, -499_995, -1_399_994)

let wrapper: VueWrapper
async function open(points: MonthlyBalance[], ready = '.chart-canvas canvas'): Promise<void> {
  wrapper = mount(BalanceChart, { props: { points }, attachTo: document.body })
  await vi.waitFor(() => expect(wrapper.find(ready).exists()).toBe(true))
}
const cells = () => wrapper.findAll('tbody tr').map((r) => [r.find('th').text(), r.find('td').text()])

beforeEach(() => {
  fake.made.length = 0
  fake.fail = false
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue({} as never)
})
afterEach(() => {
  wrapper.unmount()
  vi.restoreAllMocks()
})

describe('차트 데이터', () => {
  it('받은 점을 순서·개수·금액 그대로 한 번만 그리고 직선으로 잇는다', async () => {
    await open(SEVEN)
    expect(charts()).toHaveLength(1)
    const set = charts()[0]!.data.datasets[0]!
    expect(set.data).toEqual(SEVEN.map((p) => p.endBalance))
    expect(set.tension).toBe(0)
    expect(charts()[0]!.data.labels).toHaveLength(7)
    expect(wrapper.find('.balance-chart__last').text()).toContain('2027년 6월 말')
    expect(wrapper.find('.balance-chart__last strong').text()).toBe('−1,399,994원')
    expect(wrapper.find('canvas').attributes('aria-label')).toBe('월말 예상 잔액 차트. 2026년 12월 말 5,000,000원, 2027년 6월 말 −1,399,994원.')
  })

  it('선 차트에 필요한 구성 요소만 등록한다', () => {
    expect([...fake.registered].sort()).toEqual(['category', 'filler', 'line', 'lineElement', 'linear', 'point', 'tooltip'])
  })

  it('음수가 있을 때만 0원에서 영역을 나누고 음수 달의 점을 채운다', async () => {
    await open(SEVEN)
    const minus = charts()[0]!.data.datasets[0]!
    expect(minus.fill).toMatchObject({ target: 'origin' })
    expect(new Set((minus.pointBackgroundColor as string[]).slice(0, 5)).size).toBe(1)
    wrapper.unmount()
    await open(series(0, 0, 0, 0, 0, 0, 0))
    expect(charts()[1]!.data.datasets[0]!.fill).toBe('start')
    expect(wrapper.find('.balance-chart__last strong').text()).toBe('0원')
  })

  it('툴팁은 월과 줄이지 않은 금액을 보여 준다', async () => {
    await open(series(999_999_999_999, 999_999_999_998))
    const { title, label } = charts()[0]!.options!.plugins!.tooltip!.callbacks as unknown as {
      title: (i: { dataIndex: number }[]) => string
      label: (i: { dataIndex: number }) => string
    }
    expect(title([{ dataIndex: 1 }])).toBe('2027년 1월 말')
    expect(label({ dataIndex: 1 })).toBe('999,999,999,998원')
  })
})

describe('갱신과 정리', () => {
  it('값이 바뀌면 새로 만들지 않고 같은 차트를 고친다', async () => {
    await open(SEVEN)
    await Promise.resolve()
    const chart = charts()[0]!
    chart.update.mockClear()
    await wrapper.setProps({ points: series(1, 2, 3, 4, 5, 6, 7) })
    expect(charts()).toHaveLength(1)
    expect(chart.data.datasets[0]!.data).toEqual([1, 2, 3, 4, 5, 6, 7])
    expect(chart.update).toHaveBeenCalledExactlyOnceWith('none')
  })

  it('화면을 떠나면 차트를 없앤다', async () => {
    await open(SEVEN)
    wrapper.unmount()
    expect(charts()[0]!.destroy).toHaveBeenCalledOnce()
    expect(alive()).toHaveLength(0)
  })

  it('차트 파일을 받는 중에 떠나면 차트를 만들지 않는다', async () => {
    wrapper = mount(BalanceChart, { props: { points: SEVEN } })
    wrapper.unmount()
    await new Promise((r) => setTimeout(r, 20))
    expect(charts()).toHaveLength(0)
  })
})

describe('표', () => {
  it('차트와 같은 값·순서의 표로 바꾸고 다시 차트로 돌아온다. 포커스는 버튼에 남는다', async () => {
    await open(SEVEN)
    const button = wrapper.find('button')
    expect(button.text()).toContain('표로 보기')
    button.element.focus()
    await button.trigger('click')
    expect(cells()).toEqual([
      ['2026년 12월', '5,000,000원'],
      ['2027년 1월', '4,100,001원'],
      ['2027년 2월', '3,200,002원'],
      ['2027년 3월', '1,300,003원'],
      ['2027년 4월', '400,004원'],
      ['2027년 5월', '−499,995원'],
      ['2027년 6월', '−1,399,994원'],
    ])
    expect(wrapper.find('caption').text()).toBe('월말 예상 잔액')
    expect(wrapper.find('canvas').exists()).toBe(false)
    expect(alive()).toHaveLength(0)
    expect(button.text()).toContain('차트로 보기')
    expect(document.activeElement).toBe(button.element)
    await button.trigger('click')
    expect(wrapper.find('table').exists()).toBe(false)
    expect(alive()).toHaveLength(1)
  })

  it('차트를 만들지 못하면 같은 값을 표로 보여 주고 전환 버튼은 두지 않는다', async () => {
    fake.fail = true
    await open(SEVEN, 'table')
    expect(cells()).toHaveLength(7)
    expect(wrapper.find('canvas').exists()).toBe(false)
    expect(wrapper.find('button').exists()).toBe(false)
  })

  it('캔버스를 쓸 수 없어도 표를 보여 준다', async () => {
    vi.mocked(HTMLCanvasElement.prototype.getContext).mockReturnValue(null)
    await open(SEVEN, 'table')
    expect(cells()[6]).toEqual(['2027년 6월', '−1,399,994원'])
    expect(charts()).toHaveLength(0)
  })
})
