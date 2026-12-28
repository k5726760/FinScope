import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { nextTick } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/errors'
import type { ProfileRequest, ProfileResponse } from '@/api/types'
import { advanceEpoch } from '@/app/session'
import { useAuthStore } from '@/stores/auth'
import FinanceView from '../FinanceView.vue'

vi.mock('@/api/endpoints/profile', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/endpoints/profile')>()
  return { ...real, fetchProfile: vi.fn<typeof real.fetchProfile>(), saveProfile: vi.fn<typeof real.saveProfile>() }
})
import { fetchProfile, saveProfile, type ProfileResult } from '@/api/endpoints/profile'

const stub = { template: '<div />' }

function profile(over: Partial<ProfileResponse> = {}): ProfileResponse {
  return {
    currentBalance: 5_000_000,
    balanceAsOf: '2026-01-15',
    payCycle: 'MONTHLY',
    payAmount: 2_500_000,
    payday: 25,
    payAnchorDate: null,
    targetSavings: 300_000,
    monthlyIncome: 2_500_000,
    staleBalance: false,
    updatedAt: '2026-01-15T10:00:00+09:00',
    workDays: null,
    expectedMonthlyIncome: null,
    ...over,
  }
}

function ok(p: ProfileResponse, etag: string, status = 200): ProfileResult {
  return { profile: p, etag, status }
}

function httpError(status: number, code: string | null, message: string | null, extra: Partial<ConstructorParameters<typeof ApiError>[0]> = {}) {
  return new ApiError({ kind: 'http', status, code, serverMessage: message, ...extra })
}

const notFound = () => httpError(404, 'RESOURCE_NOT_FOUND', '등록된 재무 프로필이 없습니다.')

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

async function open() {
  setActivePinia(createPinia())
  const auth = useAuthStore()
  auth.token = 'a.b.c'
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/finance', component: FinanceView },
      { path: '/:p(.*)*', component: stub },
    ],
  })
  await router.push('/finance')
  await router.isReady()
  const App = { template: '<RouterView />' }
  const wrapper = mount(App, { global: { plugins: [router] }, attachTo: document.body })
  await flushPromises()
  return { wrapper, router, auth }
}

const sentBody = (i = 0) => vi.mocked(saveProfile).mock.calls[i]![0] as ProfileRequest
const sentEtag = (i = 0) => vi.mocked(saveProfile).mock.calls[i]![1]

async function fillCommon(w: VueWrapper) {
  await w.find('input[name="currentBalance"]').setValue('1234567')
  await w.find('input[name="balanceAsOf"]').setValue('2026-01-10')
}

async function submit(w: VueWrapper) {
  await w.find('form').trigger('submit')
  await flushPromises()
}

beforeEach(() => {
  vi.mocked(fetchProfile).mockReset()
  vi.mocked(saveProfile).mockReset()
})

afterEach(() => {
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

describe('내 재무정보: 조회', () => {
  it('404 RESOURCE_NOT_FOUND는 서버 오류가 아니라 최초 등록 폼', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('아직 등록된 재무정보가 없습니다.')
    expect(wrapper.text()).not.toContain('재무정보를 불러오지 못했습니다.')
    expect(wrapper.find('button[type="submit"]').text()).toBe('등록')
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('')
  })

  it('등록된 값은 서버 값 그대로(천 단위 쉼표) 보여 주고 계산하지 않는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const { wrapper } = await open()
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('5,000,000')
    expect((wrapper.find('input[name="payAmount"]').element as HTMLInputElement).value).toBe('2,500,000')
    expect((wrapper.find('select[name="payday"]').element as HTMLSelectElement).value).toBe('25')
    expect((wrapper.find('input[name="incomeKind"][value="REGULAR"]').element as HTMLInputElement).checked).toBe(true)
    expect((wrapper.find('input[name="regularCycle"][value="MONTHLY"]').element as HTMLInputElement).checked).toBe(true)
    expect(wrapper.find('button[type="submit"]').text()).toBe('저장')
    expect(wrapper.text()).not.toContain('아직 등록된')
  })

  it('조회 실패(네트워크)는 오류 + [다시 시도], 다시 시도가 성공하면 폼', async () => {
    vi.mocked(fetchProfile).mockRejectedValueOnce(new ApiError({ kind: 'network' })).mockResolvedValueOnce(ok(profile(), '"3"'))
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('재무정보를 불러오지 못했습니다.')
    expect(wrapper.text()).toContain('네트워크 연결을 확인한 뒤 다시 시도해 주세요.')
    expect(wrapper.find('form').exists()).toBe(false)
    await wrapper.findAll('button').find((b) => b.text() === '다시 시도')!.trigger('click')
    await flushPromises()
    expect(fetchProfile).toHaveBeenCalledTimes(2)
    expect(wrapper.find('form').exists()).toBe(true)
  })

  it('조회 500은 서버 문구와 오류 확인 번호', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', { traceId: 'trace-123' }))
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.')
    expect(wrapper.text()).toContain('오류 확인 번호: trace-123')
  })

  it('조회 429는 서버 대기 시간 동안 다시 시도를 막는다', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(httpError(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 120 }))
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('시도 횟수가 너무 많습니다.')
    expect(wrapper.findAll('button').find((b) => b.text() === '다시 시도')!.attributes('disabled')).toBeDefined()
  })

  it('잔액 기준일이 오래되었다는 서버 표시(staleBalance)일 때만 안내', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile({ staleBalance: true }), '"3"'))
    const { wrapper } = await open()
    expect(wrapper.text()).toContain('잔액 기준일이 35일 넘게 지났습니다.')
    await wrapper.find('input[name="balanceAsOf"]').setValue('2026-01-16')
    expect(wrapper.text()).not.toContain('잔액 기준일이 35일 넘게 지났습니다.')
  })
})

