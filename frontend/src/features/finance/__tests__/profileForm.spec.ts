import { describe, expect, it } from 'vitest'
import type { ProfileResponse } from '@/api/types'
import { changeIncome, emptyForm, formFromProfile, payCycleOf, sameForm, toRequest, validateForm, visibleFields, type ProfileForm } from '../profileForm'

const TODAY = '2026-12-22'

function base(over: Partial<ProfileForm> = {}): ProfileForm {
  return { ...emptyForm(), currentBalance: '5000000', balanceAsOf: '2026-12-20', targetSavings: '300000', ...over }
}

function profile(over: Partial<ProfileResponse> = {}): ProfileResponse {
  return {
    currentBalance: 5_000_000,
    balanceAsOf: '2026-12-20',
    payCycle: 'MONTHLY',
    payAmount: 2_500_000,
    payday: 25,
    payAnchorDate: null,
    targetSavings: 300_000,
    monthlyIncome: 2_500_000,
    staleBalance: false,
    updatedAt: '2026-12-20T10:00:00+09:00',
    workDays: null,
    expectedMonthlyIncome: null,
    ...over,
  }
}

describe('소득 유형 2단계 선택 → payCycle 6종', () => {
  it('정기 소득은 지급 주기를 골라야 payCycle이 정해진다', () => {
    expect(payCycleOf({ kind: null, cycle: null })).toBeNull()
    expect(payCycleOf({ kind: 'REGULAR', cycle: null })).toBeNull()
    expect(payCycleOf({ kind: 'REGULAR', cycle: 'MONTHLY' })).toBe('MONTHLY')
    expect(payCycleOf({ kind: 'REGULAR', cycle: 'BIWEEKLY' })).toBe('BIWEEKLY')
    expect(payCycleOf({ kind: 'REGULAR', cycle: 'WEEKLY' })).toBe('WEEKLY')
    expect(payCycleOf({ kind: 'REGULAR', cycle: 'DAILY' })).toBe('DAILY')
    expect(payCycleOf({ kind: 'IRREGULAR', cycle: null })).toBe('IRREGULAR')
    expect(payCycleOf({ kind: 'NONE', cycle: null })).toBe('NONE')
  })

  it('유형별로 보이는 입력란(IRREGULAR는 지급일을 숨긴다)', () => {
    const names = (c: Parameters<typeof visibleFields>[0]) => [...visibleFields(c)].sort()
    const common = ['balanceAsOf', 'currentBalance', 'payCycle', 'targetSavings']
    expect(names('MONTHLY')).toEqual([...common, 'payAmount', 'payday'].sort())
    expect(names('BIWEEKLY')).toEqual([...common, 'payAmount', 'payAnchorDate'].sort())
    expect(names('WEEKLY')).toEqual([...common, 'payAmount', 'payAnchorDate'].sort())
    expect(names('DAILY')).toEqual([...common, 'payAmount', 'workDays'].sort())
    expect(names('IRREGULAR')).toEqual([...common, 'expectedMonthlyIncome'].sort())
    expect(names('NONE')).toEqual(common.sort())
    expect(visibleFields('IRREGULAR').has('payday')).toBe(false)
  })
})

