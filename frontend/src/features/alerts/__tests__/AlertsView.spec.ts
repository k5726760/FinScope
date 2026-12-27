// 알림 화면: 읽음 처리는 [읽음 처리] 또는 거래를 불러오는 데 성공했을 때만. 늦은 응답은 버린다.
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { fetchAlertPage, hasUnreadAlert, markAlertRead } from '@/api/endpoints/alerts'
import { fetchCategories } from '@/api/endpoints/categories'
import type { AlertItem, AnomalyAlert } from '@/api/types'
import { deferred, httpError, me } from '@/features/auth/__tests__/support'
import { press, text } from '@/features/mypage/__tests__/harness'
import { useAuthStore } from '@/stores/auth'
import AlertsView from '../AlertsView.vue'

vi.mock('@/api/endpoints/alerts')
vi.mock('@/api/endpoints/categories')
// 창의 조회·실패·다시 시도는 TransactionDetailDialog 테스트에서 확인한다. 여기서는 창이 보내는 이벤트만 흉내 낸다.
vi.mock('@/features/transactions/TransactionDetailDialog.vue', () => ({
  default: { props: ['transactionId'], emits: ['loaded', 'close', 'changed'], template: '<div class="tx-dialog"><b>{{ transactionId }}</b><button @click="$emit(\'loaded\')">조회 성공</button><button @click="$emit(\'changed\', \'missing\')">없는 거래</button><button @click="$emit(\'close\')">창 닫기</button></div>' },
}))
const page = vi.mocked(fetchAlertPage)
const mark = vi.mocked(markAlertRead)

const anomaly = (over: Partial<AnomalyAlert> = {}): AnomalyAlert => ({
  id: 1,
  alertType: 'ANOMALY_DETECTED',
  alertDate: '2026-12-17',
  isRead: false,
  createdAt: '2026-12-17T10:00:00+09:00',
  transactionId: 77,
  transactionState: 'ACTIVE',
  payload: { amount: 1290000, anomalyScore: '3.120', category: null },
  ...over,
})
const budget: AlertItem = { id: 2, alertType: 'DAILY_BUDGET_EXCEEDED', alertDate: '2026-12-26', isRead: false, createdAt: '2026-12-26T10:00:00+09:00', payload: { spent: 78200, budget: 45000, over: 33200, budgetBasis: 'EXPECTED_INCOME' } }
const reply = (...items: AlertItem[]) => ({ items, nextCursor: null, hasNext: false })
const detail = () => document.querySelector('.tx-dialog')