describe('내 재무정보: 소득 유형 6종과 조건부 입력', () => {
  beforeEach(() => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
  })

  it('1단계 3개(정기·비정기·소득 없음), 정기면 2단계 지급 주기 4개', async () => {
    const { wrapper } = await open()
    expect(wrapper.findAll('input[name="incomeKind"]').map((i) => (i.element as HTMLInputElement).value)).toEqual(['REGULAR', 'IRREGULAR', 'NONE'])
    expect(wrapper.find('input[name="regularCycle"]').exists()).toBe(false)
    await wrapper.find('input[name="incomeKind"][value="REGULAR"]').setValue(true)
    expect(wrapper.findAll('input[name="regularCycle"]').map((i) => (i.element as HTMLInputElement).value)).toEqual(['MONTHLY', 'BIWEEKLY', 'WEEKLY', 'DAILY'])
    const legends = wrapper.findAll('legend').map((l) => l.text())
    expect(legends).toEqual(['소득 유형', '지급 주기'])
  })

  it('유형별 입력란: 매월(월 소득·지급일), 2주·매주(회당 지급액·기준 지급일), 근무일(일당·근무 요일)', async () => {
    const { wrapper } = await open()
    await wrapper.find('input[name="incomeKind"][value="REGULAR"]').setValue(true)
    const has = (sel: string) => wrapper.find(sel).exists()
    const label = () => wrapper.find('[data-field="payAmount"] label').text()

    await wrapper.find('input[name="regularCycle"][value="MONTHLY"]').setValue(true)
    expect([has('select[name="payday"]'), has('input[name="payAnchorDate"]'), has('input[name="workDays"]')]).toEqual([true, false, false])
    expect(label()).toContain('월 소득')

    for (const c of ['BIWEEKLY', 'WEEKLY']) {
      await wrapper.find(`input[name="regularCycle"][value="${c}"]`).setValue(true)
      expect([has('select[name="payday"]'), has('input[name="payAnchorDate"]'), has('input[name="workDays"]')]).toEqual([false, true, false])
      expect(label()).toContain('회당 지급액')
    }

    await wrapper.find('input[name="regularCycle"][value="DAILY"]').setValue(true)
    expect([has('select[name="payday"]'), has('input[name="payAnchorDate"]'), wrapper.findAll('input[name="workDays"]').length]).toEqual([false, false, 7])
    expect(label()).toContain('일당')
  })

  it('비정기 소득: 지급일·지급액을 숨기고 예상 월 소득(선택)만, 소득 없음: 유형별 입력 없음', async () => {
    const { wrapper } = await open()
    await wrapper.find('input[name="incomeKind"][value="IRREGULAR"]').setValue(true)
    expect(wrapper.find('select[name="payday"]').exists()).toBe(false)
    expect(wrapper.find('input[name="payAmount"]').exists()).toBe(false)
    expect(wrapper.find('input[name="expectedMonthlyIncome"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('정해진 지급일 없이 소득이 발생하는 경우 선택합니다.')
    await wrapper.find('input[name="incomeKind"][value="NONE"]').setValue(true)
    expect(wrapper.find('input[name="expectedMonthlyIncome"]').exists()).toBe(false)
    expect(wrapper.find('input[name="payAmount"]').exists()).toBe(false)
  })

  it('유형을 바꾸면 이전 유형 값이 남지 않고 보낼 본문도 null·0', async () => {
    vi.mocked(saveProfile).mockResolvedValue(ok(profile({ payCycle: 'IRREGULAR', payAmount: 0, payday: null }), '"0"', 201))
    const { wrapper } = await open()
    await fillCommon(wrapper)
    await wrapper.find('input[name="incomeKind"][value="REGULAR"]').setValue(true)
    await wrapper.find('input[name="regularCycle"][value="MONTHLY"]').setValue(true)
    await wrapper.find('input[name="payAmount"]').setValue('2500000')
    await wrapper.find('select[name="payday"]').setValue('25')
    await wrapper.find('input[name="incomeKind"][value="IRREGULAR"]').setValue(true)
    await wrapper.find('input[name="incomeKind"][value="REGULAR"]').setValue(true)
    expect((wrapper.find('input[name="regularCycle"]:checked').exists())).toBe(false)
    await wrapper.find('input[name="regularCycle"][value="MONTHLY"]').setValue(true)
    expect((wrapper.find('input[name="payAmount"]').element as HTMLInputElement).value).toBe('')
    expect((wrapper.find('select[name="payday"]').element as HTMLSelectElement).value).toBe('')
    await wrapper.find('input[name="incomeKind"][value="IRREGULAR"]').setValue(true)
    await submit(wrapper)
    expect(sentBody()).toEqual({
      currentBalance: 1_234_567,
      balanceAsOf: '2026-01-10',
      payCycle: 'IRREGULAR',
      payAmount: 0,
      payday: null,
      payAnchorDate: null,
      targetSavings: null,
      workDays: null,
      expectedMonthlyIncome: null,
    })
  })

  it('근무일마다: 요일 체크를 월→일 순서로 보낸다', async () => {
    vi.mocked(saveProfile).mockResolvedValue(ok(profile({ payCycle: 'DAILY', payday: null, workDays: ['MON', 'SAT'] }), '"0"', 201))
    const { wrapper } = await open()
    await fillCommon(wrapper)
    await wrapper.find('input[name="incomeKind"][value="REGULAR"]').setValue(true)
    await wrapper.find('input[name="regularCycle"][value="DAILY"]').setValue(true)
    await wrapper.find('input[name="payAmount"]').setValue('100000')
    await wrapper.find('input[name="workDays"][value="SAT"]').setValue(true)
    await wrapper.find('input[name="workDays"][value="MON"]').setValue(true)
    await submit(wrapper)
    expect(sentBody()).toMatchObject({ payCycle: 'DAILY', payAmount: 100_000, workDays: ['MON', 'SAT'], payday: null })
  })

  it('예상 월 소득 0은 0으로, 비우면 null로 보낸다', async () => {
    vi.mocked(saveProfile).mockResolvedValue(ok(profile({ payCycle: 'IRREGULAR', payAmount: 0, payday: null, expectedMonthlyIncome: 0 }), '"0"', 201))
    const { wrapper } = await open()
    await fillCommon(wrapper)
    await wrapper.find('input[name="incomeKind"][value="IRREGULAR"]').setValue(true)
    await wrapper.find('input[name="expectedMonthlyIncome"]').setValue('0')
    await submit(wrapper)
    expect(sentBody().expectedMonthlyIncome).toBe(0)
  })
})

describe('내 재무정보: 금액 입력', () => {
  beforeEach(() => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
  })

  it('입력하면 천 단위 쉼표, 모바일 숫자 키패드', async () => {
    const { wrapper } = await open()
    const input = wrapper.find('input[name="currentBalance"]')
    await input.setValue('1234567')
    expect((input.element as HTMLInputElement).value).toBe('1,234,567')
    expect(input.attributes('inputmode')).toBe('numeric')
    expect(input.attributes('type')).toBe('text')
  })

  it('소수점·음수는 값을 바꾸지 않고 오류로 알린다(반올림 손실 없음)', async () => {
    const { wrapper } = await open()
    const input = wrapper.find('input[name="currentBalance"]')
    await input.setValue('1000')
    await input.setValue('1000.5')
    expect((input.element as HTMLInputElement).value).toBe('1,000')
    expect(wrapper.text()).toContain('현재 잔액은 숫자만 입력해 주세요.')
    expect(input.attributes('aria-invalid')).toBe('true')
    await input.setValue('1000000000000')
    expect((input.element as HTMLInputElement).value).toBe('1,000')
    expect(wrapper.text()).toContain('현재 잔액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.')
  })

  it('쉼표 바로 뒤에서 Backspace는 쉼표 앞 숫자를 지우고 커서를 유지한다', async () => {
    const { wrapper } = await open()
    const input = wrapper.find('input[name="currentBalance"]')
    await input.setValue('1234')
    const el = input.element as HTMLInputElement
    el.focus()
    el.setSelectionRange(2, 2) // "1,|234"
    await input.trigger('keydown', { key: 'Backspace' })
    expect(el.value).toBe('234')
    expect(el.selectionStart).toBe(0)
  })
})

