// 점검 일정(안내용)과 서비스 점검(실제 차단).
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { cancelMaintenanceWindow, createMaintenanceWindow, fetchMaintenanceWindow, fetchServiceMode, updateServiceMode } from '@/api/endpoints/admin'
import { fetchServiceStatus } from '@/api/endpoints/serviceStatus'
import { ApiError } from '@/api/errors'
import { pageTitle } from '@/app/pageTitle'
import { httpError } from '@/features/auth/__tests__/support'
import { button, dialog, press, text } from '@/features/mypage/__tests__/harness'
import { useServiceStatusStore } from '@/stores/serviceStatus'
import MaintenanceEditView from '../MaintenanceEditView.vue'
import ServiceModeView from '../ServiceModeView.vue'
import { field, maintenanceWindow, mountAdmin, serviceMode, tick, type } from './support'

vi.mock('@/api/endpoints/admin')
vi.mock('@/api/endpoints/serviceStatus')
const status = vi.mocked(fetchServiceStatus)
const mode = vi.mocked(fetchServiceMode)
const putMode = vi.mocked(updateServiceMode)
const cancel = vi.mocked(cancelMaintenanceWindow)
const create = vi.mocked(createMaintenanceWindow)
const get = vi.mocked(fetchMaintenanceWindow)
const at = { checkedAt: '2026-12-26T10:00:00+09:00' }
const OFF = { mode: 'OFF' as const, message: null, expectedEndAt: null, ...at }
const ON = { mode: 'ON' as const, message: '안내', expectedEndAt: null, ...at }

beforeEach(() => {
  vi.resetAllMocks()
  status.mockResolvedValue(OFF)
})

describe('점검 일정', () => {
  const open = (path: string) => mountAdmin(path, { 'maintenance/new': MaintenanceEditView, 'maintenance/:id': MaintenanceEditView })

  it('안내용임을 알리고, 예정 시각이 없으면 등록하지 않는다', async () => {
    await open('/admin/maintenance/new')
    expect(text()).toContain('예정 시각이 되어도 점검이 자동으로 시작되거나 끝나지 않습니다.')
    await type('제목', '정기 점검')
    await type('본문', '안내')
    await press('등록')
    expect(text()).toContain('시작 예정 시각을 입력해 주세요.')
    expect(text()).toContain('종료 예정 시각을 입력해 주세요.')
    expect(create).not.toHaveBeenCalled()
  })

  it('시각 순서 오류는 서버 문구를 입력란에 붙인다', async () => {
    create.mockRejectedValue(httpError(400, 'INVALID_REQUEST', '입력 오류', { fieldErrors: [{ field: 'scheduledEndAt', reason: 'invalid', message: '서버 문구: 순서' }] }))
    await open('/admin/maintenance/new')
    await type('제목', '정기 점검')
    await type('본문', '안내')
    await type('시작 예정 시각', '2027-01-06T04:00')
    await type('종료 예정 시각', '2027-01-06T02:00')
    await press('등록')
    expect(create).toHaveBeenCalledWith({ title: '정기 점검', body: '안내', scheduledStartAt: '2027-01-06T04:00:00+09:00', scheduledEndAt: '2027-01-06T02:00:00+09:00' })
    expect(text()).toContain('서버 문구: 순서')
    expect(field('종료 예정 시각').getAttribute('aria-invalid')).toBe('true')
  })

  it('확인 뒤 취소하면 고칠 수 없는 상태로 보인다', async () => {
    get.mockResolvedValue({ item: maintenanceWindow(), etag: '"1"' })
    cancel.mockResolvedValue({ item: maintenanceWindow({ status: 'CANCELLED' }), etag: '"2"' })
    await open('/admin/maintenance/7')
    await press('일정 취소')
    expect(dialog()!.textContent).toContain('서비스 점검 상태는 바뀌지 않습니다.')
    await press('일정 취소', dialog()!)
    expect(cancel).toHaveBeenCalledWith(7, '"1"')
    expect(text()).toContain('점검 일정을 취소했습니다.')
    expect(text()).toContain('취소된 일정은 수정할 수 없습니다.')
    expect(document.querySelector('form')).toBeNull()
    expect(text()).toContain('취소된 점검 일정입니다.')
    expect(pageTitle.value).toBe('점검 일정 상세')
    expect(document.title).toBe('점검 일정 상세 | FinScope')
  })
})