async function open(path = '/alerts') {
  document.body.innerHTML = ''
  window.sessionStorage.clear()
  setActivePinia(createPinia())
  const auth = useAuthStore()
  auth.startSession('a.b.c')
  auth.applyMe(me(), '"1"')
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/alerts', component: AlertsView }, { path: '/:p(.*)*', component: { template: '<div />' } }] })
  await router.push(path)
  const wrapper = mount({ template: '<main id="main" tabindex="-1"><RouterView /></main>' }, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return { auth, router, wrapper }
}

beforeEach(() => {
  vi.resetAllMocks()
  page.mockResolvedValue(reply(anomaly()))
  vi.mocked(hasUnreadAlert).mockResolvedValue(true)
  vi.mocked(fetchCategories).mockResolvedValue([])
  mark.mockResolvedValue()
})

const OPEN = '2026.12.17 1,290,000원 거래 보기'

describe('알림', () => {
  it('금액과 상태를 글자로 보여 준다', async () => {
    page.mockResolvedValue(reply(budget, anomaly({ transactionState: 'DELETED' }), anomaly({ id: 3, transactionState: 'REFUNDED', isRead: true })))
    await open()
    for (const part of ['읽지 않음', '초과 33,200원', '예상 소득 기준', '삭제된 거래', '취소된 거래']) expect(text()).toContain(part)
    // 삭제된 거래와 예산 알림에는 [거래 보기]가 없다.
    expect([...document.querySelectorAll('button')].filter((b) => b.textContent?.trim() === '거래 보기')).toHaveLength(1)
  })

  it('날짜의 뜻을 종류별로 적고, 생성일이 아닌 응답의 alertDate를 서버 순서대로 보여 준다', async () => {
    page.mockResolvedValue(
      reply(
        { ...budget, alertDate: '2026-12-26', createdAt: '2026-12-28T09:00:00+09:00' },
        anomaly({ alertDate: '2026-12-17', createdAt: '2026-12-27T09:00:00+09:00' }),
        anomaly({ id: 3, alertDate: '2026-12-20', createdAt: '2026-12-26T09:00:00+09:00' }),
      ),
    )
    await open()
    expect([...document.querySelectorAll('.date')].map((d) => d.textContent)).toEqual(['예산 초과일 2026.12.26', '거래일 2026.12.17', '거래일 2026.12.20'])
    expect([...document.querySelectorAll('.date time')].map((d) => d.getAttribute('datetime'))).toEqual(['2026-12-26', '2026-12-17', '2026-12-20'])
  })

  it('창은 바로 열고, 거래를 불러온 뒤에만 한 번 읽음 처리한다', async () => {
    await open()
    await press(OPEN)
    expect(detail()?.querySelector('b')?.textContent).toBe('77')
    expect(mark).not.toHaveBeenCalled()
    await press('조회 성공')
    await press('조회 성공')
    expect(mark).toHaveBeenCalledTimes(1)
    expect(mark).toHaveBeenCalledWith(1)
    await press('창 닫기')
    expect(document.querySelector('.unread')).toBeNull()
    await press(OPEN)
    await press('조회 성공')
    expect(mark).toHaveBeenCalledTimes(1)
  })

  it('거래를 불러오지 못하고 닫으면 읽지 않은 상태로 둔다', async () => {
    await open()
    await press(OPEN)
    await press('창 닫기')
    expect(mark).not.toHaveBeenCalled()
    expect(document.querySelector('.unread')).not.toBeNull()
    expect(page).toHaveBeenCalledTimes(1)
  })

  it('없는 거래면 읽음 처리하지 않고, 닫을 때 목록을 다시 받는다', async () => {
    await open()
    await press(OPEN)
    await press('없는 거래')
    await press('창 닫기')
    expect(mark).not.toHaveBeenCalled()
    expect(page).toHaveBeenCalledTimes(2)
  })

  it('읽음 요청이 끝나기 전에 닫고 다시 열어도 한 번만 보낸다', async () => {
    const wait = deferred<void>()
    mark.mockReturnValue(wait.promise)
    await open()
    await press(OPEN)
    await press('조회 성공')
    await press('창 닫기')
    await press(OPEN)
    await press('조회 성공')
    expect(mark).toHaveBeenCalledTimes(1)
    wait.resolve()
    await flushPromises()
    expect(document.querySelector('.unread')).toBeNull()
  })

  it('다른 알림의 창을 열면 그 알림만 읽음 처리한다', async () => {
    page.mockResolvedValue(reply(anomaly(), anomaly({ id: 5, transactionId: 88, alertDate: '2026-12-18' })))
    await open()
    await press(OPEN)
    await press('창 닫기')
    await press('2026.12.18 1,290,000원 거래 보기')
    await press('조회 성공')
    expect(mark.mock.calls).toEqual([[5]])
  })

  it('이미 읽은 알림의 거래를 열 때는 읽음 요청을 보내지 않는다', async () => {
    page.mockResolvedValue(reply(anomaly({ isRead: true })))
    await open()
    await press(OPEN)
    await press('조회 성공')
    expect(detail()).not.toBeNull()
    expect(mark).not.toHaveBeenCalled()
  })

  it('거래를 불러온 뒤 읽음 처리가 실패하면 읽지 않은 상태와 이유를 보인다', async () => {
    mark.mockRejectedValue(httpError(500, 'INTERNAL_ERROR', '서버 문구'))
    await open()
    await press(OPEN)
    await press('조회 성공')
    await press('창 닫기')
    expect(text()).toContain('알림을 읽음 상태로 변경하지 못했습니다.')
    expect(document.querySelector('.unread')).not.toBeNull()
  })

  it('[읽음 처리]가 실패하면 읽지 않은 상태로 둔다', async () => {
    mark.mockRejectedValue(httpError(500, 'INTERNAL_ERROR', '서버 문구'))
    await open()
    await press('2026.12.17 1,290,000원 읽음 처리')
    expect(text()).toContain('알림을 읽음 상태로 변경하지 못했습니다.')
    expect(document.querySelector('.unread')).not.toBeNull()
  })

  it('읽지 않음 목록은 조건을 붙여 조회한다', async () => {
    page.mockResolvedValue(reply())
    await open('/alerts?tab=unread')
    expect(page.mock.calls[0]![0]).toBe(true)
    expect(text()).toContain('읽지 않은 알림이 없습니다.')
  })

  it('창이 열린 채 로그아웃하면 창을 닫고 읽음 처리하지 않는다', async () => {
    const { auth } = await open()
    await press(OPEN)
    auth.endSession()
    await flushPromises()
    expect(detail()).toBeNull()
    expect(mark).not.toHaveBeenCalled()
    expect(text()).not.toContain('1,290,000원')
  })
})
