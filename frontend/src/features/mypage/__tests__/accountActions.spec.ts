// 비밀번호 변경·모든 기기 로그아웃·회원 탈퇴: 204만 성공, 명확한 거부와 결과 불명 구분, 자동 재요청 없음, 세션 정리.
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { changePassword, logoutAll, verifyPassword, withdraw } from '@/api/endpoints/account'
import { ApiContractError } from '@/api/contract'
import { ApiError } from '@/api/errors'
import { deferred, httpError } from '@/features/auth/__tests__/support'
import { takeFlowNotice } from '@/features/auth/flowNotice'
import { SESSION_STORAGE_KEY } from '@/stores/auth'
import { button, dialog, fill, inputValue, mountMyPage, press } from './harness'

vi.mock('@/api/endpoints/account', () => ({
  fetchMe: vi.fn<() => void>(), fetchProfileImage: vi.fn<() => void>(), updateNickname: vi.fn<() => void>(), uploadProfileImage: vi.fn<() => void>(), deleteProfileImage: vi.fn<() => void>(),
  changePassword: vi.fn<() => void>(), logoutAll: vi.fn<() => void>(), verifyPassword: vi.fn<() => void>(), withdraw: vi.fn<() => void>(),
}))

type Mounted = Awaited<ReturnType<typeof mountMyPage>>
let wrapper: VueWrapper
let m: Mounted

async function openPassword(): Promise<void> {
  await press('비밀번호 변경')
  await fill('currentPassword', ' 지금 값 ')
  await fill('newPassword', '새로운 값1')
  await fill('newPasswordConfirm', '새로운 값1')
}
async function agree(): Promise<void> {
  const box = document.querySelector<HTMLInputElement>('input[name="agree"]')!
  box.checked = true
  box.dispatchEvent(new Event('change'))
  await flushPromises()
}
async function openWithdraw(): Promise<void> {
  await press('회원 탈퇴')
  await fill('currentPassword', '지금 값')
  await agree()
  await press('다음', dialog()!)
}
const CASES = [
  { name: '비밀번호 변경', api: () => vi.mocked(changePassword), open: openPassword, go: '변경', path: '/login', notice: 'password-changed', unknown: '처리 결과를 확인할 수 없습니다.' },
  { name: '모든 기기 로그아웃', api: () => vi.mocked(logoutAll), open: () => press('모든 기기에서 로그아웃'), go: '로그아웃', path: '/login', notice: 'logged-out-all', unknown: '처리 결과를 확인할 수 없습니다.' },
  { name: '회원 탈퇴', api: () => vi.mocked(withdraw), open: openWithdraw, go: '회원 탈퇴', path: '/', notice: 'withdrawn', unknown: '탈퇴 처리 결과를 확인할 수 없습니다.' },
]

beforeEach(async () => {
  vi.resetAllMocks()
  vi.mocked(verifyPassword).mockResolvedValue()
  takeFlowNotice()
  m = await mountMyPage()
  wrapper = m.wrapper
})
afterEach(() => wrapper.unmount())

