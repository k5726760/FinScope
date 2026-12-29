// 소득 변화 분석 화면: 입력과 오류, 결과, 비교 기준 확인, 중복·늦은 응답, 조건 변경, 분석 대기, 계정 전환.
// 정상 계산의 기대값은 Mock과 따로 손으로 계산했다: 소득 2,500,000 · 지출 1,750,000 · 목표 저축 300,000 · 12월(31일).
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { A, B, bodies, button, count, error, FAIL, facts, find, IRREGULAR, open, pass, patched, PROFILE, RUNWAY, settle, setup, SIMULATION, state, teardown, text, type Reply } from '@/features/balance/__tests__/pageHarness'
import { handleFinanceMock } from '@/mocks/financeMocks'
import { useAuthStore } from '@/stores/auth'
import IncomeView from '../IncomeView.vue'

interface CanvasProps { current: { month: string; endBalance: number }[]; changed: { month: string; endBalance: number }[]; markers: { month: string; label: string }[] }
const canvas = vi.hoisted(() => ({ props: null as unknown }))
vi.mock('@/components/charts/BalanceCompareCanvas.vue', () => ({
  default: {
    props: ['current', 'changed', 'markers'],
    setup(props: unknown) {
      canvas.props = props
    },
    template: '<div class="fake-compare" />',
  },
}))
const chart = () => canvas.props as CanvasProps
const drawn = () => document.querySelector('.fake-compare') !== null

const field = (name: string) => document.querySelector<HTMLInputElement>(`[data-field="${name}"] input, [data-field="${name}"] select`)!
async function type(name: string, value: string): Promise<void> {
  const el = field(name)
  el.value = value
  el.dispatchEvent(new Event(el.tagName === 'SELECT' ? 'change' : 'input'))
  await pass()
}
async function submit(): Promise<void> {
  button('전망 비교하기').click()
  await settle()
}
async function compare(income: string, savings?: string): Promise<void> {
  await type('requestedMonthlyIncome', income)
  if (savings !== undefined) await type('targetSavings', savings)
  await submit()
}
const part = (id: string) => text(document.getElementById(id)!.closest('section')!)
/** 다른 탭에서 재무정보를 바꾼 것처럼 버전을 올린다. */
function editProfile(balance: number): void {
  const now = handleFinanceMock('get', PROFILE, undefined, {}, A, true, false)!
  const { monthlyIncome: _m, staleBalance: _s, updatedAt: _u, ...data } = now.data as Record<string, unknown>
  const r = handleFinanceMock('put', PROFILE, JSON.stringify({ ...data, currentBalance: balance }), { 'If-Match': now.headers!.etag }, A, true, false)!
  if (r.status !== 200) throw new Error(`재무정보 변경 실패 ${r.status}`)
}

beforeEach(setup)
afterEach(teardown)

describe('처음 화면', () => {
  it('현재 월 소득은 입력란이 아니고, 변경 월 소득은 비어 있으며, 저축은 재무정보 값이다', async () => {
    await open(IncomeView)
    expect(facts()['현재 월 소득']).toBe('2,500,000원')
    expect([field('requestedMonthlyIncome').value, field('targetSavings').value]).toEqual(['', '300,000'])
    expect(document.querySelectorAll('.money-field input')).toHaveLength(2)
    expect(text()).toContain('계산 결과는 저장되지 않으며 재무정보도 바뀌지 않습니다.')
    expect([button('상세 조건').getAttribute('aria-expanded'), count(SIMULATION)]).toEqual(['false', 0])
  })
  it('미등록이면 입력란과 버튼을 만들지 않는다', async () => {
    await open(IncomeView, 'normal', B)
    expect(document.querySelectorAll('input, button')).toHaveLength(0)
    expect(text()).toContain('재무정보를 등록하면')
  })
  it('거래가 부족하면 서버 문구를 보이고 제출할 수 없다', async () => {
    await open(IncomeView, 'insufficient')
    expect(text()).toContain('분석을 하려면 최소 30일의 거래 데이터가 필요합니다.')
    expect(button('전망 비교하기').disabled).toBe(true)
  })
})

