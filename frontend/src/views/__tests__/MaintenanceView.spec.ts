import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { MaintenanceView as MaintenanceData, ServiceStatusResponse } from '@/api/types'
import { fetchServiceStatus } from '@/api/endpoints/serviceStatus'
import { fetchMaintenance } from '@/api/endpoints/notices'
import MaintenanceView from '../MaintenanceView.vue'
import NotFoundView from '../NotFoundView.vue'

vi.mock('@/api/endpoints/serviceStatus', () => ({ fetchServiceStatus: vi.fn<() => Promise<ServiceStatusResponse>>() }))
vi.mock('@/api/endpoints/notices', () => ({ fetchMaintenance: vi.fn<() => Promise<MaintenanceData>>() }))

const statusMock = vi.mocked(fetchServiceStatus)
const maintMock = vi.mocked(fetchMaintenance)

function status(mode: ServiceStatusResponse['mode'], extra: Partial<ServiceStatusResponse> = {}): ServiceStatusResponse {
  return { mode, message: null, expectedEndAt: null, checkedAt: '2026-12-18T10:00:00+09:00', ...extra }
}

async function mountAt(path: string, component: unknown = MaintenanceView) {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/maintenance', component: component as never },
      { path: '/:p(.*)*', component: { template: '<div class="elsewhere" />' } },
    ],
  })
  await router.push(path)
  await router.isReady()
  const w = mount({ template: '<RouterView />' }, { global: { plugins: [router] } })
  await flushPromises()
  return { w, router }
}

beforeEach(() => {
  setActivePinia(createPinia())
  statusMock.mockReset()
  maintMock.mockReset()
  maintMock.mockResolvedValue({ current: [], upcoming: [] })
})

describe('서비스 점검 안내', () => {
  it('점검 중: 서버 문구를 글자 그대로, 종료 예정 시각은 서버가 줄 때만', async () => {
    statusMock.mockResolvedValue(status('ON', { message: '정기 점검\n<b>잠시만</b>' }))
    const { w } = await mountAt('/maintenance')
    expect(w.find('h1').text()).toBe('서비스 점검 중입니다.')
    expect(w.find('.mt__message').text()).toBe('정기 점검\n<b>잠시만</b>')
    expect(w.find('.mt__message b').exists()).toBe(false)
    expect(w.text()).not.toContain('종료 예정')
    expect(w.find('button').text()).toBe('다시 확인')

    statusMock.mockResolvedValue(status('ON', { message: 'm', expectedEndAt: '2026-12-18T23:30:00+09:00' }))
    const b = await mountAt('/maintenance')
    expect(b.w.find('.mt__meta').text()).toBe('종료 예정 2026.12.18 23:30')
  })

  it('UNKNOWN은 점검 문구가 아니라 상태 확인 중, 조회 실패는 따로 구분', async () => {
    statusMock.mockResolvedValue(status('UNKNOWN'))
    const a = await mountAt('/maintenance')
    expect(a.w.find('h1').text()).toBe('서비스 상태를 확인하고 있습니다.')
    expect(a.w.text()).not.toContain('점검 중입니다')

    statusMock.mockRejectedValue(new ApiError({ kind: 'network' }))
    const b = await mountAt('/maintenance')
    expect(b.w.find('h1').text()).toBe('서비스 상태를 확인할 수 없습니다.')
    statusMock.mockResolvedValue(status('OFF'))
    await b.w.find('button').trigger('click')
    await flushPromises()
    expect(b.w.find('h1').text()).toBe('현재 진행 중인 점검이 없습니다.')
  })

  it('OFF면 이전 화면(안전한 내부 경로만) 또는 처음 화면으로', async () => {
    statusMock.mockResolvedValue(status('OFF'))
    const a = await mountAt('/maintenance?redirect=/transactions')
    expect(a.w.find('button').text()).toBe('이전 화면으로')
    await a.w.find('button').trigger('click')
    await flushPromises()
    expect(a.router.currentRoute.value.fullPath).toBe('/transactions')

    const b = await mountAt('/maintenance?redirect=https://evil.example')
    expect(b.w.find('button').text()).toBe('처음 화면으로')
    await b.w.find('button').trigger('click')
    await flushPromises()
    expect(b.router.currentRoute.value.fullPath).toBe('/')
  })

  it('점검 일정은 API 묶음(진행 중·예정)대로 보여 주고, 없으면 영역을 숨긴다', async () => {
    statusMock.mockResolvedValue(status('ON', { message: 'm' }))
    maintMock.mockResolvedValue({
      current: [{ id: 7, title: '진행 점검', body: '', scheduledStartAt: '2026-12-18T02:00:00+09:00', scheduledEndAt: '2026-12-18T04:00:00+09:00' }],
      upcoming: [],
    })
    const a = await mountAt('/maintenance')
    expect(a.w.findAll('.mt__item').map((x) => x.text())).toEqual(['점검 진행 중진행 점검2026.12.18 02:00 ~ 2026.12.18 04:00'])
    expect(a.w.find('.mt__item .mark--ongoing .mark__text').text()).toBe('점검 진행 중')
    maintMock.mockResolvedValue({ current: [], upcoming: [] })
    const b = await mountAt('/maintenance')
    expect(b.w.find('.mt__schedule').exists()).toBe(false)
  })
})

describe('없는 페이지', () => {
  it('잘못된 주소 안내와 처음 화면·공지 링크', async () => {
    const { w } = await mountAt('/maintenance', NotFoundView)
    expect(w.find('h1').text()).toBe('페이지를 찾을 수 없습니다.')
    expect(w.findAll('a').map((a) => a.attributes('href'))).toEqual(['/', '/notices'])
  })
})
