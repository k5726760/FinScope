import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { deleteProfileImage, fetchMe, fetchProfileImage, updateNickname, uploadProfileImage, type MeUpdate } from '@/api/endpoints/account'
import { ApiError } from '@/api/errors'
import { deferred, httpError, me } from '@/features/auth/__tests__/support'
import { useProfileImageStore } from '@/stores/profileImage'
import { checkPhoto, drawStoredPreview } from '../photoFile'
import { button, dialog, fill, inputValue, mountMyPage, press, text } from './harness'

vi.mock('@/api/endpoints/account', () => ({
  fetchMe: vi.fn<() => void>(), fetchProfileImage: vi.fn<() => void>(), updateNickname: vi.fn<() => void>(), uploadProfileImage: vi.fn<() => void>(), deleteProfileImage: vi.fn<() => void>(),
  changePassword: vi.fn<() => void>(), logoutAll: vi.fn<() => void>(), withdraw: vi.fn<() => void>(),
}))
vi.mock('../photoFile', () => ({ checkPhoto: vi.fn<() => void>(), drawStoredPreview: vi.fn<() => void>() }))

let wrapper: VueWrapper
async function open(profile = {}) {
  const m = await mountMyPage(profile)
  wrapper = m.wrapper
  return m
}
const conflict = () => httpError(409, 'CONCURRENT_MODIFICATION', '서버 충돌 문구')
const PHOTO = { hasProfileImage: true, profileImageUpdatedAt: '2026-12-24T10:00:00Z' }

beforeEach(() => {
  vi.resetAllMocks()
  URL.createObjectURL = vi.fn<() => string>(() => 'blob:test/1')
  URL.revokeObjectURL = vi.fn<(u: string) => void>()
  vi.mocked(fetchProfileImage).mockResolvedValue(new Blob(['a']))
})
afterEach(() => {
  wrapper?.unmount()
  vi.restoreAllMocks()
})

describe('화면', () => {
  it('내 정보와 인증 마크를 보여 주고 이메일은 바꿀 수 없다', async () => {
    await open()
    for (const t of ['프로필', '기존이름', 'a@example.test', '2026', '계정 관리', '로그인 관리', '비밀번호 변경', '모든 기기에서 로그아웃', '회원 탈퇴']) expect(text()).toContain(t)
    expect(document.querySelector('img[alt="인증된 이메일"]')).not.toBeNull()
    expect(text()).not.toContain('이메일 인증하기')
    expect(document.querySelectorAll('input')).toHaveLength(0)
  })

  it('회원 번호는 이미 받은 내 정보로 읽기 전용으로 보여 주고 새로 요청하지 않는다', async () => {
    await open({ userId: 4821 })
    const row = [...document.querySelectorAll('.row')].find((r) => r.textContent?.includes('회원 번호'))!
    expect(row.textContent).toContain('4821')
    expect(row.querySelectorAll('button, input, a')).toHaveLength(0)
    expect(fetchMe).not.toHaveBeenCalled()
  })

  it('미인증이면 사진 등록을 막고 기존 인증 안내로 연결한다. 닉네임은 바꿀 수 있다', async () => {
    await open({ emailVerified: false, nickname: null })
    expect(button('사진 등록').disabled).toBe(true)
    expect(text()).toContain('이메일 인증 후 프로필 사진을 등록하거나 변경할 수 있습니다.')
    expect(text()).toContain('등록된 닉네임이 없습니다.')
    const link = [...document.querySelectorAll('a')].find((a) => a.textContent === '이메일 인증하기')!
    expect(link.getAttribute('href')).toBe('/verify-required?redirect=/mypage')
    expect(document.querySelector('img[alt="인증된 이메일"]')).toBeNull()
    expect(button('닉네임 등록').disabled).toBe(false)
  })

  it('미인증이어도 이미 등록한 사진은 보고 지울 수 있지만 바꿀 수 없다', async () => {
    await open({ emailVerified: false, ...PHOTO })
    expect(button('사진 변경').disabled).toBe(true)
    expect(button('사진 삭제').disabled).toBe(false)
    expect(button('프로필 사진 크게 보기')).toBeTruthy()
  })

  it('사진을 못 받으면 기본 이미지와 다시 시도를 보여 준다', async () => {
    vi.mocked(fetchProfileImage).mockReset().mockRejectedValueOnce(httpError(500, null, null)).mockResolvedValue(new Blob(['a']))
    await open(PHOTO)
    expect(text()).toContain('사진을 불러오지 못했습니다.')
    await press('다시 시도')
    expect(text()).not.toContain('사진을 불러오지 못했습니다.')
  })

  it('확대 보기를 열고 닫으면 사진 버튼으로 포커스가 돌아온다', async () => {
    await open(PHOTO)
    button('프로필 사진 크게 보기').focus()
    await press('프로필 사진 크게 보기')
    expect(dialog()?.querySelector('img')?.getAttribute('alt')).toBe('내 프로필 사진')
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()
    expect(dialog()).toBeNull()
    expect(document.activeElement).toBe(button('프로필 사진 크게 보기'))
  })

  it('이메일 인증을 마치고 돌아오면 다시 읽고, 대화상자가 열려 있으면 읽지 않는다', async () => {
    const { auth } = await open({ emailVerified: false })
    vi.mocked(fetchMe).mockResolvedValue({ me: me({ emailVerified: true }), etag: '"1"' })
    await press('닉네임 변경')
    document.dispatchEvent(new Event('visibilitychange'))
    await flushPromises()
    expect(fetchMe).not.toHaveBeenCalled()
    await press('취소')
    document.dispatchEvent(new Event('visibilitychange'))
    await flushPromises()
    expect(fetchMe).toHaveBeenCalledTimes(1)
    expect(auth.emailVerified).toBe(true)
  })
})

