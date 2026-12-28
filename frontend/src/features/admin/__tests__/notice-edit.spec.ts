// 공지 작성·수정: 입력 확인, If-Match, 충돌·결과 불명에서 입력 보존과 자동 재전송 없음, 게시·삭제 확인, 이탈 확인.
import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createNotice, deleteNotice, fetchAdminNotice, setNoticePublished, updateNotice } from '@/api/endpoints/admin'
import { ApiError } from '@/api/errors'
import { pageTitle } from '@/app/pageTitle'
import { deferred, httpError } from '@/features/auth/__tests__/support'
import { button, dialog, press, text } from '@/features/mypage/__tests__/harness'
import NoticeEditView from '../NoticeEditView.vue'
import { field, mountAdmin, notice, type } from './support'

vi.mock('@/api/endpoints/admin')
vi.mock('@/api/endpoints/serviceStatus', () => ({ fetchServiceStatus: vi.fn<() => Promise<never>>(() => Promise.reject(new Error('test'))) }))
const get = vi.mocked(fetchAdminNotice)
const post = vi.mocked(createNotice)
const put = vi.mocked(updateNotice)
const publish = vi.mocked(setNoticePublished)
const remove = vi.mocked(deleteNotice)
const open = (path = '/admin/notices/5') => mountAdmin(path, { 'notices/new': NoticeEditView, 'notices/:id': NoticeEditView })
const v = (over = {}, etag = '"1"') => ({ item: notice(over), etag })

beforeEach(() => {
  vi.resetAllMocks()
  get.mockResolvedValue(v())
})
afterEach(() => vi.restoreAllMocks())

describe('공지 작성', () => {
  it('비었거나 너무 길면 보내지 않고 첫 오류로 초점을 옮긴다', async () => {
    await open('/admin/notices/new')
    await press('초안으로 저장')
    expect(text()).toContain('제목을 입력해 주세요.')
    expect(text()).toContain('본문을 입력해 주세요.')
    expect(document.activeElement).toBe(field('제목'))
    await type('제목', '가'.repeat(101))
    await type('본문', '😀'.repeat(5000))
    await press('초안으로 저장')
    expect(text()).toContain('제목은 100자 이하로 입력해 주세요.')
    expect(text()).not.toContain('본문은 5,000자')
    expect(post).not.toHaveBeenCalled()
  })

  it('일부만 입력한 시각은 비워 둔 것으로 저장하지 않는다', async () => {
    await open('/admin/notices/new')
    await type('제목', '제목')
    await type('본문', '본문')
    const time = field('공개 시작 시각')
    Object.defineProperty(time, 'validity', { value: { badInput: true } })
    time.dispatchEvent(new Event('blur'))
    await press('초안으로 저장')
    expect(text()).toContain('날짜와 시각을 모두 입력해 주세요.')
    expect(post).not.toHaveBeenCalled()
  })

  it('저장하면 초안이 되고 수정 화면으로 옮긴다. 연달아 눌러도 한 번만 보낸다', async () => {
    const wait = deferred<ReturnType<typeof v>>()
    post.mockReturnValue(wait.promise)
    const { router } = await open('/admin/notices/new')
    await type('제목', '새 공지')
    await type('본문', '내용')
    await type('공개 시작 시각', '2026-12-28T09:00')
    const save = button('초안으로 저장')
    save.click()
    save.click()
    await flushPromises()
    expect(post).toHaveBeenCalledTimes(1)
    expect(post).toHaveBeenCalledWith({ title: '새 공지', body: '내용', pinned: false, publishStartsAt: '2026-12-28T09:00:00+09:00', publishEndsAt: null })
    wait.resolve(v({ title: '새 공지', body: '내용' }))
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/admin/notices/5')
    expect(text()).toContain('초안으로 저장했습니다. 공개하려면 게시해 주세요.')
  })

  it('등록 결과를 알 수 없으면 입력을 두고 목록 확인을 안내하며 다시 보내지 않는다', async () => {
    post.mockRejectedValue(new ApiError({ kind: 'network' }))
    await open('/admin/notices/new')
    await type('제목', '새 공지')
    await type('본문', '내용')
    await press('초안으로 저장')
    expect(text()).toContain('등록되었는지 확인할 수 없습니다. 목록을 확인해 주세요.')
    expect(field('제목').value).toBe('새 공지')
    expect(post).toHaveBeenCalledTimes(1)
  })
})