describe('내 재무정보: 저장', () => {
  it('최초 등록: 입력 검사 실패는 요청하지 않고 첫 오류 입력란으로 포커스', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
    const { wrapper } = await open()
    await submit(wrapper)
    expect(saveProfile).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('현재 잔액을 입력해 주세요.')
    expect(wrapper.text()).toContain('소득 유형을 선택해 주세요.')
    expect(document.activeElement).toBe(wrapper.find('input[name="currentBalance"]').element)
    const err = wrapper.find('input[name="currentBalance"]').attributes('aria-describedby')!
    expect(document.getElementById(err)?.textContent).toBe('현재 잔액을 입력해 주세요.')
  })

  it('오류가 난 입력란은 값을 고치면 오류를 거두고, 고치지 않은 입력란의 오류는 남긴다', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
    const { wrapper } = await open()
    await submit(wrapper)
    expect(wrapper.text()).toContain('현재 잔액을 입력해 주세요.')
    await wrapper.find('input[name="currentBalance"]').setValue('5000000')
    expect(wrapper.text()).not.toContain('현재 잔액을 입력해 주세요.')
    expect(wrapper.find('input[name="currentBalance"]').attributes('aria-invalid')).toBeUndefined()
    expect(wrapper.text()).toContain('잔액 기준일을 입력해 주세요.')
    await wrapper.find('input[name="incomeKind"][value="NONE"]').setValue(true)
    expect(wrapper.text()).not.toContain('소득 유형을 선택해 주세요.')
  })

  it('최초 등록 201: If-Match 없이 보내고 서버 응답으로 다시 채운 뒤 수정 모드', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
    vi.mocked(saveProfile).mockResolvedValue(ok(profile({ currentBalance: 1_234_567, balanceAsOf: '2026-01-10', payCycle: 'NONE', payAmount: 0, payday: null, targetSavings: 0 }), '"0"', 201))
    const { wrapper } = await open()
    await fillCommon(wrapper)
    await wrapper.find('input[name="incomeKind"][value="NONE"]').setValue(true)
    await submit(wrapper)
    expect(sentEtag()).toBeNull()
    expect(sentBody()).toMatchObject({ payCycle: 'NONE', payAmount: 0, currentBalance: 1_234_567 })
    expect(wrapper.text()).toContain('재무정보를 등록했습니다.')
    expect(wrapper.find('button[type="submit"]').text()).toBe('저장')
    expect((wrapper.find('input[name="targetSavings"]').element as HTMLInputElement).value).toBe('0')
    expect(wrapper.text()).not.toContain('아직 등록된')
  })

  it('수정 200: 서버 ETag 원문을 그대로 If-Match로, 다음 저장은 새 ETag', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile)
      .mockResolvedValueOnce(ok(profile({ currentBalance: 4_000_000 }), '"4"'))
      .mockResolvedValueOnce(ok(profile({ currentBalance: 3_000_000 }), '"5"'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(sentEtag(0)).toBe('"3"')
    expect(wrapper.text()).toContain('재무정보를 저장했습니다.')
    await wrapper.find('input[name="currentBalance"]').setValue('3000000')
    await submit(wrapper)
    expect(sentEtag(1)).toBe('"4"')
  })

  it('바뀐 값이 없으면 요청하지 않는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const { wrapper } = await open()
    await submit(wrapper)
    expect(saveProfile).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('변경된 내용이 없습니다.')
  })

  it('저장 중에는 중복 제출을 막고(요청 1회), 입력을 잠근다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const d = deferred<ProfileResult>()
    vi.mocked(saveProfile).mockReturnValue(d.promise)
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await wrapper.find('form').trigger('submit')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(saveProfile).toHaveBeenCalledTimes(1)
    const btn = wrapper.find('button[type="submit"]')
    expect(btn.attributes('disabled')).toBeDefined()
    expect(btn.attributes('aria-busy')).toBe('true')
    expect(btn.text()).toBe('저장 중…')
    expect(wrapper.find('fieldset.finance__body').attributes('disabled')).toBeDefined()
    d.resolve(ok(profile({ currentBalance: 4_000_000 }), '"4"'))
    await flushPromises()
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeUndefined()
  })

  it('서버 400 필드 오류는 해당 입력란 아래, 입력란에 붙일 수 없는 오류는 폼 오류와 확인 번호', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile)
      .mockRejectedValueOnce(
        httpError(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', {
          fieldErrors: [{ field: 'payday', reason: 'required for payCycle', message: '지급 주기가 매월 지급이면 지급일을 입력해 주세요.' }],
        }),
      )
      .mockRejectedValueOnce(
        httpError(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', { traceId: 't-9', fieldErrors: [{ field: 'If-Match', reason: 'required header is missing', message: null }] }),
      )
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(wrapper.find('[data-field="payday"]').text()).toContain('지급 주기가 매월 지급이면 지급일을 입력해 주세요.')
    expect(wrapper.find('select[name="payday"]').attributes('aria-invalid')).toBe('true')
    expect(document.activeElement).toBe(wrapper.find('select[name="payday"]').element)
    await submit(wrapper)
    expect(wrapper.find('.finance__form-error').text()).toContain('입력값이 올바르지 않습니다.')
    expect(wrapper.find('.finance__form-error').text()).toContain('오류 확인 번호: t-9')
  })

  it('저장 네트워크 오류: 입력값을 유지하고 성공으로 표시하지 않는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValue(new ApiError({ kind: 'timeout' }))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(wrapper.text()).toContain('네트워크 연결을 확인한 뒤 다시 시도해 주세요.')
    expect(wrapper.text()).not.toContain('재무정보를 저장했습니다.')
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('4,000,000')
  })

  it('503 RESOURCE_BUSY는 Retry-After 동안 저장 버튼을 막는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValue(
      httpError(503, 'RESOURCE_BUSY', '다른 작업이 진행 중이라 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 5 }),
    )
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(wrapper.text()).toContain('다른 작업이 진행 중이라 요청을 처리하지 못했습니다.')
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeDefined()
  })

  it('503 SERVICE_MAINTENANCE는 서버 문구와 점검 안내 링크', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValue(httpError(503, 'SERVICE_MAINTENANCE', '서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요.'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(wrapper.text()).toContain('서비스 점검 중입니다.')
    expect(wrapper.find('a[href="/maintenance"]').exists()).toBe(true)
  })

  it('401·미인증 403은 화면에서 따로 표시하지 않는다(공통 계층이 처리)', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValueOnce(httpError(401, 'UNAUTHORIZED', '로그인이 필요합니다.')).mockRejectedValueOnce(httpError(403, 'EMAIL_NOT_VERIFIED', 'x'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    await submit(wrapper)
    expect(wrapper.find('.finance__form-error').exists()).toBe(false)
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
  })
})

describe('내 재무정보: 409 충돌', () => {
  it('덮어쓰지 않고 입력값 유지 → [최신 내용 불러오기] → 확인 후에만 최신 값과 새 ETag로 바꾼다', async () => {
    vi.mocked(fetchProfile)
      .mockResolvedValueOnce(ok(profile(), '"3"'))
      .mockResolvedValueOnce(ok(profile({ currentBalance: 5_100_000 }), '"4"'))
    vi.mocked(saveProfile).mockRejectedValueOnce(httpError(409, 'CONCURRENT_MODIFICATION', '최신 데이터와 일치하지 않아 수정할 수 없습니다.'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    const banner = wrapper.find('.finance__conflict')
    expect(banner.attributes('role')).toBe('alert')
    // 2026-12-22 승인 가독성 보완: 같은 원문을 주요(상황)·보조(행동) 문장으로 나눠 확인한다.
    expect(banner.find('.finance__conflict-title').text()).toBe('다른 곳에서 먼저 변경되었습니다.')
    expect(banner.find('.finance__conflict-guide').text()).toBe('최신 내용을 불러온 뒤 다시 수정해 주세요.')
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('4,000,000')
    // 충돌 상태에서는 같은 ETag로 다시 보내지 않는다.
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeDefined()
    await submit(wrapper)
    expect(saveProfile).toHaveBeenCalledTimes(1)

    await banner.findAll('button').find((b) => b.text() === '최신 내용 불러오기')!.trigger('click')
    expect(wrapper.text()).toContain('지금 입력한 내용은 저장되지 않고 최신 내용으로 바뀝니다.')
    expect(fetchProfile).toHaveBeenCalledTimes(1)
    await wrapper.findAll('.finance__conflict button').find((b) => b.text() === '취소')!.trigger('click')
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('4,000,000')

    await wrapper.findAll('.finance__conflict button').find((b) => b.text() === '최신 내용 불러오기')!.trigger('click')
    await wrapper.findAll('.finance__conflict button').find((b) => b.text() === '최신 내용으로 바꾸기')!.trigger('click')
    await flushPromises()
    expect(fetchProfile).toHaveBeenCalledTimes(2)
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('5,100,000')
    expect(wrapper.find('.finance__conflict').exists()).toBe(false)
    expect(wrapper.text()).toContain('최신 내용을 불러왔습니다.')

    vi.mocked(saveProfile).mockResolvedValueOnce(ok(profile({ currentBalance: 4_000_000 }), '"5"'))
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(sentEtag(1)).toBe('"4"')
  })

  it('최신 내용 조회가 실패하면 입력값을 그대로 두고 실패를 알린다', async () => {
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile(), '"3"')).mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    vi.mocked(saveProfile).mockRejectedValueOnce(httpError(409, 'CONCURRENT_MODIFICATION', 'x'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    await wrapper.findAll('.finance__conflict button').find((b) => b.text() === '최신 내용 불러오기')!.trigger('click')
    await wrapper.findAll('.finance__conflict button').find((b) => b.text() === '최신 내용으로 바꾸기')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('최신 내용을 불러오지 못했습니다.')
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('4,000,000')
  })
})

describe('내 재무정보: 계정 격리·늦은 응답·이탈', () => {
  it('세션 세대가 바뀌면 이전 계정의 입력·ETag를 비우고, 늦게 온 이전 조회 결과는 버린다', async () => {
    const d = deferred<ProfileResult>()
    vi.mocked(fetchProfile).mockReturnValueOnce(d.promise)
    const { wrapper } = await open()
    advanceEpoch()
    d.resolve(ok(profile({ currentBalance: 7_777_777 }), '"9"'))
    await flushPromises()
    expect(wrapper.text()).not.toContain('7,777,777')
    expect(wrapper.find('form').exists()).toBe(false)
  })

  it('불러온 뒤 세션이 끝나면 폼 내용이 화면에서 사라진다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const { wrapper } = await open()
    expect(wrapper.find('form').exists()).toBe(true)
    advanceEpoch()
    await flushPromises()
    expect(wrapper.find('form').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('5,000,000')
  })

  it('늦게 온 이전 저장 응답은 버린다(세대 변경 뒤)', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const d = deferred<ProfileResult>()
    vi.mocked(saveProfile).mockReturnValue(d.promise)
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await wrapper.find('form').trigger('submit')
    advanceEpoch()
    d.resolve(ok(profile({ currentBalance: 4_000_000 }), '"4"'))
    await flushPromises()
    expect(wrapper.text()).not.toContain('재무정보를 저장했습니다.')
  })

  it('저장하지 않은 변경이 있으면 이동 전에 확인하고, 취소하면 머문다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const { wrapper, router } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await router.push('/home')
    expect(confirmSpy).toHaveBeenCalledWith('저장하지 않은 변경 내용이 있습니다. 이 화면을 나가시겠습니까?')
    expect(router.currentRoute.value.path).toBe('/finance')
    confirmSpy.mockReturnValue(true)
    await router.push('/home')
    expect(router.currentRoute.value.path).toBe('/home')
  })

  it('변경이 없거나 로그아웃 이동이면 묻지 않는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const { wrapper, router, auth } = await open()
    await router.push('/home')
    expect(confirmSpy).not.toHaveBeenCalled()
    await router.push('/finance')
    await flushPromises()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    auth.endSession()
    await router.push('/login')
    expect(confirmSpy).not.toHaveBeenCalled()
    expect(router.currentRoute.value.path).toBe('/login')
  })
})