describe('닉네임', () => {
  it('저장하면 현재 ETag로 한 번 보내고 새 값·ETag를 반영한다', async () => {
    const { auth } = await open()
    vi.mocked(updateNickname).mockResolvedValue({ me: me({ nickname: '새이름' }), etag: '"2"' })
    await press('닉네임 변경')
    expect(document.activeElement).toBe(document.querySelector('input[name="nickname"]'))
    await fill('nickname', '새이름')
    await press('변경', dialog()!)
    expect(updateNickname).toHaveBeenCalledExactlyOnceWith('새이름', '"1"')
    expect([auth.me?.nickname, auth.meEtag]).toEqual(['새이름', '"2"'])
    expect(dialog()).toBeNull()
    expect(text()).toContain('닉네임이 저장되었습니다.')
  })

  it('비우고 저장하면 null을 보내고, 없는데 비어 있으면 보낼 수 없다', async () => {
    await open()
    vi.mocked(updateNickname).mockResolvedValue({ me: me(), etag: '"2"' })
    await press('닉네임 변경')
    expect(text()).toContain('비워 두고 저장하면 닉네임이 삭제됩니다.')
    await fill('nickname', '  ')
    await press('변경', dialog()!)
    expect(updateNickname).toHaveBeenCalledExactlyOnceWith(null, '"1"')
    await press('닉네임 등록')
    expect(button('등록', dialog()!).disabled).toBe(true)
  })

  it('바뀐 것이 없으면 요청하지 않고 닫는다', async () => {
    await open()
    await press('닉네임 변경')
    await press('변경', dialog()!)
    expect([vi.mocked(updateNickname).mock.calls.length, dialog()]).toEqual([0, null])
  })

  it('409면 입력을 유지하고 최신 값을 보여 주며, 다시 누를 때만 새 ETag로 보낸다', async () => {
    await open()
    vi.mocked(updateNickname).mockRejectedValueOnce(conflict()).mockResolvedValueOnce({ me: me({ nickname: '내입력' }), etag: '"8"' })
    vi.mocked(fetchMe).mockResolvedValue({ me: me({ nickname: '다른기기' }), etag: '"7"' })
    await press('닉네임 변경')
    await fill('nickname', '내입력')
    await press('변경', dialog()!)
    expect(updateNickname).toHaveBeenCalledTimes(1)
    expect(inputValue('nickname')).toBe('내입력')
    expect(dialog()!.textContent).toContain('다른 곳에서 내 정보가 변경되었습니다.')
    expect(dialog()!.textContent).toContain('현재 닉네임: 다른기기')
    expect(dialog()!.textContent).not.toContain('서버 충돌 문구')
    await press('변경', dialog()!)
    expect(updateNickname).toHaveBeenLastCalledWith('내입력', '"7"')
    expect(updateNickname).toHaveBeenCalledTimes(2)
  })

  it.each([
    ['연결 실패', new ApiError({ kind: 'network' })],
    ['시간 초과', new ApiError({ kind: 'timeout' })],
    ['500', httpError(500, 'INTERNAL_ERROR', '서버 오류')],
    ['계약과 다른 응답', new Error('contract')],
  ])('결과를 알 수 없으면 단정하지 않고 내 정보만 다시 읽는다: %s', async (_n, error) => {
    await open()
    vi.mocked(updateNickname).mockRejectedValue(error)
    vi.mocked(fetchMe).mockResolvedValue({ me: me({ nickname: '내입력' }), etag: '"2"' })
    await press('닉네임 변경')
    await fill('nickname', '내입력')
    await press('변경', dialog()!)
    expect(dialog()!.textContent).toContain('처리 결과를 확인할 수 없습니다.')
    expect(dialog()!.textContent).toContain('현재 닉네임: 내입력')
    expect([vi.mocked(updateNickname).mock.calls.length, vi.mocked(fetchMe).mock.calls.length]).toEqual([1, 1])
  })

  it('최신 정보도 못 읽으면 현재 값을 보여 주지 않는다', async () => {
    await open()
    vi.mocked(updateNickname).mockRejectedValue(conflict())
    vi.mocked(fetchMe).mockRejectedValue(new ApiError({ kind: 'network' }))
    await press('닉네임 변경')
    await fill('nickname', '내입력')
    await press('변경', dialog()!)
    expect(dialog()!.textContent).toContain('내 정보를 불러오지 못했습니다.')
    expect(dialog()!.textContent).not.toContain('현재 닉네임')
  })

  it('입력 오류는 입력란에, 429는 대기 안내로 보여 주고 다시 보내지 않는다', async () => {
    await open()
    vi.mocked(updateNickname).mockRejectedValueOnce(httpError(400, 'INVALID_REQUEST', '공통', { fieldErrors: [{ field: 'nickname', reason: 'x', message: '닉네임 규칙 문구' }] }))
    await press('닉네임 변경')
    await fill('nickname', '!')
    await press('변경', dialog()!)
    expect(document.querySelector('input[name="nickname"]')?.getAttribute('aria-invalid')).toBe('true')
    expect(dialog()!.textContent).toContain('닉네임 규칙 문구')
    vi.mocked(updateNickname).mockRejectedValueOnce(httpError(503, 'RESOURCE_BUSY', '처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 5 }))
    await press('변경', dialog()!)
    expect(button('변경', dialog()!).disabled).toBe(true)
    expect(updateNickname).toHaveBeenCalledTimes(2)
  })

  it('처리 중에는 두 번 보내지 않고 닫히지 않는다', async () => {
    await open()
    const slow = deferred<MeUpdate>()
    vi.mocked(updateNickname).mockReturnValue(slow.promise)
    await press('닉네임 변경')
    await fill('nickname', '새이름')
    const form = dialog()!.querySelector('form')!
    form.dispatchEvent(new Event('submit', { cancelable: true }))
    form.dispatchEvent(new Event('submit', { cancelable: true }))
    await flushPromises()
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()
    expect(updateNickname).toHaveBeenCalledTimes(1)
    expect(dialog()).not.toBeNull()
  })

  it('처리 중 화면을 나가면 확인하고, 취소하면 남는다', async () => {
    const { router } = await open()
    vi.mocked(updateNickname).mockReturnValue(new Promise(() => {}))
    await press('닉네임 변경')
    await fill('nickname', '새이름')
    await press('변경', dialog()!)
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false)
    await router.push('/home')
    expect(ask).toHaveBeenCalledExactlyOnceWith('처리 중입니다. 화면을 나가면 결과를 확인하지 못할 수 있습니다. 나가시겠습니까?')
    expect(router.currentRoute.value.path).toBe('/mypage')
  })
})

describe('사진', () => {
  async function pick(name = 'a.png') {
    const input = document.querySelector<HTMLInputElement>('input[type="file"]')!
    Object.defineProperty(input, 'files', { configurable: true, value: [new File(['x'], name)] })
    input.dispatchEvent(new Event('change'))
    await flushPromises()
  }

  it('고른 뒤 미리보기를 확인하고 등록하면 원본을 한 번 보내고 사진을 새로 받는다', async () => {
    const { auth } = await open()
    vi.mocked(checkPhoto).mockResolvedValue({ ok: true, upright: new Blob(['u']) })
    vi.mocked(uploadProfileImage).mockResolvedValue({ me: me(PHOTO), etag: '"2"' })
    await press('사진 등록')
    expect(button('등록', dialog()!).disabled).toBe(true)
    await pick()
    expect(drawStoredPreview).toHaveBeenCalledTimes(1)
    await press('등록', dialog()!)
    expect(uploadProfileImage).toHaveBeenCalledTimes(1)
    expect((vi.mocked(uploadProfileImage).mock.calls[0]![0] as File).name).toBe('a.png')
    expect(vi.mocked(uploadProfileImage).mock.calls[0]![1]).toBe('"1"')
    expect([auth.meEtag, dialog(), vi.mocked(fetchProfileImage).mock.calls.length]).toEqual(['"2"', null, 1])
    expect(useProfileImageStore().url).toBe('blob:test/1')
  })

  it.each([
    ['format', 'JPG, JPEG 또는 PNG 형식의 이미지 파일을 선택해 주세요.'],
    ['size', '2MB 이하의 이미지 파일을 선택해 주세요.'],
    ['dimensions', '지원하지 않는 이미지 크기입니다. 다른 이미지를 선택해 주세요.'],
  ] as const)('사전 검사에서 걸리면 보내지 않는다: %s', async (problem, message) => {
    await open()
    vi.mocked(checkPhoto).mockResolvedValue({ ok: false, problem })
    await press('사진 등록')
    await pick()
    expect(dialog()!.textContent).toContain(message)
    expect(button('등록', dialog()!).disabled).toBe(true)
  })

  it('브라우저가 읽지 못하는 그림도 보내지 않는다', async () => {
    await open()
    vi.mocked(checkPhoto).mockResolvedValue({ ok: true, upright: new Blob() })
    vi.mocked(drawStoredPreview).mockRejectedValue(new Error('decode'))
    await press('사진 등록')
    await pick()
    expect(dialog()!.textContent).toContain('사진을 읽을 수 없습니다. 다른 사진을 선택해 주세요.')
    expect(button('등록', dialog()!).disabled).toBe(true)
  })

  it('먼저 고른 파일의 늦은 검사 결과가 나중 파일을 덮지 않는다', async () => {
    await open()
    const first = deferred<Awaited<ReturnType<typeof checkPhoto>>>()
    vi.mocked(checkPhoto).mockReturnValueOnce(first.promise).mockResolvedValueOnce({ ok: true, upright: new Blob() })
    vi.mocked(uploadProfileImage).mockResolvedValue({ me: me(PHOTO), etag: '"2"' })
    await press('사진 등록')
    await pick('first.png')
    await pick('second.png')
    first.resolve({ ok: false, problem: 'format' })
    await flushPromises()
    await press('등록', dialog()!)
    expect((vi.mocked(uploadProfileImage).mock.calls[0]![0] as File).name).toBe('second.png')
  })

  it('409면 고른 사진을 유지하고, 413은 사진 입력란 오류로 보여 준다', async () => {
    await open(PHOTO)
    vi.mocked(checkPhoto).mockResolvedValue({ ok: true, upright: new Blob() })
    vi.mocked(uploadProfileImage).mockRejectedValueOnce(conflict()).mockRejectedValueOnce(httpError(413, 'FILE_TOO_LARGE', '2MB 이하의 이미지 파일을 선택해 주세요.'))
    vi.mocked(fetchMe).mockResolvedValue({ me: me(PHOTO), etag: '"7"' })
    await press('사진 변경')
    await pick()
    await press('변경', dialog()!)
    expect(dialog()!.textContent).toContain('a.png')
    expect(uploadProfileImage).toHaveBeenCalledTimes(1)
    await press('변경', dialog()!)
    expect(vi.mocked(uploadProfileImage).mock.calls[1]![1]).toBe('"7"')
    expect(dialog()!.textContent).toContain('2MB 이하의 이미지 파일을 선택해 주세요.')
  })

  it('삭제는 확인한 뒤 한 번 보내고, 처음 포커스는 제목이며, 끝나면 남은 버튼으로 간다', async () => {
    await open(PHOTO)
    vi.mocked(deleteProfileImage).mockResolvedValue({ me: me(), etag: '"2"' })
    button('사진 삭제').focus()
    await press('사진 삭제')
    expect(document.activeElement?.tagName).toBe('H2')
    expect(deleteProfileImage).not.toHaveBeenCalled()
    await press('삭제', dialog()!)
    expect(deleteProfileImage).toHaveBeenCalledExactlyOnceWith('"1"')
    expect(useProfileImageStore().url).toBeNull()
    expect(document.activeElement).toBe(button('사진 등록'))
  })
})