describe('입력', () => {
  it('비어 있으면 보내지 않고 입력란에 오류를 연결하고 초점을 옮긴다', async () => {
    await open(IncomeView)
    await submit()
    const el = field('requestedMonthlyIncome')
    expect(count(SIMULATION)).toBe(0)
    expect(document.activeElement).toBe(el)
    expect(document.getElementById(el.getAttribute('aria-describedby')!)!.textContent).toBe('변경할 월 소득을 입력해 주세요.')
    await type('requestedMonthlyIncome', '1')
    expect(el.getAttribute('aria-invalid')).toBeNull()
  })
  it.each([['-1', '숫자만'], ['1.5', '숫자만'], ['1234567890123', '999,999,999,999원 이하']])('%s은 값을 바꾸지 않고 거부한다', async (raw, message) => {
    await open(IncomeView)
    await type('requestedMonthlyIncome', raw)
    expect([field('requestedMonthlyIncome').value, text().includes(message)]).toEqual(['', true])
  })
  it('비운 저축은 null, 0은 0으로 보내고 금액을 조회 주소에 넣지 않는다', async () => {
    await open(IncomeView)
    await compare('3500000', '')
    await compare('3500000', '0')
    expect(bodies()).toEqual([{ requestedMonthlyIncome: 3_500_000, targetSavings: null }, { requestedMonthlyIncome: 3_500_000, targetSavings: 0 }])
    expect(state.calls.every((c) => !/\d/.test(c.url))).toBe(true)
  })
  it('비정기 소득 사용자는 상세 조건이 펼쳐져 있고 유형을 골라야 비교한다', async () => {
    await open(IncomeView, 'normal', IRREGULAR)
    expect(button('상세 조건').getAttribute('aria-expanded')).toBe('true')
    expect(text()).toContain('비정기 소득은 월 소득 0원으로 계산합니다.')
    await compare('2000000')
    expect([count(SIMULATION), document.activeElement]).toEqual([0, field('payCycle')])
    await type('payCycle', 'MONTHLY')
    await submit()
    expect([count(SIMULATION), document.activeElement]).toEqual([0, field('payday')])
    await type('payday', '10')
    await submit()
    expect(bodies()).toEqual([{ requestedMonthlyIncome: 2_000_000, targetSavings: 0, payCycle: 'MONTHLY', payday: 10 }])
  })
  it('유형을 바꾸면 이전 유형의 값을 보내지 않는다', async () => {
    await open(IncomeView)
    await type('payCycle', 'WEEKLY')
    await type('payAnchorDate', '2026-12-04')
    await type('payCycle', 'DAILY')
    for (const i of document.querySelectorAll<HTMLInputElement>('.days__item input')) {
      if (i.nextElementSibling!.textContent === '일') continue
      i.click()
      await pass()
    }
    await compare('3000000')
    expect(bodies()[0]).toEqual({ requestedMonthlyIncome: 3_000_000, targetSavings: 300_000, payCycle: 'DAILY', workDays: ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT'] })
  })
  it('서버의 입력 오류를 해당 입력란에 연결하고 입력값을 유지한다', async () => {
    await open(IncomeView)
    await type('payCycle', 'NONE')
    await compare('1000000')
    expect(text(field('requestedMonthlyIncome').closest('[data-field]')!)).toContain('월 소득은 0원이어야 합니다.')
    expect([field('requestedMonthlyIncome').value, document.activeElement, find('다시 시도')]).toEqual(['1,000,000', field('requestedMonthlyIncome'), undefined])
  })
})

describe('결과', () => {
  it('낮은 신뢰도는 비교 결과에 한 번 알리고 정상 결과에는 없다', async () => {
    const LOW = '거래 내역이 충분하지 않아 분석 결과가 실제와 다를 수 있습니다.'
    await open(IncomeView, 'lowConfidence')
    expect(text()).not.toContain(LOW)
    await compare('3000000')
    expect(text().split(LOW)).toHaveLength(2)
    state.wrapper!.unmount()
    await open(IncomeView)
    await compare('3000000')
    expect(text()).not.toContain(LOW)
  })
  it('증가: 순현금흐름, 저축 가능, 추가 소비 금액과 오해를 막는 안내', async () => {
    await open(IncomeView)
    await compare('3500000')
    // 증가 1,000,000 − 저축 300,000 = 700,000, ÷31 = 22,580
    expect(facts()).toMatchObject({ 기존: '+750,000원', 변경: '+1,750,000원', 차이: '+1,000,000원', '한 달': '700,000원', 하루: '22,580원' })
    expect(part('income-savings')).toContain('목표 저축이 가능합니다.')
    expect(part('income-savings')).toContain('모두 써도 된다는 뜻은 아닙니다.')
    expect(part('income-result')).toContain('적용한 조건 월 소득 3,500,000원 · 목표 저축액 300,000원')
    expect(part('income-result')).toContain('목표 저축액은 빼지 않았습니다.')
    expect(document.activeElement!.id).toBe('income-result')
  })
  it('유지: 흑자여도 추가 소비 금액은 0원이고 뜻을 설명한다', async () => {
    await open(IncomeView)
    await compare('2500000')
    expect(facts()).toMatchObject({ 차이: '0원', '한 달': '0원', 하루: '0원' })
    expect(text()).toContain('현재 소득과 같은 조건입니다.')
    expect(text()).toContain('소득이 늘어난 만큼에서 저축과 부족한 생활비를 뺀 금액입니다.')
  })
  it('감소: 부족한 저축과 줄여야 할 지출', async () => {
    await open(IncomeView)
    await compare('1900000')
    // 1,900,000 − 1,750,000 = 150,000, 저축 300,000에 150,000 부족
    expect(part('income-savings')).toContain('목표보다 매달 150,000원 부족합니다.')
    expect(part('income-savings')).toContain('목표를 채우려면 매달 지출을 150,000원 줄여야 합니다.')
    expect(part('income-savings')).not.toContain('적자를 없애려면')
  })
  it('중단: 소진 안내를 저축·추가 소비 카드에도 함께 두고, 지출을 줄여도 안 되는 경우를 알린다', async () => {
    await open(IncomeView)
    await compare('0')
    expect(text()).toContain('소득이 중단된 경우의 전망입니다.')
    expect(part('income-savings')).toContain('소진될 것으로 예상됩니다.')
    expect(part('income-savings')).toContain('적자를 없애려면 매달 지출을 1,750,000원 줄여야 합니다.')
    expect(part('income-savings')).toContain('지출을 줄이는 것만으로는 목표를 채울 수 없습니다.')
  })
  it('일시 부족이면 추가 소비 금액이 있어도 부족 안내를 함께 둔다. 저축 0원은 목표 없음이다', async () => {
    await open(IncomeView, 'shortage')
    await compare('2600000', '0')
    expect(facts()['한 달']).toBe('100,000원')
    expect(part('income-savings')).toContain('저축 목표가 없습니다.')
    expect(part('income-savings')).toContain('잔액이 부족해질 수 있는 날이 있습니다.')
    expect(chart().markers.map((m) => m.label.replace(/\d+/g, 'N'))).toEqual(['기존 소득 부족 예상 N월 N일', '변경 소득 부족 예상 N월 N일'])
  })
  it('지급 주기 때문에 적용 소득이 다르면 알리고, 비정기 소득으로 바꾸면 참고용이라고 알린다', async () => {
    await open(IncomeView)
    await type('payCycle', 'BIWEEKLY')
    await type('payAnchorDate', '2026-12-04')
    await compare('3000000')
    // ⌊3,000,000×12÷26⌋ = 1,384,615 → ⌊1,384,615×26÷12⌋ = 2,999,999
    expect(text()).toContain('지급 주기에 맞춰 월 2,999,999원으로 계산했습니다.')
    await type('payCycle', 'IRREGULAR')
    await submit()
    expect(text()).toContain('예상 월 소득 3,000,000원은 참고용이며 계산에는 0원을 적용했습니다.')
  })
  it('차트와 표가 두 응답의 같은 달 값을 같은 순서로 보여 준다', async () => {
    await open(IncomeView)
    await compare('3500000')
    expect(chart().current.map((b) => b.month)).toEqual(chart().changed.map((b) => b.month))
    expect([chart().changed.length, chart().changed[0]!.month, chart().changed[12]!.month]).toEqual([13, '2026-12', '2027-12'])
    button('표로 보기').click()
    await pass()
    const won = (v: number) => `${v.toLocaleString('ko-KR')}원`
    expect(Array.from(document.querySelectorAll('thead th')).map((e) => e.textContent)).toEqual(['월', '기존 소득', '변경 소득'])
    expect(Array.from(document.querySelectorAll('tbody tr')).map((r) => Array.from(r.querySelectorAll('td')).map((e) => e.textContent))).toEqual(
      chart().changed.map((b, i) => [won(chart().current[i]!.endBalance), won(b.endBalance)]),
    )
  })
})

describe('조건 변경과 중복 요청', () => {
  it('결과가 나온 뒤 입력을 바꾸면 이전 조건의 결과라고 알리고, 되돌리면 사라진다', async () => {
    await open(IncomeView)
    await compare('3500000')
    await type('requestedMonthlyIncome', '3600000')
    expect(document.querySelector('.result__dirty')!.textContent).toBe('입력한 조건이 바뀌었습니다. 다시 비교해 주세요.')
    expect(part('income-result')).toContain('월 소득 3,500,000원')
    await type('requestedMonthlyIncome', '3500000')
    expect(document.querySelector('.result__dirty')).toBeNull()
  })
  it('연속으로 눌러도 한 번만 보낸다', async () => {
    let release = () => {}
    state.override[SIMULATION] = (_, real) => new Promise((r) => (release = () => r(real())))
    await open(IncomeView)
    await type('requestedMonthlyIncome', '3500000')
    const form = document.querySelector('form')!
    for (let i = 0; i < 5; i++) form.dispatchEvent(new Event('submit', { cancelable: true }))
    await settle()
    expect([count(SIMULATION), button('비교 중…').disabled]).toEqual([1, true])
    release()
    await settle()
    expect([count(SIMULATION), drawn()]).toEqual([1, true])
  })
  it('다시 비교하면 새 조건의 결과만 남는다', async () => {
    await open(IncomeView)
    await compare('3500000')
    await compare('2600000')
    expect(facts()['차이']).toBe('+100,000원')
    expect([count(SIMULATION), count(RUNWAY), drawn()]).toEqual([2, 1, true])
  })
  it('분석 대기 중 조건을 바꾸면 이전 요청의 늦은 결과를 쓰지 않는다', async () => {
    const late: (() => void)[] = []
    let waiting = true
    state.override[SIMULATION] = (_, real): Reply | Promise<Reply> => {
      if (!waiting) return real()
      const r = error(503, 'ANALYSIS_IN_PROGRESS')
      return count(SIMULATION) === 1 ? r : new Promise((done) => late.push(() => done(real())))
    }
    await open(IncomeView)
    await compare('3500000')
    await pass(3_000)
    expect(late).toHaveLength(1)
    waiting = false
    await type('requestedMonthlyIncome', '2600000')
    // 자동 확인이 진행 중이면 버튼이 막혀 있으므로 60초 뒤 멈춘 상태에서 다시 비교한다.
    await pass(60_000)
    await submit()
    late.forEach((f) => f())
    await settle()
    expect(facts()['차이']).toBe('+100,000원')
  })
})

describe('비교가 끝난 뒤의 초점', () => {
  /** 입력란에서 Enter로 보내고, 응답은 돌려준 함수를 부를 때 도착한다. */
  async function enter(reply?: Reply): Promise<() => Promise<void>> {
    let release = () => {}
    state.override[SIMULATION] = (_, real) => new Promise((resolve) => (release = () => resolve(reply ?? real())))
    await type('requestedMonthlyIncome', '3500000')
    field('requestedMonthlyIncome').focus()
    field('requestedMonthlyIncome').form!.requestSubmit()
    await settle()
    expect(count(SIMULATION)).toBe(1)
    return async () => {
      release()
      await settle()
    }
  }
  const focused = () => document.activeElement
  const announced = () => Array.from(document.querySelectorAll('[role="status"]')).map((e) => text(e)).join('')

  it('Enter로 보내도 결과 제목으로 옮긴다', async () => {
    await open(IncomeView)
    const arrive = await enter()
    expect(focused()).toBe(field('requestedMonthlyIncome'))
    await arrive()
    expect([focused()!.id, announced()]).toEqual(['income-result', ''])
  })
  it('버튼에 초점을 두고 눌러도 결과 제목으로 옮긴다', async () => {
    await open(IncomeView)
    await type('requestedMonthlyIncome', '3500000')
    button('전망 비교하기').focus()
    await submit()
    expect(focused()!.id).toBe('income-result')
  })
  it('기다리는 동안 다른 요소로 옮겼으면 그대로 두고 화면 읽기 안내만 한다', async () => {
    await open(IncomeView)
    const arrive = await enter()
    field('targetSavings').focus()
    await arrive()
    expect(focused()).toBe(field('targetSavings'))
    expect(document.getElementById('income-result')).not.toBeNull()
    expect(announced()).not.toBe('')
  })
  it('기다리는 동안 같은 입력란의 값을 고쳤으면 그대로 둔다', async () => {
    await open(IncomeView)
    const arrive = await enter()
    await type('requestedMonthlyIncome', '3600000')
    await arrive()
    expect(focused()).toBe(field('requestedMonthlyIncome'))
  })
  it('조회에 실패하면 옮기지 않는다', async () => {
    await open(IncomeView)
    const arrive = await enter(FAIL())
    await arrive()
    expect(find('다시 시도')).toBeDefined()
    expect(focused()).toBe(field('requestedMonthlyIncome'))
  })
  it('기다리는 동안 계정이 바뀌면 늦은 응답이 초점을 옮기지 않는다', async () => {
    await open(IncomeView)
    const arrive = await enter()
    useAuthStore().endSession()
    await settle()
    const before = focused()
    await arrive()
    expect([focused() === before, document.getElementById('income-result')?.textContent.includes('3,500,000') ?? false]).toEqual([true, false])
  })
})

describe('기존 전망과의 기준', () => {
  it('기준이 계속 다르면 기존 전망을 한 번만 다시 받고 비교선을 그리지 않는다', async () => {
    await open(IncomeView, 'basisMismatch')
    await compare('3500000')
    await pass(100)
    expect([count(RUNWAY), drawn()]).toEqual([2, false])
    expect(text()).toContain('기존 전망과 계산 기준이 달라 비교 차트를 표시하지 않습니다. 다시 비교해 주세요.')
    expect(facts()['차이']).toBe('+1,000,000원')
  })
  it('잔액만 바뀌어 응답 값이 같아도 재무정보 버전으로 찾아 기존 전망을 다시 받는다', async () => {
    await open(IncomeView)
    editProfile(9_000_000)
    await compare('3500000')
    await settle()
    expect([count(RUNWAY), drawn()]).toEqual([2, true])
    expect(chart().current[0]!.endBalance).toBe(chart().changed[0]!.endBalance - 1_000_000)
  })
  it('계산하는 동안 재무정보가 바뀌면 비교하지 않는다', async () => {
    state.override[SIMULATION] = (_, real) => {
      const r = real()
      editProfile(7_000_000)
      return r
    }
    await open(IncomeView)
    await compare('3500000')
    expect(drawn()).toBe(false)
    expect(text()).toContain('계산 기준이 달라')
  })
  it.each<[string, Record<string, unknown>]>([
    ['현재 월 소득', { monthlyIncome: 1 }],
    ['순현금흐름', { netCashflow: 1 }],
    ['장기 지출', { longTermMonthlyExpense: 1 }],
    ['시작일', { startDate: '2026-12-01' }],
    ['잔액 경과 여부', { staleBalance: true }],
  ])('%s이 다르면 비교선을 그리지 않는다', async (_, over) => {
    state.override[RUNWAY] = patched(over)
    await open(IncomeView)
    await compare('3500000')
    await settle()
    expect([drawn(), count(RUNWAY)]).toEqual([false, 2])
  })
  it('기존 전망보다 결과가 먼저 오면 기다렸다가 비교한다', async () => {
    let release = () => {}
    state.override[RUNWAY] = (_, real) => new Promise((r) => (release = () => r(real())))
    await open(IncomeView)
    await compare('3500000')
    expect([drawn(), text().includes('기준을 확인하고 있습니다.')]).toEqual([false, true])
    release()
    await settle()
    expect([drawn(), count(RUNWAY)]).toEqual([true, 1])
  })
  it('기존 전망만 실패하면 결과는 남기고 그 조회만 다시 시도한다', async () => {
    state.override[RUNWAY] = FAIL
    await open(IncomeView)
    await compare('3500000')
    expect(text()).toContain('기존 전망을 불러오지 못해 비교할 수 없습니다.')
    state.override = {}
    button('다시 시도').click()
    await settle()
    expect([drawn(), count(SIMULATION), count(RUNWAY)]).toEqual([true, 1, 2])
  })
})

describe('실패·대기·계정', () => {
  it('실패하면 입력값을 유지하고 다시 시도할 수 있다', async () => {
    await open(IncomeView)
    state.override[SIMULATION] = FAIL
    await compare('3500000')
    expect([field('requestedMonthlyIncome').value, text().includes('전망을 비교하지 못했습니다.')]).toEqual(['3,500,000', true])
    state.override = {}
    button('다시 시도').click()
    await settle()
    expect(drawn()).toBe(true)
  })
  it('범위 초과는 서버 문구만 두고 다시 시도 버튼을 만들지 않는다', async () => {
    await open(IncomeView)
    state.override[SIMULATION] = () => error(422, 'AMOUNT_OUT_OF_RANGE', '계산 결과가 표시할 수 있는 금액 범위를 넘었습니다.')
    await compare('999999999999')
    expect([text().includes('금액 범위를 넘었습니다.'), find('다시 시도')]).toEqual([true, undefined])
  })
  it('429면 정해진 시간 동안 다시 비교할 수 없다', async () => {
    await open(IncomeView)
    state.override[SIMULATION] = () => error(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다.', {}, { 'retry-after': '20' })
    await compare('3500000')
    expect(button('전망 비교하기').disabled).toBe(true)
    await pass(20_000)
    expect([button('전망 비교하기').disabled, count(SIMULATION)]).toEqual([false, 1])
  })
  it('409는 한 번만 자동으로 다시 보낸다', async () => {
    let first = true
    state.override[SIMULATION] = (_, real) => {
      if (!first) return real()
      first = false
      return error(409, 'DATA_CHANGED')
    }
    await open(IncomeView)
    await compare('3500000')
    expect([count(SIMULATION), drawn()]).toEqual([2, true])
  })
  it('분석 중이면 입력을 유지한 채 기다렸다가 자동으로 보여 준다', async () => {
    await open(IncomeView)
    let waiting = true
    state.override[SIMULATION] = (_, real) => (waiting ? error(503, 'ANALYSIS_IN_PROGRESS') : real())
    await compare('3500000')
    expect(text()).toContain('거래 내역을 분석하고 있습니다.')
    waiting = false
    await pass(3_100)
    await settle()
    expect([drawn(), field('requestedMonthlyIncome').value]).toEqual([true, '3,500,000'])
  })
  it('로그아웃하면 입력값과 결과를 비우고 늦은 응답을 버린다', async () => {
    let release = () => {}
    await open(IncomeView)
    await compare('3500000')
    state.override[SIMULATION] = (_, real) => new Promise((r) => (release = () => r(real())))
    await compare('2600000')
    useAuthStore().endSession()
    release()
    await settle()
    expect(text()).not.toMatch(/[1-9][\d,]*원/)
    expect(Array.from(document.querySelectorAll('input')).map((i) => i.value).filter(Boolean)).toEqual([])
  })
  it('다른 계정으로 들어오면 이전 계정의 조건과 결과가 없다', async () => {
    await open(IncomeView)
    await compare('3500000')
    state.wrapper!.unmount()
    useAuthStore().endSession()
    await open(IncomeView, 'normal', IRREGULAR)
    expect([facts()['현재 월 소득'], field('requestedMonthlyIncome').value, document.getElementById('income-result')]).toEqual(['0원', '', null])
  })
})