// ── 2026-12-22 사용자 승인 F1~F7 보완(디자인 종합 검토) ──

const findButton = (w: VueWrapper, text: string) => w.findAll('button').find((b) => b.text() === text)!

describe('내 재무정보 F5: 입력 오류 해제 순서', () => {
  it('값 변경과 제출이 같은 처리 구간에 있어도 제출 검사 오류를 바로 지우지 않는다(재현)', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const { wrapper } = await open()
    const date = wrapper.find('input[name="balanceAsOf"]').element as HTMLInputElement
    // 같은 작업 안에서 미래 날짜로 바꾸고 곧바로 제출한다(렌더 사이에 끼는 처리 없음).
    date.value = '2999-01-01'
    date.dispatchEvent(new Event('input'))
    wrapper.find('form').element.dispatchEvent(new Event('submit'))
    await flushPromises()
    expect(saveProfile).not.toHaveBeenCalled()
    expect(wrapper.find('[data-field="balanceAsOf"]').text()).toContain('잔액 기준일은 오늘(한국 시간) 또는 그 이전 날짜로 입력해 주세요.')
    expect(date.getAttribute('aria-invalid')).toBe('true')
  })

  it('금액을 바꾸고 같은 처리 구간에 제출해도 다른 입력란의 검사 오류가 남는다', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
    const { wrapper } = await open()
    const money = wrapper.find('input[name="currentBalance"]').element as HTMLInputElement
    money.value = '1000'
    money.dispatchEvent(new Event('input'))
    wrapper.find('form').element.dispatchEvent(new Event('submit'))
    await flushPromises()
    expect(wrapper.text()).not.toContain('현재 잔액을 입력해 주세요.')
    expect(wrapper.text()).toContain('잔액 기준일을 입력해 주세요.')
    expect(wrapper.text()).toContain('소득 유형을 선택해 주세요.')
  })

  it('지급일·기준 지급일·근무 요일·예상 월 소득도 그 입력란을 고칠 때만 오류를 거둔다', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
    const { wrapper } = await open()
    await wrapper.find('input[name="incomeKind"][value="REGULAR"]').setValue(true)
    await wrapper.find('input[name="regularCycle"][value="MONTHLY"]').setValue(true)
    await submit(wrapper)
    expect(wrapper.text()).toContain('지급일을 선택해 주세요.')
    expect(wrapper.text()).toContain('월 소득을 입력해 주세요.')
    await wrapper.find('select[name="payday"]').setValue('10')
    expect(wrapper.text()).not.toContain('지급일을 선택해 주세요.')
    expect(wrapper.text()).toContain('월 소득을 입력해 주세요.')
    expect(wrapper.text()).toContain('현재 잔액을 입력해 주세요.')

    await wrapper.find('input[name="regularCycle"][value="WEEKLY"]').setValue(true)
    await submit(wrapper)
    expect(wrapper.text()).toContain('기준 지급일을 입력해 주세요.')
    await wrapper.find('input[name="payAnchorDate"]').setValue('2026-01-02')
    expect(wrapper.text()).not.toContain('기준 지급일을 입력해 주세요.')

    await wrapper.find('input[name="regularCycle"][value="DAILY"]').setValue(true)
    await submit(wrapper)
    expect(wrapper.text()).toContain('근무 요일을 하나 이상 선택해 주세요.')
    await wrapper.find('input[name="workDays"][value="MON"]').setValue(true)
    expect(wrapper.text()).not.toContain('근무 요일을 하나 이상 선택해 주세요.')
    expect(wrapper.text()).toContain('현재 잔액을 입력해 주세요.')
  })

  it('소득 유형을 바꾸면 값이 바뀐 유형별 입력란의 오류만 거두고 공통 입력란 오류는 남긴다', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
    const { wrapper } = await open()
    await wrapper.find('input[name="incomeKind"][value="REGULAR"]').setValue(true)
    await wrapper.find('input[name="regularCycle"][value="MONTHLY"]').setValue(true)
    await submit(wrapper)
    expect(wrapper.text()).toContain('월 소득을 입력해 주세요.')
    await wrapper.find('input[name="incomeKind"][value="NONE"]').setValue(true)
    expect(wrapper.text()).not.toContain('월 소득을 입력해 주세요.')
    expect(wrapper.text()).not.toContain('지급일을 선택해 주세요.')
    expect(wrapper.text()).toContain('현재 잔액을 입력해 주세요.')
    expect(wrapper.text()).toContain('잔액 기준일을 입력해 주세요.')
  })

  it('서버 필드 오류는 다른 입력란을 고쳐도 남고, 그 입력란을 고치면 거둔다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValueOnce(
      httpError(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', {
        fieldErrors: [{ field: 'currentBalance', reason: 'x', message: '현재 잔액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.' }],
      }),
    )
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(wrapper.text()).toContain('현재 잔액은 0원 이상')
    await wrapper.find('input[name="targetSavings"]').setValue('100')
    expect(wrapper.text()).toContain('현재 잔액은 0원 이상')
    await wrapper.find('input[name="currentBalance"]').setValue('4000001')
    expect(wrapper.text()).not.toContain('현재 잔액은 0원 이상')
  })

  it('입력란에서 거부한 금액 오류는 값이 그대로라 남는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const { wrapper } = await open()
    await wrapper.find('input[name="targetSavings"]').setValue('12.5')
    expect(wrapper.text()).toContain('목표 저축액은 숫자만 입력해 주세요.')
    await flushPromises()
    expect(wrapper.text()).toContain('목표 저축액은 숫자만 입력해 주세요.')
  })

  it('최신 내용을 불러오면 오류를 비우고, 불러온 값 자체로는 오류가 생기거나 남지 않는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile(), '"3"')).mockResolvedValueOnce(ok(profile({ currentBalance: 5_100_000 }), '"4"'))
    vi.mocked(saveProfile).mockRejectedValueOnce(httpError(409, 'CONCURRENT_MODIFICATION', 'x'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    await findButton(wrapper, '최신 내용 불러오기').trigger('click')
    await findButton(wrapper, '최신 내용으로 바꾸기').trigger('click')
    await flushPromises()
    expect(wrapper.findAll('[aria-invalid="true"]')).toHaveLength(0)
    expect(wrapper.findAll('.field__error, .money-field__error')).toHaveLength(0)
  })
})