describe('점검 일정 제목', () => {
  it('취소된 일정에서만 바뀌고, 화면을 떠나면 원래 제목을 쓴다', async () => {
    get.mockResolvedValue({ item: maintenanceWindow(), etag: '"1"' })
    const { router } = await mountAdmin('/admin/maintenance/7', { 'maintenance/:id': MaintenanceEditView })
    expect(pageTitle.value).toBeNull()
    get.mockResolvedValue({ item: maintenanceWindow({ id: 8, status: 'CANCELLED' }), etag: '"2"' })
    await router.push('/admin/maintenance/8')
    await flushPromises()
    expect(pageTitle.value).toBe('점검 일정 상세')
    expect([...document.querySelectorAll('#main button')]).toHaveLength(0)
    await router.push('/admin/notices')
    await flushPromises()
    expect(pageTitle.value).toBeNull()
  })
})

describe('서비스 점검', () => {
  const open = () => mountAdmin('/admin/service-mode', { 'service-mode': ServiceModeView })

  it('영향·문구·예상 종료·종료 방법을 보여 주고, 확인란에 체크해야 시작한다', async () => {
    mode.mockResolvedValue({ item: serviceMode(), etag: '"1"' })
    putMode.mockResolvedValue({ item: serviceMode({ enabled: true, message: '점검합니다.' }), etag: '"2"' })
    await open()
    await type('안내 문구 (선택)', '점검합니다.')
    await press('점검 시작')
    const d = dialog()!
    for (const part of ['모든 회원과 새로 가입하려는 방문자', '거래 내역, CSV 업로드', '닉네임과 프로필 사진 변경, 비밀번호 확인, 회원 탈퇴', '로그인, 공지사항', '비밀번호 재설정, 이메일 인증, 관리자 기능', '화면 이용이 제한되는 기능내 정보 조회, 비밀번호 변경, 모든 기기에서 로그아웃. 기능은 중단되지 않지만 일반 회원에게는', '관리자는 마이페이지에서 내 정보 조회, 비밀번호 변경, 모든 기기에서 로그아웃을 계속 이용할 수 있습니다.', '점검합니다.', '입력하지 않음', '종료 방법예상 종료 시각이 지나도 점검은 자동으로 종료되지 않습니다. 서비스 점검 화면에서 [점검 종료]를 눌러 주세요.']) expect(d.textContent).toContain(part)
    expect(button('점검 시작', d).disabled).toBe(true)
    expect(putMode).not.toHaveBeenCalled()
    await tick(d)
    status.mockResolvedValue(ON)
    await press('점검 시작', d)
    expect(putMode).toHaveBeenCalledTimes(1)
    expect(putMode).toHaveBeenCalledWith({ enabled: true, message: '점검합니다.', expectedEndAt: null }, '"1"')
    expect(text()).toContain('서비스 점검을 시작했습니다.')
    expect(useServiceStatusStore().status?.mode).toBe('ON')
    expect(text()).toContain('서비스 점검 중입니다.')
  })

  it('종료 방법과 확인란은 안내 내용과 따로 버튼 바로 위에 둔다', async () => {
    mode.mockResolvedValue({ item: serviceMode(), etag: '"1"' })
    await open()
    await press('점검 시작')
    const content = dialog()!.querySelector('.dialog-body')!
    const box = dialog()!.querySelector<HTMLInputElement>('input[type="checkbox"]')!
    expect(content.contains(box)).toBe(false)
    expect(content.textContent).not.toContain('종료 방법')
    expect(content.textContent).toContain('예상 종료 시각')
    expect(dialog()!.querySelector('.pinned')!.textContent).toContain('종료 방법')
    expect(box.closest('label')!.previousElementSibling!.className).toContain('pinned')
  })

  it('확인란만 선택하면 보내지 않고, 취소나 Escape로 닫았다가 열면 선택이 풀려 있다', async () => {
    mode.mockResolvedValue({ item: serviceMode(), etag: '"1"' })
    await open()
    for (const close of ['취소', 'Escape']) {
      await press('점검 시작')
      expect(dialog()!.querySelector<HTMLInputElement>('input[type="checkbox"]')!.checked).toBe(false)
      expect(button('점검 시작', dialog()!).disabled).toBe(true)
      await tick(dialog()!)
      expect(button('점검 시작', dialog()!).disabled).toBe(false)
      if (close === '취소') await press('취소', dialog()!)
      else document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await flushPromises()
      expect(dialog()).toBeNull()
    }
    expect(putMode).not.toHaveBeenCalled()
  })

  it('안내가 넘칠 때만 스크롤 안내를 보이고, 내용에 키보드 초점을 준다', async () => {
    let notify: (visible: boolean) => void = () => {}
    vi.stubGlobal(
      'IntersectionObserver',
      class {
        constructor(cb: (entries: { isIntersecting: boolean }[]) => void) {
          notify = (visible) => cb([{ isIntersecting: visible }])
        }
        observe(): void {}
        disconnect(): void {}
      },
    )
    try {
      mode.mockResolvedValue({ item: serviceMode(), etag: '"1"' })
      await open()
      await press('점검 시작')
      const cue = '아래로 스크롤해 전체 내용을 확인해 주세요.'
      const content = dialog()!.querySelector('.dialog-body')!
      notify(true)
      await flushPromises()
      expect(dialog()!.textContent).not.toContain(cue)
      expect(content.hasAttribute('tabindex')).toBe(false)
      notify(false)
      await flushPromises()
      expect(dialog()!.textContent).toContain(cue)
      expect(content.getAttribute('tabindex')).toBe('0')
      expect(content.getAttribute('aria-label')).toBe('서비스 점검을 시작하시겠습니까?')
      notify(true)
      await flushPromises()
      expect(dialog()!.textContent).not.toContain(cue)
      expect(content.getAttribute('tabindex')).toBe('0')
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('입력란 안내는 한 번만 적고, 자동으로 종료되지 않는다는 안내는 유지한다', async () => {
    const count = (part: string) => text().split(part).length - 1
    mode.mockResolvedValue({ item: serviceMode(), etag: '"1"' })
    await open()
    expect(count('점검 안내 화면에 표시됩니다.')).toBe(1)
    expect(count('자동으로 종료되지 않습니다.')).toBe(1)
    mode.mockResolvedValue({ item: serviceMode({ enabled: true }), etag: '"2"' })
    await open()
    expect(count('점검 안내 화면에 표시됩니다.')).toBe(1)
    expect(count('자동으로 종료되지 않습니다.')).toBe(1)
  })

  it('종료하면 문구와 예상 종료를 지워 보내고, 상태 조회가 실패해도 저장 결과로 안내를 없앤다', async () => {
    status.mockResolvedValue(ON)
    mode.mockResolvedValue({ item: serviceMode({ enabled: true, message: '안내', expectedEndAt: '2026-12-26T23:00:00+09:00' }), etag: '"3"' })
    putMode.mockResolvedValue({ item: serviceMode(), etag: '"4"' })
    await open()
    await press('점검 종료')
    status.mockRejectedValue(new ApiError({ kind: 'network' }))
    await press('점검 종료', dialog()!)
    expect(putMode).toHaveBeenCalledWith({ enabled: false, message: null, expectedEndAt: null }, '"3"')
    expect(useServiceStatusStore().status?.mode).toBe('OFF')
    expect(text()).toContain('서비스 점검을 종료했습니다.')
    expect(text()).not.toContain('서비스 점검 중입니다.')
  })

  it('시작 결과를 알 수 없으면 다시 보내지 않고, 닫으면 실제 상태를 읽는다', async () => {
    mode.mockResolvedValue({ item: serviceMode(), etag: '"1"' })
    putMode.mockRejectedValue(new ApiError({ kind: 'timeout' }))
    await open()
    await press('점검 시작')
    await tick(dialog()!)
    await press('점검 시작', dialog()!)
    expect(dialog()!.textContent).toContain('처리 결과를 확인할 수 없습니다.')
    mode.mockResolvedValue({ item: serviceMode({ enabled: true }), etag: '"2"' })
    status.mockResolvedValue(ON)
    await press('닫기', dialog()!.querySelector('footer') ?? dialog()!)
    expect(putMode).toHaveBeenCalledTimes(1)
    expect(text()).toContain('점검 중')
    expect(button('점검 종료')).toBeTruthy()
  })

  it('점검 중에는 다른 관리자 화면에 상태와 종료 화면 경로가 보인다', async () => {
    status.mockResolvedValue(ON)
    await mountAdmin('/admin/audit-logs', {})
    await flushPromises()
    expect(text()).toContain('서비스 점검 중입니다.')
    expect([...document.querySelectorAll('a')].find((a) => a.textContent === '서비스 점검 관리')?.getAttribute('href')).toBe('/admin/service-mode')
  })
})

describe('본문 입력란', () => {
  it('Tab으로 들어오면 입력란 전체가 보이게 하고, 다른 키나 클릭에는 움직이지 않는다', async () => {
    await mountAdmin('/admin/maintenance/new', { 'maintenance/new': MaintenanceEditView })
    const area = field('본문') as unknown as HTMLTextAreaElement
    const scroll = vi.fn<(arg?: boolean | ScrollIntoViewOptions) => void>()
    area.scrollIntoView = scroll
    area.focus()
    area.dispatchEvent(new KeyboardEvent('keyup', { key: 'a', bubbles: true }))
    expect(scroll).not.toHaveBeenCalled()
    area.dispatchEvent(new KeyboardEvent('keyup', { key: 'Tab', bubbles: true }))
    expect(scroll).toHaveBeenCalledWith({ block: 'nearest' })
  })
})
