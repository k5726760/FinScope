// 마이페이지 API 계약: 헤더·본문·성공 상태·응답 검사. 실제 요청 없이 http 계층만 대체한다.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { changePassword, deleteProfileImage, fetchMe, fetchProfileImage, logoutAll, parseMe, updateNickname, uploadProfileImage, verifyPassword, withdraw } from '../endpoints/account'
import { getShared, request } from '../http'
import { me } from '@/features/auth/__tests__/support'

vi.mock('../http', () => ({ request: vi.fn<() => void>(), getShared: vi.fn<() => void>() }))
const send = vi.mocked(request)
const res = (status: number, data: unknown = '', headers: Record<string, string> = {}) => ({ status, data, headers }) as never

beforeEach(() => vi.resetAllMocks())

describe('내 정보 수정', () => {
  it('닉네임은 If-Match와 함께 한 번 보내고 새 ETag를 돌려준다', async () => {
    send.mockResolvedValue(res(200, me({ nickname: '새이름' }), { etag: '"4"' }))
    expect(await updateNickname('새이름', '"3"')).toEqual({ me: me({ nickname: '새이름' }), etag: '"4"' })
    expect(send).toHaveBeenCalledExactlyOnceWith('PATCH', '/me', { data: { nickname: '새이름' }, headers: { 'If-Match': '"3"' } })
  })

  it('비우기는 null을 보낸다', async () => {
    send.mockResolvedValue(res(200, me(), { etag: '"4"' }))
    await updateNickname(null, '"3"')
    expect(send.mock.calls[0]![2]).toMatchObject({ data: { nickname: null } })
  })

  it.each([
    ['ETag 없음', res(200, me())],
    ['본문이 다름', res(200, { userId: 1 }, { etag: '"4"' })],
    ['202', res(202, me(), { etag: '"4"' })],
  ])('계약과 다른 응답은 성공으로 처리하지 않는다: %s', async (_n, r) => {
    send.mockResolvedValue(r)
    await expect(updateNickname('a1', '"3"')).rejects.toThrow('contract')
  })

  it('parseMe는 필드 형식이 다르면 null', () => {
    expect(parseMe(me())).toEqual(me())
    for (const bad of [{ role: 'X' }, { emailVerified: 'true' }, { nickname: undefined }, { userId: '1' }, { hasProfileImage: null }]) expect(parseMe({ ...me(), ...bad })).toBeNull()
  })

  it('fresh 조회는 진행 중인 조회를 나눠 쓰지 않는다', async () => {
    send.mockResolvedValue(res(200, me(), { etag: '"1"' }))
    vi.mocked(getShared).mockResolvedValue(res(200, me(), { etag: '"0"' }))
    expect((await fetchMe()).etag).toBe('"0"')
    expect((await fetchMe(true)).etag).toBe('"1"')
  })
})

describe('사진', () => {
  it('원본 내용은 그대로, 원래 파일 이름은 보내지 않는다', async () => {
    send.mockResolvedValue(res(200, me({ hasProfileImage: true }), { etag: '"2"' }))
    const file = new File([new Uint8Array([1, 2, 3])], '내 얼굴.jpg', { type: 'image/jpeg' })
    await uploadProfileImage(file, '"1"')
    const [method, url, opts] = send.mock.calls[0]!
    expect([method, url, opts?.headers]).toEqual(['PUT', '/me/profile-image', { 'If-Match': '"1"' }])
    const sent = (opts!.data as FormData).get('file') as File
    expect(sent.name).toBe('profile')
    expect(sent.size).toBe(3)
  })

  it('조회는 200이면 파일, 204면 null, 그 밖은 오류', async () => {
    const blob = new Blob(['x'])
    send.mockResolvedValueOnce(res(200, blob)).mockResolvedValueOnce(res(204, new Blob())).mockResolvedValueOnce(res(200, 'html'))
    expect(await fetchProfileImage()).toBe(blob)
    expect(await fetchProfileImage()).toBeNull()
    await expect(fetchProfileImage()).rejects.toThrow('contract')
    expect(send.mock.calls[0]![2]).toMatchObject({ responseType: 'blob' })
  })

  it('삭제도 If-Match를 보낸다', async () => {
    send.mockResolvedValue(res(200, me(), { etag: '"2"' }))
    await deleteProfileImage('"1"')
    expect(send).toHaveBeenCalledExactlyOnceWith('DELETE', '/me/profile-image', { headers: { 'If-Match': '"1"' } })
  })
})

describe('204만 성공', () => {
  it.each([
    ['PUT', '/me/password', { currentPassword: ' 옛 ', newPassword: 'n' }, () => changePassword(' 옛 ', 'n')],
    ['POST', '/me/logout-all', undefined, () => logoutAll()],
    ['POST', '/me/password-verification', { currentPassword: ' 옛 ' }, () => verifyPassword(' 옛 ')],
    ['POST', '/me/withdrawal', { currentPassword: ' 옛 ' }, () => withdraw(' 옛 ')],
  ] as const)('%s %s', async (method, url, data, run) => {
    send.mockResolvedValueOnce(res(204))
    await run()
    expect(send).toHaveBeenCalledExactlyOnceWith(method, url, { data })
    for (const status of [200, 202]) {
      send.mockResolvedValueOnce(res(status))
      await expect(run()).rejects.toThrow('contract')
    }
  })
})