describe('내 재무정보 F1: 저장 후 포커스', () => {
  // 실제 브라우저는 저장 중 버튼·입력 묶음이 비활성이 되면 포커스를 문서(body)로 놓는다. jsdom은 이 동작이 없고
  // 비활성 요소의 blur()도 무시하므로, 이벤트를 동기로 보낸 직후(다시 그려 비활성이 되기 전) blur로 재현한다.
  async function pressSave(w: VueWrapper) {
    const btn = w.find('button[type="submit"]').element as HTMLButtonElement
    btn.focus()
    w.find('form').element.dispatchEvent(new Event('submit'))
    btn.blur()
    await nextTick()
  }

  async function pressButton(w: VueWrapper, text: string) {
    const btn = findButton(w, text).element as HTMLButtonElement
    btn.focus()
    btn.click()
    btn.blur()
    await nextTick()
  }

  it('성공하면 포커스를 저장 버튼으로 되돌린다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const d = deferred<ProfileResult>()
    vi.mocked(saveProfile).mockReturnValue(d.promise)
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await pressSave(wrapper)
    expect(document.activeElement).toBe(document.body)
    d.resolve(ok(profile({ currentBalance: 4_000_000 }), '"4"'))
    await flushPromises()
    expect(document.activeElement).toBe(wrapper.find('button[type="submit"]').element)
    expect(wrapper.find('.finance__success').text()).toBe('재무정보를 저장했습니다.')
  })

  it('요청 중 사용자가 다른 요소로 옮겼으면 포커스를 빼앗지 않는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const d = deferred<ProfileResult>()
    vi.mocked(saveProfile).mockReturnValue(d.promise)
    const { wrapper } = await open()
    const outside = document.createElement('button')
    document.body.appendChild(outside)
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await pressSave(wrapper)
    outside.focus()
    d.resolve(ok(profile({ currentBalance: 4_000_000 }), '"4"'))
    await flushPromises()
    expect(document.activeElement).toBe(outside)
  })

  it('저장을 시작할 때 포커스가 폼 밖이었으면 옮기지 않는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockResolvedValue(ok(profile({ currentBalance: 4_000_000 }), '"4"'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    ;(document.activeElement as HTMLElement | null)?.blur()
    await submit(wrapper)
    expect(document.activeElement).toBe(document.body)
  })

  it('실패(네트워크·500)면 다시 누를 수 있는 저장 버튼으로 되돌린다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValueOnce(new ApiError({ kind: 'network' })).mockRejectedValueOnce(httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.', { traceId: 't-1' }))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await pressSave(wrapper)
    await flushPromises()
    expect(document.activeElement).toBe(wrapper.find('button[type="submit"]').element)
    await pressSave(wrapper)
    await flushPromises()
    expect(wrapper.find('.finance__form-error').text()).toContain('오류 확인 번호: t-1')
    expect(document.activeElement).toBe(wrapper.find('button[type="submit"]').element)
  })

  it('저장 버튼이 비활성(429·503 대기)이면 대기 안내 영역으로 옮긴다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValue(httpError(429, 'TOO_MANY_REQUESTS', '시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.', { retryAfterSeconds: 120 }))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await pressSave(wrapper)
    await flushPromises()
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeDefined()
    expect(document.activeElement).toBe(wrapper.find('.finance__feedback').element)
    expect(wrapper.find('.finance__feedback').attributes('tabindex')).toBe('-1')
  })

  it('409 충돌이면 [최신 내용 불러오기]로, 최신 내용으로 바꾼 뒤에는 첫 입력란으로 옮긴다', async () => {
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile(), '"3"'))
    const reload = deferred<ProfileResult>()
    vi.mocked(fetchProfile).mockReturnValueOnce(reload.promise)
    vi.mocked(saveProfile).mockRejectedValueOnce(httpError(409, 'CONCURRENT_MODIFICATION', 'x'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await pressSave(wrapper)
    await flushPromises()
    expect(document.activeElement).toBe(findButton(wrapper, '최신 내용 불러오기').element)
    await findButton(wrapper, '최신 내용 불러오기').trigger('click')
    await pressButton(wrapper, '최신 내용으로 바꾸기')
    reload.resolve(ok(profile({ currentBalance: 5_100_000 }), '"4"'))
    await flushPromises()
    expect(document.activeElement).toBe(wrapper.find('input[name="currentBalance"]').element)
    expect(wrapper.find('.finance__notice').text()).toContain('최신 내용을 불러왔습니다.')
  })

  it('최신 내용 조회가 실패하면 [최신 내용으로 바꾸기]로 되돌린다', async () => {
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile(), '"3"')).mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    vi.mocked(saveProfile).mockRejectedValueOnce(httpError(409, 'CONCURRENT_MODIFICATION', 'x'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await pressSave(wrapper)
    await flushPromises()
    await findButton(wrapper, '최신 내용 불러오기').trigger('click')
    await pressButton(wrapper, '최신 내용으로 바꾸기')
    await flushPromises()
    expect(document.activeElement).toBe(findButton(wrapper, '최신 내용으로 바꾸기').element)
  })
})