describe('공지 수정', () => {
  it('읽은 버전으로 저장하고, 바꾸지 않은 시각은 서버 원문을 보낸다', async () => {
    get.mockResolvedValue(v({ publishStartsAt: '2026-12-28T09:00:45+09:00' }))
    put.mockResolvedValue(v({ title: '고친 제목' }, '"2"'))
    await open()
    await type('제목', '고친 제목')
    await press('저장')
    expect(put).toHaveBeenCalledWith(5, { title: '고친 제목', body: '본문', pinned: false, publishStartsAt: '2026-12-28T09:00:45+09:00', publishEndsAt: null }, '"1"')
    expect(text()).toContain('저장했습니다.')
  })

  it.each([
    ['다른 관리자가 먼저 수정', httpError(409, 'CONCURRENT_MODIFICATION', '서버 문구: 충돌'), '서버 문구: 충돌'],
    ['결과를 알 수 없음', new ApiError({ kind: 'timeout' }), '저장되었는지 확인할 수 없습니다.'],
  ])('%s: 입력을 두고 최신 내용을 보여 주며, 다시 저장하면 새 버전으로 보낸다', async (_n, error, message) => {
    put.mockRejectedValueOnce(error)
    await open()
    await type('제목', '내 입력')
    get.mockResolvedValue(v({ title: '다른 관리자 제목' }, '"2"'))
    await press('저장')
    expect(text()).toContain(message)
    expect(text()).toContain('다른 관리자 제목')
    expect(field('제목').value).toBe('내 입력')
    expect(put).toHaveBeenCalledTimes(1)
    put.mockResolvedValue(v({ title: '내 입력' }, '"3"'))
    await press('저장')
    expect(put.mock.calls[1]![2]).toBe('"2"')
  })

  it('[최신 내용으로 바꾸기]를 눌러야만 입력을 바꾼다', async () => {
    put.mockRejectedValue(httpError(409, 'CONCURRENT_MODIFICATION', '충돌'))
    await open()
    await type('제목', '내 입력')
    get.mockResolvedValue(v({ title: '최신 제목' }, '"2"'))
    await press('저장')
    await press('최신 내용으로 바꾸기')
    expect(field('제목').value).toBe('최신 제목')
  })

  it('고정 한도를 넘으면 서버 문구를 보이고 입력을 유지한다', async () => {
    put.mockRejectedValue(httpError(409, 'NOTICE_PIN_LIMIT_EXCEEDED', '서버 문구: 고정 한도'))
    await open()
    await type('제목', '내 입력')
    await press('저장')
    expect(text()).toContain('서버 문구: 고정 한도')
    expect(field('제목').value).toBe('내 입력')
    expect(get).toHaveBeenCalledTimes(1)
  })

  it('없는 공지면 입력란을 보이지 않는다. 숫자가 아닌 주소는 서버에 묻지 않는다', async () => {
    get.mockRejectedValue(httpError(404, 'RESOURCE_NOT_FOUND', '없음'))
    await open()
    expect(text()).toContain('공지사항을 찾을 수 없습니다.')
    expect(document.querySelector('form')).toBeNull()
    get.mockClear()
    await open('/admin/notices/abc')
    expect(text()).toContain('공지사항을 찾을 수 없습니다.')
    expect(get).not.toHaveBeenCalled()
  })
})