describe('PUT 본문(전체 교체, 쓰지 않는 필드는 null 명시)', () => {
  it('MONTHLY', () => {
    expect(toRequest(base({ kind: 'REGULAR', cycle: 'MONTHLY', payAmount: '2500000', payday: '25' }))).toEqual({
      currentBalance: 5_000_000,
      balanceAsOf: '2026-12-20',
      payCycle: 'MONTHLY',
      payAmount: 2_500_000,
      payday: 25,
      payAnchorDate: null,
      targetSavings: 300_000,
      workDays: null,
      expectedMonthlyIncome: null,
    })
  })

  it('BIWEEKLY·WEEKLY는 기준 지급일만', () => {
    for (const cycle of ['BIWEEKLY', 'WEEKLY'] as const) {
      const r = toRequest(base({ kind: 'REGULAR', cycle, payAmount: '1200000', payAnchorDate: '2026-12-05' }))
      expect(r).toMatchObject({ payCycle: cycle, payAmount: 1_200_000, payAnchorDate: '2026-12-05', payday: null, workDays: null, expectedMonthlyIncome: null })
    }
  })

  it('DAILY는 근무 요일을 월→일 순서로', () => {
    const r = toRequest(base({ kind: 'REGULAR', cycle: 'DAILY', payAmount: '100000', workDays: ['FRI', 'MON', 'WED'] }))
    expect(r).toMatchObject({ payCycle: 'DAILY', payAmount: 100_000, workDays: ['MON', 'WED', 'FRI'], payday: null, payAnchorDate: null, expectedMonthlyIncome: null })
  })

  it('NONE은 지급액 0, 일정 필드 모두 null', () => {
    expect(toRequest(base({ kind: 'NONE' }))).toMatchObject({ payCycle: 'NONE', payAmount: 0, payday: null, payAnchorDate: null, workDays: null, expectedMonthlyIncome: null })
  })

  it('IRREGULAR 예상 월 소득: 빈 값은 null(미입력), "0"은 0(0원)으로 구분', () => {
    expect(toRequest(base({ kind: 'IRREGULAR', expectedMonthlyIncome: '' }))).toMatchObject({ payCycle: 'IRREGULAR', payAmount: 0, expectedMonthlyIncome: null, payday: null })
    expect(toRequest(base({ kind: 'IRREGULAR', expectedMonthlyIncome: '0' }))).toMatchObject({ expectedMonthlyIncome: 0 })
    expect(toRequest(base({ kind: 'IRREGULAR', expectedMonthlyIncome: '1800000' }))).toMatchObject({ expectedMonthlyIncome: 1_800_000 })
  })

  it('목표 저축액 빈 값은 null(서버가 0으로 저장), 최대 금액은 손실 없이', () => {
    const r = toRequest(base({ kind: 'NONE', targetSavings: '', currentBalance: '999999999999' }))
    expect(r.targetSavings).toBeNull()
    expect(r.currentBalance).toBe(999_999_999_999)
    expect(Number.isSafeInteger(r.currentBalance)).toBe(true)
  })
})

describe('유형 변경 시 해당하지 않는 값 초기화', () => {
  const filled = base({ kind: 'REGULAR', cycle: 'MONTHLY', payAmount: '2500000', payday: '25' })

  it('정기 → 비정기: 지급액·지급일을 비우고 공통 값은 유지', () => {
    const next = changeIncome(filled, { kind: 'IRREGULAR' })
    expect(next).toMatchObject({ kind: 'IRREGULAR', cycle: null, payAmount: '', payday: '', currentBalance: '5000000', balanceAsOf: '2026-12-20', targetSavings: '300000' })
  })

  it('지급 주기 변경(매월 → 근무일마다): 지급액은 뜻이 달라 비운다', () => {
    const next = changeIncome(filled, { cycle: 'DAILY' })
    expect(next).toMatchObject({ kind: 'REGULAR', cycle: 'DAILY', payAmount: '', payday: '', workDays: [] })
  })

  it('비정기 → 정기: 예상 월 소득을 비우고 지급 주기는 새로 고르게 한다', () => {
    const irr = base({ kind: 'IRREGULAR', expectedMonthlyIncome: '0' })
    const next = changeIncome(irr, { kind: 'REGULAR' })
    expect(next).toMatchObject({ kind: 'REGULAR', cycle: null, expectedMonthlyIncome: '' })
  })

  it('같은 유형을 다시 고르면 값을 지우지 않는다', () => {
    expect(changeIncome(filled, { kind: 'REGULAR' })).toEqual(filled)
    expect(changeIncome(filled, { cycle: 'MONTHLY' })).toEqual(filled)
  })

  it('근무 요일·기준 지급일도 유형이 바뀌면 비운다', () => {
    const daily = base({ kind: 'REGULAR', cycle: 'DAILY', payAmount: '100000', workDays: ['MON'] })
    expect(changeIncome(daily, { kind: 'NONE' }).workDays).toEqual([])
    const weekly = base({ kind: 'REGULAR', cycle: 'WEEKLY', payAmount: '1', payAnchorDate: '2026-12-01' })
    expect(changeIncome(weekly, { cycle: 'BIWEEKLY' }).payAnchorDate).toBe('')
  })
})