describe('내 재무정보 F2: 최초 등록 동시 요청', () => {
  const ifMatchMissing = () =>
    httpError(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', { traceId: 't-r', fieldErrors: [{ field: 'If-Match', reason: 'required header is missing', message: null }] })

  async function fillCreate(w: VueWrapper) {
    await fillCommon(w)
    await w.find('input[name="incomeKind"][value="NONE"]').setValue(true)
  }

  it('최초 등록의 400 If-Match 누락은 409와 같은 흐름: 입력 유지 → 사용자 확인 → 조회 → 서버 값과 ETag', async () => {
    vi.mocked(fetchProfile)
      .mockRejectedValueOnce(notFound())
      .mockResolvedValueOnce(ok(profile({ currentBalance: 800_000, payCycle: 'NONE', payAmount: 0, payday: null, targetSavings: 0 }), '"0"'))
    vi.mocked(saveProfile).mockRejectedValueOnce(ifMatchMissing())
    const { wrapper } = await open()
    await fillCreate(wrapper)
    await submit(wrapper)
    expect(sentEtag(0)).toBeNull()
    expect(saveProfile).toHaveBeenCalledTimes(1)
    expect(fetchProfile).toHaveBeenCalledTimes(1)
    expect(wrapper.find('.finance__conflict').text()).toContain('다른 곳에서 먼저 변경되었습니다.')
    expect(wrapper.find('.finance__form-error').exists()).toBe(false)
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('1,234,567')
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeDefined()
    await submit(wrapper)
    expect(saveProfile).toHaveBeenCalledTimes(1)

    await findButton(wrapper, '최신 내용 불러오기').trigger('click')
    await findButton(wrapper, '최신 내용으로 바꾸기').trigger('click')
    await flushPromises()
    expect(fetchProfile).toHaveBeenCalledTimes(2)
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('800,000')
    expect(wrapper.find('button[type="submit"]').text()).toBe('저장')

    vi.mocked(saveProfile).mockResolvedValueOnce(ok(profile({ currentBalance: 900_000, payCycle: 'NONE', payAmount: 0, payday: null, targetSavings: 0 }), '"1"'))
    await wrapper.find('input[name="currentBalance"]').setValue('900000')
    await submit(wrapper)
    expect(sentEtag(1)).toBe('"0"')
  })

  it('취소하면 입력값을 그대로 두고 조회하지 않는다', async () => {
    vi.mocked(fetchProfile).mockRejectedValueOnce(notFound())
    vi.mocked(saveProfile).mockRejectedValueOnce(ifMatchMissing())
    const { wrapper } = await open()
    await fillCreate(wrapper)
    await submit(wrapper)
    await findButton(wrapper, '최신 내용 불러오기').trigger('click')
    await findButton(wrapper, '취소').trigger('click')
    await flushPromises()
    expect(fetchProfile).toHaveBeenCalledTimes(1)
    expect((wrapper.find('input[name="currentBalance"]').element as HTMLInputElement).value).toBe('1,234,567')
    expect(wrapper.find('button[type="submit"]').text()).toBe('등록')
  })

  it('최초 등록이라도 다른 400(필드 오류, If-Match와 다른 필드가 섞임, errors 없음)은 충돌로 보지 않는다', async () => {
    vi.mocked(fetchProfile).mockRejectedValue(notFound())
    vi.mocked(saveProfile)
      .mockRejectedValueOnce(httpError(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', { fieldErrors: [{ field: 'currentBalance', reason: 'x', message: '현재 잔액 오류' }] }))
      .mockRejectedValueOnce(
        httpError(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', {
          fieldErrors: [
            { field: 'If-Match', reason: 'required header is missing', message: null },
            { field: 'currentBalance', reason: 'x', message: '현재 잔액 오류' },
          ],
        }),
      )
      .mockRejectedValueOnce(httpError(400, 'INVALID_REQUEST', '요청 본문을 읽을 수 없습니다.'))
    const { wrapper } = await open()
    await fillCreate(wrapper)
    for (let i = 0; i < 3; i++) {
      await submit(wrapper)
      expect(wrapper.find('.finance__conflict').exists()).toBe(false)
    }
    expect(saveProfile).toHaveBeenCalledTimes(3)
  })
})

describe('내 재무정보 F3: 등록·저장 결과 위치', () => {
  it('서버 성공 응답 뒤에만, 저장 버튼 다음(같은 줄)에 role=status로 보여 준다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    const d = deferred<ProfileResult>()
    vi.mocked(saveProfile).mockReturnValue(d.promise)
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(wrapper.find('.finance__success').exists()).toBe(false)
    d.resolve(ok(profile({ currentBalance: 4_000_000 }), '"4"'))
    await flushPromises()
    const row = wrapper.find('.finance__actions-row')
    const kids = row.element.children
    expect(kids[0]).toBe(wrapper.find('button[type="submit"]').element)
    expect(kids[1]?.classList.contains('finance__success')).toBe(true)
    expect(row.find('.finance__success').attributes('role')).toBe('status')
    expect(wrapper.find('.finance__feedback .finance__success').exists()).toBe(false)
  })

  it('실패하면 성공 안내를 보이지 않는다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValue(httpError(500, 'INTERNAL_ERROR', '서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    expect(wrapper.find('.finance__success').exists()).toBe(false)
    expect(wrapper.find('.finance__form-error').exists()).toBe(true)
  })
})

describe('내 재무정보 F7: 선택 항목 라벨', () => {
  it('예상 월 소득·목표 저축액 라벨에 (선택), 중복된 "선택 사항" 안내는 없다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile({ payCycle: 'IRREGULAR', payAmount: 0, payday: null, expectedMonthlyIncome: null }), '"3"'))
    const { wrapper } = await open()
    const expected = wrapper.find('[data-field="expectedMonthlyIncome"]')
    const target = wrapper.find('[data-field="targetSavings"]')
    expect(expected.find('label').text()).toContain('예상 월 소득 (선택)')
    expect(target.find('label').text()).toContain('목표 저축액 (선택)')
    expect(expected.text()).toContain('잔액 전망에는 반영되지 않고 일일 예산 안내에만 쓰입니다.')
    expect(wrapper.text()).not.toContain('선택 사항')
    expect(target.find('.money-field__help').exists()).toBe(false)
    expect(target.find('input').attributes('aria-describedby')).toBeUndefined()
    expect(wrapper.find('[data-field="currentBalance"] label').text()).not.toContain('(선택)')
  })

  it('오류 문구는 (선택) 없이 입력란 이름을 쓴다', async () => {
    vi.mocked(fetchProfile).mockResolvedValue(ok(profile({ payCycle: 'IRREGULAR', payAmount: 0, payday: null, expectedMonthlyIncome: null }), '"3"'))
    const { wrapper } = await open()
    await wrapper.find('input[name="expectedMonthlyIncome"]').setValue('-1')
    expect(wrapper.text()).toContain('예상 월 소득은 숫자만 입력해 주세요.')
    expect(wrapper.text()).not.toContain('(선택)은')
  })
})

// ── 2026-12-22 사용자 승인 추가 보완: 충돌 확인 단계 포커스 ──

