import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import MoneyText from '../base/MoneyText.vue'
import TextField from '../base/TextField.vue'
import BaseButton from '../base/BaseButton.vue'
import StatusMessage from '../base/StatusMessage.vue'

describe('MoneyText', () => {
  it('null은 0원이 아니라 대체 문구', () => {
    const w = mount(MoneyText, { props: { amount: null, fallback: '계산할 수 없음' } })
    expect(w.text()).toBe('계산할 수 없음')
  })
  it('signed: 음수만 지출 색 + 마이너스 글자', () => {
    const neg = mount(MoneyText, { props: { amount: -12000, tone: 'signed' } })
    expect(neg.text()).toBe('−12,000원')
    expect(neg.classes()).toContain('money--expense')
    expect(mount(MoneyText, { props: { amount: 5, tone: 'signed' } }).classes()).toContain('money--plain')
  })
})

describe('TextField', () => {
  it('라벨·도움말·오류가 입력란에 연결된다', () => {
    const w = mount(TextField, { props: { label: '금액', help: '숫자만', error: '금액을 입력해 주세요.', modelValue: '' } })
    const input = w.find('input')
    const label = w.find('label')
    expect(label.attributes('for')).toBe(input.attributes('id'))
    expect(input.attributes('aria-invalid')).toBe('true')
    const ids = (input.attributes('aria-describedby') ?? '').split(' ')
    expect(ids).toHaveLength(2)
    for (const id of ids) expect(w.find(`[id="${id}"]`).exists()).toBe(true)
  })
  it('오류가 없으면 aria-invalid 없음', () => {
    const w = mount(TextField, { props: { label: '이름', modelValue: '' } })
    expect(w.find('input').attributes('aria-invalid')).toBeUndefined()
    expect(w.find('input').attributes('aria-describedby')).toBeUndefined()
  })
})

describe('BaseButton', () => {
  it('기본 type=button, 로딩 중 비활성·aria-busy', () => {
    const w = mount(BaseButton, { props: { loading: true }, slots: { default: '저장' } })
    expect(w.attributes('type')).toBe('button')
    expect(w.attributes('disabled')).toBeDefined()
    expect(w.attributes('aria-busy')).toBe('true')
  })
})

describe('StatusMessage', () => {
  it('주요·보조 문구 위계, live 지정 시 role', () => {
    const w = mount(StatusMessage, { props: { title: '예산을 계산할 수 없습니다.', detail: '보조', live: 'polite' } })
    expect(w.find('.status-message__title').text()).toBe('예산을 계산할 수 없습니다.')
    expect(w.find('.status-message__detail').text()).toBe('보조')
    expect(w.attributes('role')).toBe('status')
  })
})
