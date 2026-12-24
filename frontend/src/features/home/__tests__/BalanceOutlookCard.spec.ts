// 잔액 전망 카드: 서버의 앞 7개 월말만 차트로 넘기고, 정상 응답이 아닐 때는 차트 자리를 만들지 않는다.
import { mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { RunwayResponse } from '@/api/types'
import { parseRunway } from '@/api/endpoints/runway'
import BalanceChart from '@/components/charts/BalanceChart.vue'
import type { Outcome } from '@/composables/analysisOutcome'
import { handleAnalysisMock } from '@/mocks/analysisMocks'
import { setMockAnalysisScenario, type MockAnalysisScenario } from '@/mocks/analysisState'
import { seedFinanceMocks } from '@/mocks/financeMocks'
import BalanceOutlookCard from '../BalanceOutlookCard.vue'
import { NO_NOTES } from '../display'

vi.mock('@/components/charts/BalanceLineCanvas.vue', () => ({ default: { props: ['points'], template: '<i class="canvas" />' } }))

function runway(scenario: MockAnalysisScenario): RunwayResponse {
  setMockAnalysisScenario(scenario)
  const reply = handleAnalysisMock('get', '/me/runway', 'mock.user-a.dev', true, false)
  setMockAnalysisScenario('normal')
  return parseRunway(reply!.data)
}
const card = (outcome: Outcome, data: RunwayResponse | null) =>
  mount(BalanceOutlookCard, {
    props: { outcome, runway: data, notes: NO_NOTES, phase: 'initial', requesting: false, serverMessage: '서버 문구', failure: null },
    global: { stubs: { RouterLink: true } },
  })

beforeEach(() => seedFinanceMocks())

describe('잔액 전망 카드', () => {
  it.each(['normal', 'depleting', 'shortage', 'depletingBeyond'] as const)('%s: 서버가 준 월말 잔액의 앞 7개를 그대로 넘긴다', (scenario) => {
    const data = runway(scenario)
    const w = card('ready', data)
    expect(data.monthlyBalances).toHaveLength(60)
    expect(w.findComponent(BalanceChart).props('points')).toEqual(data.monthlyBalances.slice(0, 7))
    expect(w.find('.outlook__sentence').text()).not.toBe('')
    w.unmount()
  })

  it.each(['loading', 'waiting', 'profileRequired', 'insufficientData', 'failed', 'limited', 'maintenance', 'session'] as const)(
    '%s: 차트·표·전환 버튼을 보여 주지 않는다',
    (outcome) => {
      const w = card(outcome, null)
      expect(w.findComponent(BalanceChart).exists()).toBe(false)
      expect(w.find('canvas, table').exists()).toBe(false)
      expect(w.text()).not.toContain('표로 보기')
      w.unmount()
    },
  )

  it('결과 높이 확보는 불러오는 동안에만 한다(결과·실패·미등록에 빈 공간을 만들지 않는다)', () => {
    const reserved = (outcome: Outcome) => {
      const w = card(outcome, outcome === 'ready' ? runway('normal') : null)
      const found = w.find('.outlook__loading').exists()
      w.unmount()
      return found
    }
    const all: Outcome[] = ['loading', 'session', 'ready', 'waiting', 'profileRequired', 'insufficientData', 'failed', 'limited', 'maintenance']
    expect(all.filter(reserved)).toEqual(['loading', 'session'])
  })
})
