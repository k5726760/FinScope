// 소득 조건 입력 규칙. 빈 값·0원·유형별 필수 입력을 구분하는지 본다.
import { describe, expect, it } from 'vitest'
import { emptyIncomeForm, toIncomeRequest, validateIncome, type IncomeForm } from '../incomeForm'
import { sameRequest } from '../useIncomePage'

const form = (over: Partial<IncomeForm> = {}): IncomeForm => ({ ...emptyIncomeForm(), requestedMonthlyIncome: '3000000', ...over })

describe('입력 검사', () => {
  it('빈 월 소득은 0원으로 바꾸지 않고 입력을 요청한다. 0원은 정상 입력이다', () => {
    expect(validateIncome(form({ requestedMonthlyIncome: '' }), 'MONTHLY')).toEqual({ requestedMonthlyIncome: '변경할 월 소득을 입력해 주세요.' })
    expect(toIncomeRequest(form({ requestedMonthlyIncome: '' }))).toBeNull()
    expect(validateIncome(form({ requestedMonthlyIncome: '0' }), 'MONTHLY')).toEqual({})
    expect(toIncomeRequest(form({ requestedMonthlyIncome: '0' }))!.requestedMonthlyIncome).toBe(0)
  })
  it.each(['NONE', 'IRREGULAR'] as const)('현재 %s: 0원보다 크면 소득 유형이 필요하고 0원은 필요 없다', (current) => {
    expect(validateIncome(form(), current)).toEqual({ payCycle: '변경할 소득 유형을 함께 입력해 주세요.' })
    expect(validateIncome(form({ requestedMonthlyIncome: '0' }), current)).toEqual({})
    expect(validateIncome(form({ payCycle: 'MONTHLY', payday: '25' }), current)).toEqual({})
  })
  it('바꿀 유형마다 필요한 값만 요구한다', () => {
    expect(Object.keys(validateIncome(form({ payCycle: 'MONTHLY' }), 'WEEKLY'))).toEqual(['payday'])
    expect(Object.keys(validateIncome(form({ payCycle: 'BIWEEKLY' }), 'MONTHLY'))).toEqual(['payAnchorDate'])
    expect(Object.keys(validateIncome(form({ payCycle: 'WEEKLY', payAnchorDate: '2026-02-30' }), 'MONTHLY'))).toEqual(['payAnchorDate'])
    expect(Object.keys(validateIncome(form({ payCycle: 'DAILY' }), 'MONTHLY'))).toEqual(['workDays'])
    expect(validateIncome(form({ payCycle: 'IRREGULAR' }), 'MONTHLY')).toEqual({})
  })
})

describe('요청 본문', () => {
  it('유형을 바꾸지 않으면 일정 필드를 보내지 않는다. 빈 저축은 null, 0은 0이다', () => {
    expect(toIncomeRequest(form())).toEqual({ requestedMonthlyIncome: 3_000_000, targetSavings: null })
    expect(toIncomeRequest(form({ targetSavings: '0' }))).toEqual({ requestedMonthlyIncome: 3_000_000, targetSavings: 0 })
    expect(toIncomeRequest(form({ requestedMonthlyIncome: '999999999999' }))!.requestedMonthlyIncome).toBe(999_999_999_999)
  })
  it('유형에 맞는 필드만 보낸다', () => {
    const extra = { payday: '10', payAnchorDate: '2026-12-04', workDays: ['WED', 'MON'] as IncomeForm['workDays'] }
    const keys = (payCycle: IncomeForm['payCycle']) => Object.keys(toIncomeRequest(form({ payCycle, ...extra }))!).slice(2)
    expect(keys('MONTHLY')).toEqual(['payCycle', 'payday'])
    expect(keys('BIWEEKLY')).toEqual(['payCycle', 'payAnchorDate'])
    expect(keys('WEEKLY')).toEqual(['payCycle', 'payAnchorDate'])
    expect(keys('NONE')).toEqual(['payCycle'])
    expect(keys('IRREGULAR')).toEqual(['payCycle'])
    expect(toIncomeRequest(form({ payCycle: 'DAILY', ...extra }))!.workDays).toEqual(['MON', 'WED'])
  })
  it('같은 조건인지 비교할 때 null과 0을 구분하고 요일 순서는 무시한다', () => {
    const r = (over: Partial<IncomeForm>) => toIncomeRequest(form(over))!
    expect(sameRequest(r({}), r({}))).toBe(true)
    expect(sameRequest(r({}), r({ targetSavings: '0' }))).toBe(false)
    expect(sameRequest(r({ payCycle: 'DAILY', workDays: ['MON', 'TUE'] }), r({ payCycle: 'DAILY', workDays: ['TUE', 'MON'] }))).toBe(true)
    expect(sameRequest(r({}), r({ payCycle: 'NONE' }))).toBe(false)
  })
})