describe('게시·삭제', () => {
  it('저장하지 않은 내용이 있으면 게시와 삭제를 막는다', async () => {
    await open()
    await type('제목', '바꿈')
    expect(button('게시').disabled).toBe(true)
    expect(button('삭제').disabled).toBe(true)
    expect(text()).toContain('변경 내용을 먼저 저장해 주세요.')
  })

  it('확인 뒤에만 게시하고 상태를 바꿔 보여 준다', async () => {
    publish.mockResolvedValue(v({ status: 'PUBLISHED' }, '"2"'))
    await open()
    await press('게시')
    expect(publish).not.toHaveBeenCalled()
    expect(dialog()!.textContent).toContain('모든 방문자에게 공개됩니다.')
    await press('게시', dialog()!)
    expect(publish).toHaveBeenCalledWith(5, true, '"1"')
    expect(text()).toContain('공지를 게시했습니다.')
    expect(button('게시 취소')).toBeTruthy()
  })

  it('게시가 충돌하면 다시 보내지 않고, 닫으면 현재 상태를 다시 읽는다', async () => {
    publish.mockRejectedValue(httpError(409, 'CONCURRENT_MODIFICATION', '서버 문구: 충돌'))
    await open()
    await press('게시')
    await press('게시', dialog()!)
    expect(dialog()!.textContent).toContain('서버 문구: 충돌')
    get.mockResolvedValue(v({ title: '최신 제목' }, '"2"'))
    await press('닫기', dialog()!.querySelector('footer') ?? dialog()!)
    expect(field('제목').value).toBe('최신 제목')
    expect(publish).toHaveBeenCalledTimes(1)
  })

  it('삭제하면 복구할 수 없다고 알리고, 성공하면 목록으로 간다', async () => {
    remove.mockResolvedValue()
    const { router } = await open()
    await press('삭제')
    expect(dialog()!.textContent).toContain('삭제한 공지는 복구할 수 없습니다.')
    await press('삭제', dialog()!)
    expect(remove).toHaveBeenCalledWith(5, '"1"')
    expect(router.currentRoute.value.path).toBe('/admin/notices')
    expect(text()).toContain('공지를 삭제했습니다.')
  })
})

describe('이탈 확인', () => {
  it('저장하지 않은 입력이 있으면 묻고, 거절하면 화면과 입력을 유지한다', async () => {
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const { router, auth } = await open()
    await type('제목', '바꿈')
    await router.push('/admin')
    expect(ask).toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.path).toBe('/admin/notices/5')
    expect(field('제목').value).toBe('바꿈')
    // 로그아웃 뒤에는 묻지 않는다.
    auth.endSession()
    await router.push('/login')
    expect(ask).toHaveBeenCalledTimes(1)
  })
})

describe('없는 공지', () => {
  it('제목을 공지 관리로 바꾸고 입력란 없이 목록 경로만 둔다', async () => {
    get.mockRejectedValue(httpError(404, 'RESOURCE_NOT_FOUND', '공지사항을 찾을 수 없습니다.'))
    await open()
    expect(pageTitle.value).toBe('공지 관리')
    expect(text()).toContain('공지사항을 찾을 수 없습니다.')
    expect(document.querySelector('form')).toBeNull()
    expect([...document.querySelectorAll('a')].find((a) => a.textContent === '목록으로')?.getAttribute('href')).toBe('/admin/notices')
  })

  it('서버 오류는 없는 공지로 보이지 않고 다시 시도할 수 있다', async () => {
    get.mockRejectedValue(httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'))
    await open()
    expect(pageTitle.value).toBeNull()
    expect(text()).toContain('공지를 불러오지 못했습니다.')
    expect(text()).not.toContain('공지사항을 찾을 수 없습니다.')
    // 이름 앞부분은 보이는 글자(다시 시도)와 같고, 무엇을 다시 불러오는지 덧붙인다(P7-11C2 R8).
    expect(button('다시 시도, 공지를 불러오지 못했습니다.').textContent?.trim()).toBe('다시 시도')
  })
})

describe('공개 기간 용어', () => {
  it('입력란과 게시 확인 창이 같은 용어를 쓴다', async () => {
    await open()
    expect(field('공개 시작 시각')).toBeTruthy()
    expect(field('공개 종료 시각')).toBeTruthy()
    await press('게시')
    expect(dialog()!.textContent).toContain('공개 기간제한 없음')
    expect(document.body.textContent).not.toContain('노출')
  })
})
