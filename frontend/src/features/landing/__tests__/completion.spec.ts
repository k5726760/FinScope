// 메인 홈페이지의 가입·탈퇴 완료 대화상자: 문구, 한 번만 표시, 닫기, 포커스, 다른 계정 차단.
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { beforeEach, expect, it, vi } from 'vitest'
import { setFlowNotice, takeFlowNotice, type FlowNotice } from '@/features/auth/flowNotice'
import { useAuthStore } from '@/stores/auth'
import LandingView from '../LandingView.vue'

vi.mock('../LandingScenes.vue', () => ({ default: { template: '<div />' } }))
vi.mock('../LatestNotice.vue', () => ({ default: { template: '<div />' } }))

const dialog = () => document.querySelector<HTMLElement>('[role="dialog"]')
const labelled = (attr: string) => document.getElementById(dialog()!.getAttribute(attr)!)?.textContent

async function open(notice: FlowNotice | null, signedIn = false) {
  if (notice) setFlowNotice(notice)
  if (signedIn) useAuthStore().startSession('a.b.c')
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<i />' } }] })
  const w = mount({ components: { LandingView }, template: '<main id="main" tabindex="-1"><LandingView /></main>' }, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return w
}

beforeEach(() => {
  document.body.innerHTML = ''
  window.sessionStorage.clear()
  setActivePinia(createPinia())
  takeFlowNotice()
})

it.each([
  ['signed-up', '회원가입이 완료되었습니다.', '이메일 인증 메일을 확인해 주세요.'],
  ['withdrawn', '회원 탈퇴가 완료되었습니다.', '그동안 FinScope를 이용해 주셔서 감사합니다.'],
] as const)('%s: 제목·본문·체크 표시·[확인], 포커스는 제목', async (kind, title, detail) => {
  const w = await open({ kind })
  expect(dialog()!.getAttribute('aria-modal')).toBe('true')
  expect([labelled('aria-labelledby'), labelled('aria-describedby')]).toEqual([title, detail])
  expect(dialog()!.querySelector('.completion__icon[aria-hidden="true"] svg')).not.toBeNull()
  expect(document.activeElement?.textContent).toBe(title)
  expect([...dialog()!.querySelectorAll('footer button')].map((b) => b.textContent)).toEqual(['확인'])
  w.unmount()
})

it.each([
  ['확인', () => dialog()!.querySelector<HTMLElement>('footer button')!.click()],
  ['닫기', () => dialog()!.querySelector<HTMLElement>('[aria-label="닫기"]')!.click()],
  ['Esc', () => document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))],
])('%s: 닫히고 포커스는 본문, 다시 열어도 나오지 않는다', async (_n, close) => {
  const w = await open({ kind: 'signed-up' })
  close()
  await flushPromises()
  expect(dialog()).toBeNull()
  expect(document.activeElement?.id).toBe('main')
  w.unmount()
  const again = await open(null)
  expect(dialog()).toBeNull()
  again.unmount()
})

it('완료하지 않았으면 나오지 않고, 다른 화면의 안내는 건드리지 않는다', async () => {
  const w = await open({ kind: 'session-expired' })
  expect(dialog()).toBeNull()
  expect(takeFlowNotice()?.kind).toBe('session-expired')
  w.unmount()
})

it('로그인한 상태로 오면 보이지 않고 남은 안내도 버린다', async () => {
  const w = await open({ kind: 'withdrawn' }, true)
  expect(dialog()).toBeNull()
  expect(takeFlowNotice()).toBeNull()
  w.unmount()
})