describe('서버 응답 → 입력란', () => {
  it('값을 바꾸지 않고 옮긴다(유형별)', () => {
    expect(formFromProfile(profile())).toMatchObject({ kind: 'REGULAR', cycle: 'MONTHLY', payAmount: '2500000', payday: '25', currentBalance: '5000000' })
    expect(formFromProfile(profile({ payCycle: 'DAILY', payday: null, workDays: ['MON', 'FRI'] }))).toMatchObject({ cycle: 'DAILY', workDays: ['MON', 'FRI'], payday: '' })
    expect(formFromProfile(profile({ payCycle: 'IRREGULAR', payAmount: 0, payday: null, expectedMonthlyIncome: 0 }))).toMatchObject({ kind: 'IRREGULAR', payAmount: '', expectedMonthlyIncome: '0' })
    expect(formFromProfile(profile({ payCycle: 'IRREGULAR', payAmount: 0, payday: null, expectedMonthlyIncome: null })).expectedMonthlyIncome).toBe('')
    expect(formFromProfile(profile({ payCycle: 'NONE', payAmount: 0, payday: null }))).toMatchObject({ kind: 'NONE', cycle: null, payAmount: '' })
  })

  it('저장 → 응답 → 다시 보내기가 같은 본문(왕복 손실 없음)', () => {
    for (const p of [
      profile(),
      profile({ payCycle: 'BIWEEKLY', payday: null, payAnchorDate: '2026-12-04' }),
      profile({ payCycle: 'WEEKLY', payday: null, payAnchorDate: '2026-12-04' }),
      profile({ payCycle: 'DAILY', payday: null, workDays: ['TUE', 'SUN'] }),
      profile({ payCycle: 'NONE', payAmount: 0, payday: null }),
      profile({ payCycle: 'IRREGULAR', payAmount: 0, payday: null, expectedMonthlyIncome: 0 }),
    ]) {
      const r = toRequest(formFromProfile(p))
      expect(r).toEqual({
        currentBalance: p.currentBalance,
        balanceAsOf: p.balanceAsOf,
        payCycle: p.payCycle,
        payAmount: p.payAmount,
        payday: p.payday,
        payAnchorDate: p.payAnchorDate,
        targetSavings: p.targetSavings,
        workDays: p.workDays,
        expectedMonthlyIncome: p.expectedMonthlyIncome,
      })
    }
  })

  it('변경 여부 비교', () => {
    const f = formFromProfile(profile())
    expect(sameForm(f, formFromProfile(profile()))).toBe(true)
    expect(sameForm(f, { ...f, currentBalance: '1' })).toBe(false)
  })
})

describe('보내기 전 검사(서버와 같은 규칙만)', () => {
  it('빈 폼: 필수 항목과 소득 유형', () => {
    expect(validateForm(emptyForm(), TODAY)).toEqual({
      currentBalance: '현재 잔액을 입력해 주세요.',
      balanceAsOf: '잔액 기준일을 입력해 주세요.',
      payCycle: '소득 유형을 선택해 주세요.',
    })
  })

  it('정기 소득인데 지급 주기 미선택', () => {
    expect(validateForm(base({ kind: 'REGULAR' }), TODAY)).toEqual({ payCycle: '지급 주기를 선택해 주세요.' })
  })

  it('유형별 필수 입력', () => {
    expect(validateForm(base({ kind: 'REGULAR', cycle: 'MONTHLY' }), TODAY)).toEqual({ payAmount: '월 소득을 입력해 주세요.', payday: '지급일을 선택해 주세요.' })
    expect(validateForm(base({ kind: 'REGULAR', cycle: 'WEEKLY' }), TODAY)).toEqual({ payAmount: '회당 지급액을 입력해 주세요.', payAnchorDate: '기준 지급일을 입력해 주세요.' })
    expect(validateForm(base({ kind: 'REGULAR', cycle: 'DAILY' }), TODAY)).toEqual({ payAmount: '일당을 입력해 주세요.', workDays: '근무 요일을 하나 이상 선택해 주세요.' })
    expect(validateForm(base({ kind: 'IRREGULAR' }), TODAY)).toEqual({})
    expect(validateForm(base({ kind: 'NONE' }), TODAY)).toEqual({})
  })

  it('잔액 기준일: 오늘(KST)까지 허용, 내일은 거부, 없는 날짜는 미입력으로', () => {
    expect(validateForm(base({ kind: 'NONE', balanceAsOf: TODAY }), TODAY)).toEqual({})
    expect(validateForm(base({ kind: 'NONE', balanceAsOf: '2026-12-23' }), TODAY)).toEqual({ balanceAsOf: '잔액 기준일은 오늘(한국 시간) 또는 그 이전 날짜로 입력해 주세요.' })
    expect(validateForm(base({ kind: 'NONE', balanceAsOf: '2026-02-30' }), TODAY)).toEqual({ balanceAsOf: '잔액 기준일을 입력해 주세요.' })
  })

  it('지급일은 1~28만', () => {
    const m = (payday: string) => validateForm(base({ kind: 'REGULAR', cycle: 'MONTHLY', payAmount: '1', payday }), TODAY)
    expect(m('1')).toEqual({})
    expect(m('28')).toEqual({})
    expect(m('29').payday).toBe('지급일을 선택해 주세요.')
    expect(m('0').payday).toBe('지급일을 선택해 주세요.')
  })
})