describe('내 재무정보: 충돌 확인 단계 포커스', () => {
  // 실제 브라우저는 누른 버튼이 다른 버튼으로 바뀌면 포커스를 문서(body)로 놓는다. jsdom은 이 동작이 없어
  // 키보드로 누른 것처럼 포커스 → click → (다시 그리기 전) blur로 재현한다.
  async function press(w: VueWrapper, selector: string) {
    const el = w.find(selector).element as HTMLButtonElement
    el.focus()
    el.click()
    el.blur()
    await flushPromises()
  }

  async function savePressed(w: VueWrapper) {
    const btn = w.find('button[type="submit"]').element as HTMLButtonElement
    btn.focus()
    w.find('form').element.dispatchEvent(new Event('submit'))
    btn.blur()
    await flushPromises()
  }

  const value = (w: VueWrapper, name: string) => (w.find(`input[name="${name}"]`).element as HTMLInputElement).value

  async function editConflict() {
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValueOnce(httpError(409, 'CONCURRENT_MODIFICATION', 'x'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await savePressed(wrapper)
    return wrapper
  }

  it('409: [최신 내용 불러오기] → 확인 단계는 [취소]에 포커스, 확인 문구를 두 버튼이 함께 읽고, 요청은 없다', async () => {
    const wrapper = await editConflict()
    expect(document.activeElement).toBe(wrapper.find('.finance__conflict-reload').element)
    await press(wrapper, '.finance__conflict-reload')
    const no = wrapper.find('.finance__conflict-no')
    expect(document.activeElement).toBe(no.element)
    expect(no.text()).toBe('취소')
    const detail = wrapper.find('.finance__conflict-detail')
    expect(detail.text()).toBe('지금 입력한 내용은 저장되지 않고 최신 내용으로 바뀝니다.')
    expect(no.attributes('aria-describedby')).toBe(detail.attributes('id'))
    expect(wrapper.find('.finance__conflict-yes').attributes('aria-describedby')).toBe(detail.attributes('id'))
    expect(fetchProfile).toHaveBeenCalledTimes(1)
    expect(saveProfile).toHaveBeenCalledTimes(1)
    expect(value(wrapper, 'currentBalance')).toBe('4,000,000')
  })

  it('F2 최초 등록 충돌도 같은 순서로 포커스가 이어진다', async () => {
    vi.mocked(fetchProfile).mockRejectedValueOnce(notFound())
    vi.mocked(saveProfile).mockRejectedValueOnce(
      httpError(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', { fieldErrors: [{ field: 'If-Match', reason: 'required header is missing', message: null }] }),
    )
    const { wrapper } = await open()
    await fillCommon(wrapper)
    await wrapper.find('input[name="incomeKind"][value="NONE"]').setValue(true)
    await savePressed(wrapper)
    expect(document.activeElement).toBe(wrapper.find('.finance__conflict-reload').element)
    await press(wrapper, '.finance__conflict-reload')
    expect(document.activeElement).toBe(wrapper.find('.finance__conflict-no').element)
    await press(wrapper, '.finance__conflict-no')
    expect(document.activeElement).toBe(wrapper.find('.finance__conflict-reload').element)
    expect(fetchProfile).toHaveBeenCalledTimes(1)
    expect(saveProfile).toHaveBeenCalledTimes(1)
    expect(value(wrapper, 'currentBalance')).toBe('1,234,567')
    expect(wrapper.find('button[type="submit"]').text()).toBe('등록')
  })

  it('[취소]: [최신 내용 불러오기]로 포커스를 되돌리고 입력값을 유지하며 요청하지 않는다(여러 번 반복해도 같다)', async () => {
    const wrapper = await editConflict()
    for (let i = 0; i < 2; i++) {
      await press(wrapper, '.finance__conflict-reload')
      await press(wrapper, '.finance__conflict-no')
      expect(document.activeElement).toBe(wrapper.find('.finance__conflict-reload').element)
      expect(wrapper.find('.finance__conflict-detail').exists()).toBe(false)
    }
    expect(fetchProfile).toHaveBeenCalledTimes(1)
    expect(saveProfile).toHaveBeenCalledTimes(1)
    expect(value(wrapper, 'currentBalance')).toBe('4,000,000')
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeDefined()
  })

  it('[최신 내용으로 바꾸기] → 조회 1회 → 성공하면 서버 값과 첫 입력란 포커스', async () => {
    const wrapper = await editConflict()
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile({ currentBalance: 5_100_000 }), '"4"'))
    await press(wrapper, '.finance__conflict-reload')
    await press(wrapper, '.finance__conflict-yes')
    expect(fetchProfile).toHaveBeenCalledTimes(2)
    expect(saveProfile).toHaveBeenCalledTimes(1)
    expect(value(wrapper, 'currentBalance')).toBe('5,100,000')
    expect(document.activeElement).toBe(wrapper.find('input[name="currentBalance"]').element)
    expect(wrapper.find('.finance__conflict').exists()).toBe(false)
  })

  it('조회 중에는 두 버튼이 비활성이고, 실패하면 입력값을 유지한 채 실패 안내와 다시 시도할 [최신 내용으로 바꾸기]로 포커스', async () => {
    const wrapper = await editConflict()
    const d = deferred<ProfileResult>()
    vi.mocked(fetchProfile).mockReturnValueOnce(d.promise)
    await press(wrapper, '.finance__conflict-reload')
    const yes = wrapper.find('.finance__conflict-yes').element as HTMLButtonElement
    yes.focus()
    yes.click()
    yes.blur()
    await nextTick()
    expect(wrapper.find('.finance__conflict-yes').attributes('disabled')).toBeDefined()
    expect(wrapper.find('.finance__conflict-no').attributes('disabled')).toBeDefined()
    d.reject(new ApiError({ kind: 'network' }))
    await flushPromises()
    const yesAfter = wrapper.find('.finance__conflict-yes')
    expect(document.activeElement).toBe(yesAfter.element)
    const err = wrapper.find('.finance__conflict-error')
    expect(err.text()).toBe('최신 내용을 불러오지 못했습니다. 잠시 후 다시 시도해 주세요.')
    expect(yesAfter.attributes('aria-describedby')).toContain(err.attributes('id'))
    expect(value(wrapper, 'currentBalance')).toBe('4,000,000')
    expect(fetchProfile).toHaveBeenCalledTimes(2)
    expect(saveProfile).toHaveBeenCalledTimes(1)
  })

  it('사용자가 포커스를 충돌 안내 밖으로 옮긴 상태(마우스 등)에서는 포커스를 옮기지 않는다', async () => {
    const wrapper = await editConflict()
    const outside = document.createElement('button')
    document.body.appendChild(outside)
    outside.focus()
    ;(wrapper.find('.finance__conflict-reload').element as HTMLButtonElement).click()
    await flushPromises()
    expect(wrapper.find('.finance__conflict-no').exists()).toBe(true)
    expect(document.activeElement).toBe(outside)
    ;(wrapper.find('.finance__conflict-no').element as HTMLButtonElement).click()
    await flushPromises()
    expect(document.activeElement).toBe(outside)
  })

  it('키보드만으로 충돌 → 확인 → 취소 → 다시 확인 → 바꾸기까지 진행하고, 사용자 확인 전 API 호출은 없다', async () => {
    const wrapper = await editConflict()
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile({ currentBalance: 5_100_000 }), '"4"'))
    expect(document.activeElement).toBe(wrapper.find('.finance__conflict-reload').element)
    await press(wrapper, '.finance__conflict-reload')
    await press(wrapper, '.finance__conflict-no')
    await press(wrapper, '.finance__conflict-reload')
    expect(fetchProfile).toHaveBeenCalledTimes(1)
    // Shift+Tab으로 [최신 내용으로 바꾸기]에 간 것과 같다.
    await press(wrapper, '.finance__conflict-yes')
    expect(fetchProfile).toHaveBeenCalledTimes(2)
    expect(saveProfile).toHaveBeenCalledTimes(1)
    expect(document.activeElement).toBe(wrapper.find('input[name="currentBalance"]').element)
  })
})