describe.each(CASES)('$name', ({ api, open, go, path, notice, unknown }) => {
  it('204면 한 번만 보내고 세션을 끝낸 뒤 이동한다', async () => {
    api().mockResolvedValue()
    await open()
    await press(go, dialog()!)
    expect(api()).toHaveBeenCalledTimes(1)
    expect(m.auth.token).toBeNull()
    expect(window.sessionStorage.getItem(SESSION_STORAGE_KEY)).toBeNull()
    expect(m.router.currentRoute.value.path).toBe(path)
    expect(takeFlowNotice()?.kind).toBe(notice)
  })

  it.each([
    ['연결 실패', new ApiError({ kind: 'network' })],
    ['시간 초과', new ApiError({ kind: 'timeout' })],
    ['500', httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')],
    ['code 없는 502', httpError(502, null, null)],
    ['204가 아닌 성공', new ApiContractError('x')],
  ])('결과를 알 수 없으면 완료로 보이지 않고 다시 보내지 않는다: %s', async (_n, error) => {
    api().mockRejectedValue(error)
    await open()
    await press(go, dialog()!)
    expect(dialog()!.textContent).toContain(unknown)
    // 이미 처리됐을 수 있으므로 서버 문구의 재시도 안내를 보여 주지 않는다.
    expect(dialog()!.textContent).not.toContain('다시 시도')
    expect(document.querySelectorAll('input[type="password"]')).toHaveLength(0)
    expect(m.auth.token).not.toBeNull()
    expect(takeFlowNotice()).toBeNull()
    await press('확인', dialog()!)
    expect(api()).toHaveBeenCalledTimes(1)
    expect([m.auth.token, m.router.currentRoute.value.path, takeFlowNotice()]).toEqual([null, '/login', null])
  })

  it('503·429는 처리되지 않은 것으로 안내하고 세션을 유지한다', async () => {
    api().mockRejectedValueOnce(httpError(503, 'RESOURCE_BUSY', '처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 5 }))
    await open()
    await press(go, dialog()!)
    expect(dialog()!.textContent).toContain('처리하지 못했습니다.')
    expect(dialog()!.textContent).not.toContain('확인할 수 없습니다')
    expect(m.auth.token).not.toBeNull()
    expect(api()).toHaveBeenCalledTimes(1)
  })

  it('처리 중에는 중복 제출·닫기를 막는다', async () => {
    api().mockReturnValue(new Promise(() => {}))
    await open()
    const b = button(go, dialog()!)
    b.click()
    b.click()
    await flushPromises()
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()
    expect(api()).toHaveBeenCalledTimes(1)
    expect(dialog()).not.toBeNull()
  })

  it('이전 세션의 늦은 응답은 새 계정의 세션을 끝내지 않는다', async () => {
    const slow = deferred<void>()
    api().mockReturnValue(slow.promise)
    await open()
    await press(go, dialog()!)
    m.auth.startSession('n.e.w')
    slow.reject(new ApiError({ kind: 'stale' }))
    await flushPromises()
    expect(m.auth.token).toBe('n.e.w')
    expect(takeFlowNotice()).toBeNull()
  })
})

describe('비밀번호 입력', () => {
  it('현재 비밀번호는 다듬지 않고 그대로 보낸다', async () => {
    vi.mocked(changePassword).mockResolvedValue()
    await openPassword()
    await press('변경', dialog()!)
    expect(changePassword).toHaveBeenCalledWith(' 지금 값 ', '새로운 값1')
  })

  it('빈 값과 확인 불일치는 보내지 않고 첫 오류로 포커스한다', async () => {
    await press('비밀번호 변경')
    await press('변경', dialog()!)
    expect(dialog()!.textContent).toContain('현재 비밀번호를 입력해 주세요.')
    expect((document.activeElement as HTMLInputElement).name).toBe('currentPassword')
    await fill('currentPassword', 'a')
    await fill('newPassword', 'b')
    await fill('newPasswordConfirm', 'c')
    await press('변경', dialog()!)
    expect((document.activeElement as HTMLInputElement).name).toBe('newPasswordConfirm')
    expect(changePassword).not.toHaveBeenCalled()
  })

  it('불일치는 현재 비밀번호 입력란에 보여 준다', async () => {
    vi.mocked(changePassword).mockRejectedValue(httpError(400, 'CURRENT_PASSWORD_MISMATCH', '현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.'))
    await openPassword()
    await press('변경', dialog()!)
    expect((document.activeElement as HTMLInputElement).name).toBe('currentPassword')
    expect(dialog()!.textContent).toContain('현재 비밀번호와 일치하지 않습니다.')
    expect(m.auth.token).not.toBeNull()
  })

  it('현재 비밀번호가 틀리면 그 칸만 비우고 새 비밀번호 두 칸은 유지한다. 고쳐서 다시 보낼 수 있다', async () => {
    vi.mocked(changePassword).mockRejectedValueOnce(httpError(400, 'CURRENT_PASSWORD_MISMATCH', '현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.'))
    await openPassword()
    await press('변경', dialog()!)
    expect(['currentPassword', 'newPassword', 'newPasswordConfirm'].map(inputValue)).toEqual(['', '새로운 값1', '새로운 값1'])
    vi.mocked(changePassword).mockResolvedValue()
    await fill('currentPassword', '맞는 값')
    await press('변경', dialog()!)
    expect(vi.mocked(changePassword).mock.calls).toEqual([
      [' 지금 값 ', '새로운 값1'],
      ['맞는 값', '새로운 값1'],
    ])
  })

  it.each([
    ['새 비밀번호 형식 오류', httpError(400, 'INVALID_REQUEST', '입력 오류', { fieldErrors: [{ field: 'newPassword', reason: 'x', message: '서버 문구: 규칙' }] })],
    ['현재 비밀번호 형식 오류', httpError(400, 'INVALID_REQUEST', '입력 오류', { fieldErrors: [{ field: 'currentPassword', reason: 'x', message: '서버 문구: 필수' }] })],
    ['요청 제한', httpError(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 30 })],
    ['처리 지연', httpError(503, 'RESOURCE_BUSY', '처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 5 })],
  ])('불일치가 아닌 거부는 입력을 비우지 않는다: %s', async (_n, error) => {
    vi.mocked(changePassword).mockRejectedValue(error)
    await openPassword()
    await press('변경', dialog()!)
    expect(['currentPassword', 'newPassword', 'newPasswordConfirm'].map(inputValue)).toEqual([' 지금 값 ', '새로운 값1', '새로운 값1'])
    expect(changePassword).toHaveBeenCalledTimes(1)
  })

  it('취소하고 다시 열면 비어 있다', async () => {
    await openPassword()
    await press('취소')
    await press('비밀번호 변경')
    expect([inputValue('currentPassword'), inputValue('newPassword')]).toEqual(['', ''])
  })
})

describe('탈퇴 전 비밀번호 확인', () => {
  const MISMATCH = '현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.'
  const title = () => dialog()!.querySelector('h2')?.textContent
  async function fillForm(): Promise<void> {
    await press('회원 탈퇴')
    await fill('currentPassword', ' 지금 값 ')
    await agree()
  }

  it('일치하면 확인 요청 1건 뒤 마지막 확인으로 가고, 탈퇴는 사용자가 누를 때만 같은 비밀번호로 보낸다', async () => {
    vi.mocked(withdraw).mockResolvedValue()
    await fillForm()
    await press('다음', dialog()!)
    expect(verifyPassword).toHaveBeenCalledExactlyOnceWith(' 지금 값 ')
    expect(withdraw).not.toHaveBeenCalled()
    expect(title()).toBe('정말 탈퇴할까요?')
    expect(dialog()!.textContent).toContain('a@example.test')
    expect(dialog()!.textContent).toContain('복구할 수 없습니다.')
    await press('회원 탈퇴', dialog()!)
    expect(withdraw).toHaveBeenCalledExactlyOnceWith(' 지금 값 ')
    expect(verifyPassword).toHaveBeenCalledTimes(1)
  })

  it('불일치면 입력 화면에 머물고 비운 뒤 그 입력란에 문구를 보여 준다', async () => {
    vi.mocked(verifyPassword).mockRejectedValue(httpError(400, 'CURRENT_PASSWORD_MISMATCH', MISMATCH))
    await fillForm()
    await press('다음', dialog()!)
    expect(title()).toBe('회원 탈퇴')
    expect(inputValue('currentPassword')).toBe('')
    const input = document.activeElement as HTMLInputElement
    expect(input.name).toBe('currentPassword')
    expect(document.getElementById(input.getAttribute('aria-describedby')!)?.textContent).toBe(MISMATCH)
    expect(document.querySelector<HTMLInputElement>('input[name="agree"]')!.checked).toBe(true)
    expect([verifyPassword, withdraw].map((f) => vi.mocked(f).mock.calls.length)).toEqual([1, 0])
    expect(m.auth.token).not.toBeNull()
  })

  it.each([
    ['연결 실패', new ApiError({ kind: 'network' })],
    ['시간 초과', new ApiError({ kind: 'timeout' })],
    ['500', httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')],
    ['204가 아닌 성공', new ApiContractError('x')],
    ['점검 중 503', httpError(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다.')],
  ])('확인하지 못하면 다음으로 가지 않고, 탈퇴 결과를 알 수 없다고 하지 않으며 다시 보내지 않는다: %s', async (_n, error) => {
    vi.mocked(verifyPassword).mockRejectedValue(error)
    await fillForm()
    await press('다음', dialog()!)
    expect(title()).toBe('회원 탈퇴')
    expect(dialog()!.querySelector('[role="alert"]')?.textContent?.trim()).toBeTruthy()
    expect(dialog()!.textContent).not.toContain('탈퇴 처리 결과')
    expect(dialog()!.textContent).not.toContain('로그아웃됩니다')
    expect((document.activeElement as HTMLInputElement).name).toBe('currentPassword')
    expect([verifyPassword, withdraw].map((f) => vi.mocked(f).mock.calls.length)).toEqual([1, 0])
    expect(m.auth.token).not.toBeNull()
    vi.mocked(verifyPassword).mockResolvedValue()
    await press('다음', dialog()!)
    expect(title()).toBe('정말 탈퇴할까요?')
  })

  it('429면 대기 안내를 보이고 기다리는 동안 다시 보낼 수 없다', async () => {
    vi.mocked(verifyPassword).mockRejectedValue(httpError(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 185 }))
    await fillForm()
    await press('다음', dialog()!)
    expect(dialog()!.textContent).toContain('시도 횟수가 너무 많습니다.')
    expect(button('다음', dialog()!).disabled).toBe(true)
    dialog()!.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true, bubbles: true }))
    await flushPromises()
    expect(verifyPassword).toHaveBeenCalledTimes(1)
  })

  it('확인 중에는 중복 요청·입력 변경을 막고 포커스를 창 안에 둔다', async () => {
    vi.mocked(verifyPassword).mockReturnValue(new Promise(() => {}))
    await fillForm()
    const form = dialog()!.querySelector('form')!
    const next = button('다음', dialog()!)
    next.click()
    next.click()
    form.dispatchEvent(new Event('submit', { cancelable: true, bubbles: true }))
    await flushPromises()
    expect(verifyPassword).toHaveBeenCalledTimes(1)
    expect(button('처리 중…', dialog()!).disabled).toBe(true)
    expect(document.querySelector<HTMLInputElement>('input[name="currentPassword"]')!.disabled).toBe(true)
    expect(document.querySelector<HTMLInputElement>('input[name="agree"]')!.disabled).toBe(true)
    expect(document.activeElement?.tagName).toBe('H2')
  })

  it.each([
    ['취소', () => press('취소')],
    ['Esc', async () => void document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))],
  ])('확인 중에 %s로 닫으면 늦은 응답은 버리고, 다시 열면 비어 있다', async (_n, close) => {
    const slow = deferred<void>()
    vi.mocked(verifyPassword).mockReturnValue(slow.promise)
    await fillForm()
    await press('다음', dialog()!)
    await close()
    await flushPromises()
    expect(dialog()).toBeNull()
    await press('회원 탈퇴')
    slow.resolve()
    await flushPromises()
    expect(title()).toBe('회원 탈퇴')
    expect(inputValue('currentPassword')).toBe('')
    expect(withdraw).not.toHaveBeenCalled()
  })

  it('확인 중에 세션이 끝나거나 계정이 바뀌면 창이 닫히고 늦은 응답이 새 세션에 영향을 주지 않는다', async () => {
    const slow = deferred<void>()
    vi.mocked(verifyPassword).mockReturnValue(slow.promise)
    await fillForm()
    await press('다음', dialog()!)
    m.auth.endSession()
    m.auth.startSession('n.e.w')
    slow.resolve()
    await flushPromises()
    expect(dialog()).toBeNull()
    expect(document.querySelectorAll('input[type="password"]')).toHaveLength(0)
    expect(m.auth.token).toBe('n.e.w')
    expect(withdraw).not.toHaveBeenCalled()
  })

  it('확인에 성공해도 최종 요청이 거부되면 탈퇴되지 않는다', async () => {
    await fillForm()
    await press('다음', dialog()!)
    vi.mocked(withdraw).mockRejectedValue(httpError(400, 'CURRENT_PASSWORD_MISMATCH', MISMATCH))
    await press('회원 탈퇴', dialog()!)
    expect(title()).toBe('회원 탈퇴')
    expect(inputValue('currentPassword')).toBe('')
    expect(m.auth.token).not.toBeNull()
  })

  it('비밀번호를 브라우저 저장소·주소에 남기지 않는다', async () => {
    await fillForm()
    await fill('currentPassword', '저장금지값')
    await press('다음', dialog()!)
    const kept = JSON.stringify([{ ...window.sessionStorage }, { ...window.localStorage }, window.location.href, m.router.currentRoute.value.fullPath, window.history.state])
    expect(kept.includes('저장금지값')).toBe(false)
  })
})

describe('탈퇴 안전장치', () => {
  it('결과를 알 수 없으면 창을 닫을 때 로그아웃된다고 알리고, Esc로 닫아도 로그인 화면으로 간다', async () => {
    vi.mocked(withdraw).mockRejectedValue(new ApiError({ kind: 'network' }))
    await openWithdraw()
    await press('회원 탈퇴', dialog()!)
    expect(dialog()!.querySelector('h2')?.textContent).toBe('탈퇴 처리 결과를 확인할 수 없습니다.')
    const detail = document.getElementById(dialog()!.getAttribute('aria-describedby')!)
    expect(detail?.textContent).toBe('이 창을 닫으면 로그아웃됩니다.\n다시 로그인한 뒤 계정 상태를 확인해 주세요.')
    expect(m.auth.token).not.toBeNull()
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()
    expect([m.auth.token, m.router.currentRoute.value.path, takeFlowNotice()]).toEqual([null, '/login', null])
    expect(withdraw).toHaveBeenCalledTimes(1)
  })

  it('비밀번호와 확인란이 모두 있어야 다음으로 가고, 어느 단계에서도 처음 포커스는 제목이다', async () => {
    await press('회원 탈퇴')
    expect(document.activeElement?.tagName).toBe('H2')
    expect(dialog()!.textContent).toContain('계정과 저장된 데이터가 삭제')
    expect(dialog()!.textContent).toContain('복구할 수 없습니다.')
    expect(button('다음', dialog()!).disabled).toBe(true)
    await fill('currentPassword', 'a')
    expect(button('다음', dialog()!).disabled).toBe(true)
    await agree()
    await press('다음', dialog()!)
    expect(withdraw).not.toHaveBeenCalled()
    expect(document.activeElement?.tagName).toBe('H2')
    expect(dialog()!.textContent).toContain('a@example.test')
  })

  it('비밀번호 불일치면 입력 단계로 돌아가 비우고 그 입력란으로 간다', async () => {
    vi.mocked(withdraw).mockRejectedValue(httpError(400, 'CURRENT_PASSWORD_MISMATCH', '현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.'))
    await openWithdraw()
    await press('회원 탈퇴', dialog()!)
    expect(inputValue('currentPassword')).toBe('')
    expect((document.activeElement as HTMLInputElement).name).toBe('currentPassword')
    expect(withdraw).toHaveBeenCalledTimes(1)
  })

  it('마지막 관리자는 서버 이유를 보여 주고 계정을 유지한다', async () => {
    vi.mocked(withdraw).mockRejectedValue(httpError(409, 'LAST_ADMIN_REQUIRED', '관리자는 최소 1명 필요합니다.'))
    await openWithdraw()
    await press('회원 탈퇴', dialog()!)
    expect(dialog()!.textContent).toContain('관리자는 최소 1명 필요합니다.')
    expect(m.auth.token).not.toBeNull()
  })

  it('취소하면 입력이 남지 않는다', async () => {
    await openWithdraw()
    await press('취소')
    await press('회원 탈퇴')
    expect(inputValue('currentPassword')).toBe('')
    expect(document.querySelector<HTMLInputElement>('input[name="agree"]')!.checked).toBe(false)
  })
})