// 2026-12-22 사용자 승인 상태 안내 가독성 보완(별도 보완, 자동 보완 아님): 문구 원문·요청·포커스·입력 보호는 그대로이고 표시 구조만 나눈다.
describe('내 재무정보: 충돌·불러오기 안내 위계', () => {
  async function press(w: VueWrapper, selector: string) {
    const el = w.find(selector).element as HTMLButtonElement
    el.focus()
    el.click()
    el.blur()
    await flushPromises()
  }

  const value = (w: VueWrapper, name: string) => (w.find(`input[name="${name}"]`).element as HTMLInputElement).value

  async function editConflict() {
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile(), '"3"'))
    vi.mocked(saveProfile).mockRejectedValueOnce(httpError(409, 'CONCURRENT_MODIFICATION', 'x'))
    const { wrapper } = await open()
    await wrapper.find('input[name="currentBalance"]').setValue('4000000')
    await submit(wrapper)
    return wrapper
  }

  async function createRace() {
    vi.mocked(fetchProfile).mockRejectedValueOnce(notFound())
    vi.mocked(saveProfile).mockRejectedValueOnce(
      httpError(400, 'INVALID_REQUEST', '입력값이 올바르지 않습니다.', { fieldErrors: [{ field: 'If-Match', reason: 'required header is missing', message: null }] }),
    )
    const { wrapper } = await open()
    await fillCommon(wrapper)
    await wrapper.find('input[name="incomeKind"][value="NONE"]').setValue(true)
    await submit(wrapper)
    return wrapper
  }

  function expectOpenSplit(w: VueWrapper) {
    const box = w.find('.finance__conflict')
    expect(box.attributes('role')).toBe('alert')
    const ps = box.findAll('.finance__conflict-text > p')
    expect(ps.map((p) => p.classes()[0])).toEqual(['finance__conflict-title', 'finance__conflict-guide'])
    expect(ps[0]!.text()).toBe('다른 곳에서 먼저 변경되었습니다.')
    expect(ps[1]!.text()).toBe('최신 내용을 불러온 뒤 다시 수정해 주세요.')
    // 두 문장을 이어 붙이면 기존 원문과 같다(문구 변경 없음).
    expect(`${ps[0]!.text()} ${ps[1]!.text()}`).toBe('다른 곳에서 먼저 변경되었습니다. 최신 내용을 불러온 뒤 다시 수정해 주세요.')
    expect(box.find('.finance__conflict-detail').exists()).toBe(false)
    expect(box.findAll('button').map((b) => b.text())).toEqual(['최신 내용 불러오기'])
  }

  it('409: 주요(상황)·보조(행동) 문장이 나뉘고 상자·역할·버튼은 그대로다', async () => {
    const wrapper = await editConflict()
    expectOpenSplit(wrapper)
    expect(value(wrapper, 'currentBalance')).toBe('4,000,000')
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeDefined()
  })

  it('최초 등록 400 If-Match 누락도 409와 같은 구조로 나뉜다', async () => {
    const wrapper = await createRace()
    expectOpenSplit(wrapper)
    expect(wrapper.find('.finance__form-error').exists()).toBe(false)
    expect(value(wrapper, 'currentBalance')).toBe('1,234,567')
  })

  it('확인 단계: 행동 안내는 숨기고 상황 제목과 확인 문구를 보여 주며, 버튼 문구·순서·설명 연결·역할은 그대로다', async () => {
    const wrapper = await editConflict()
    await press(wrapper, '.finance__conflict-reload')
    const box = wrapper.find('.finance__conflict')
    expect(box.attributes('role')).toBe('alert')
    const ps = box.findAll('.finance__conflict-text > p')
    expect(ps.map((p) => p.classes()[0])).toEqual(['finance__conflict-title', 'finance__conflict-detail'])
    expect(ps[0]!.text()).toBe('다른 곳에서 먼저 변경되었습니다.')
    expect(box.find('.finance__conflict-guide').exists()).toBe(false)
    const detail = box.find('.finance__conflict-detail')
    expect(detail.text()).toBe('지금 입력한 내용은 저장되지 않고 최신 내용으로 바뀝니다.')
    expect(box.findAll('.finance__conflict-actions button').map((b) => b.text())).toEqual(['최신 내용으로 바꾸기', '취소'])
    expect(document.activeElement).toBe(wrapper.find('.finance__conflict-no').element)
    for (const sel of ['.finance__conflict-yes', '.finance__conflict-no']) {
      expect(wrapper.find(sel).attributes('aria-describedby')).toBe(detail.attributes('id'))
    }
    expect(fetchProfile).toHaveBeenCalledTimes(1)
    expect(saveProfile).toHaveBeenCalledTimes(1)
    expect(value(wrapper, 'currentBalance')).toBe('4,000,000')
  })

  it('[취소]하면 행동 안내가 돌아오고 확인 문구는 사라지며 포커스는 [최신 내용 불러오기]다', async () => {
    const wrapper = await editConflict()
    await press(wrapper, '.finance__conflict-reload')
    await press(wrapper, '.finance__conflict-no')
    expectOpenSplit(wrapper)
    expect(document.activeElement).toBe(wrapper.find('.finance__conflict-reload').element)
    expect(fetchProfile).toHaveBeenCalledTimes(1)
  })

  it('조회 성공 뒤에만 불러오기 안내가 결과(주요)·다음 행동(보조)으로 나뉘어 role=status로 나오고, 저장 성공 안내와 섞이지 않는다', async () => {
    const wrapper = await editConflict()
    const d = deferred<ProfileResult>()
    vi.mocked(fetchProfile).mockReturnValueOnce(d.promise)
    await press(wrapper, '.finance__conflict-reload')
    await press(wrapper, '.finance__conflict-yes')
    // 조회가 끝나기 전에는 안내가 없다.
    expect(wrapper.find('.finance__notice').exists()).toBe(false)
    d.resolve(ok(profile({ currentBalance: 5_100_000 }), '"4"'))
    await flushPromises()
    const notice = wrapper.find('.finance__notice')
    expect(notice.attributes('role')).toBe('status')
    expect(notice.find('.status-message__title').text()).toBe('최신 내용을 불러왔습니다.')
    expect(notice.find('.status-message__detail').text()).toBe('필요한 내용을 다시 수정해 주세요.')
    expect(wrapper.find('.finance__conflict').exists()).toBe(false)
    expect(wrapper.find('.finance__success').exists()).toBe(false)
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
    expect(document.activeElement).toBe(wrapper.find('input[name="currentBalance"]').element)
    expect(value(wrapper, 'currentBalance')).toBe('5,100,000')
    expect(fetchProfile).toHaveBeenCalledTimes(2)
    expect(saveProfile).toHaveBeenCalledTimes(1)
  })

  it('최초 등록 400 경로도 조회 성공 뒤 같은 두 줄 안내이고 버튼은 [저장]이 된다', async () => {
    const wrapper = await createRace()
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile({ currentBalance: 800_000, payCycle: 'NONE', payAmount: 0, payday: null, targetSavings: 0 }), '"0"'))
    await press(wrapper, '.finance__conflict-reload')
    await press(wrapper, '.finance__conflict-yes')
    const notice = wrapper.find('.finance__notice')
    expect(notice.find('.status-message__title').text()).toBe('최신 내용을 불러왔습니다.')
    expect(notice.find('.status-message__detail').text()).toBe('필요한 내용을 다시 수정해 주세요.')
    expect(wrapper.find('button[type="submit"]').text()).toBe('저장')
    expect(wrapper.find('.finance__success').exists()).toBe(false)
  })

  it('조회 실패면 불러오기 안내·저장 성공 안내 없이 확인 단계(확인 문구·실패 안내)에 머물고 입력과 요청 횟수를 지킨다', async () => {
    const wrapper = await editConflict()
    vi.mocked(fetchProfile).mockRejectedValueOnce(new ApiError({ kind: 'network' }))
    await press(wrapper, '.finance__conflict-reload')
    await press(wrapper, '.finance__conflict-yes')
    expect(wrapper.find('.finance__notice').exists()).toBe(false)
    expect(wrapper.find('.finance__success').exists()).toBe(false)
    const box = wrapper.find('.finance__conflict')
    expect(box.find('.finance__conflict-guide').exists()).toBe(false)
    expect(box.find('.finance__conflict-detail').text()).toBe('지금 입력한 내용은 저장되지 않고 최신 내용으로 바뀝니다.')
    expect(box.find('.finance__conflict-error').text()).toBe('최신 내용을 불러오지 못했습니다. 잠시 후 다시 시도해 주세요.')
    expect(document.activeElement).toBe(wrapper.find('.finance__conflict-yes').element)
    expect(value(wrapper, 'currentBalance')).toBe('4,000,000')
    expect(fetchProfile).toHaveBeenCalledTimes(2)
    expect(saveProfile).toHaveBeenCalledTimes(1)
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeDefined()
  })

  it('불러오기 안내는 다음 사용자 입력으로 저장할 때 사라지고, 저장 성공은 서버 성공 응답 뒤 별도 안내로만 나온다', async () => {
    const wrapper = await editConflict()
    vi.mocked(fetchProfile).mockResolvedValueOnce(ok(profile({ currentBalance: 5_100_000 }), '"4"'))
    await press(wrapper, '.finance__conflict-reload')
    await press(wrapper, '.finance__conflict-yes')
    expect(wrapper.find('.finance__notice').exists()).toBe(true)
    vi.mocked(saveProfile).mockResolvedValueOnce(ok(profile({ currentBalance: 4_200_000 }), '"5"'))
    await wrapper.find('input[name="currentBalance"]').setValue('4200000')
    await submit(wrapper)
    expect(sentEtag(1)).toBe('"4"')
    expect(wrapper.find('.finance__notice').exists()).toBe(false)
    expect(wrapper.find('.finance__success').exists()).toBe(true)
  })
})
