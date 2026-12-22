import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import NoticeStatusMark from '../NoticeStatusMark.vue'
import { ICON_PATHS } from '@/components/base/icons'

function pathOf(w: ReturnType<typeof mount>): string | undefined {
  return w.find('svg path').attributes('d')
}

describe('공지 상태 표시', () => {
  it('고정: 압정 아이콘만 보이고, 마우스 안내 "고정 공지", 스크린리더는 숨김 글자 한 번만 읽는다', () => {
    const w = mount(NoticeStatusMark, { props: { status: 'pinned' } })
    expect(pathOf(w)).toBe(ICON_PATHS.pin)
    const icon = w.find('.mark__icon')
    expect(icon.attributes('aria-hidden')).toBe('true')
    expect(icon.attributes('title')).toBe('고정 공지')
    expect(w.find('svg').attributes('aria-hidden')).toBe('true')
    expect(w.find('.visually-hidden').text()).toBe('고정 공지')
    expect(w.find('.mark__text').exists()).toBe(false)
    expect(w.classes()).toContain('mark--pinned')
  })

  it('점검 진행 중: 공구 아이콘 + 문구, 점검 예정: 달력·시계 아이콘 + 문구, 아이콘은 스크린리더에서 숨김', () => {
    const on = mount(NoticeStatusMark, { props: { status: 'ongoing' } })
    expect(pathOf(on)).toBe(ICON_PATHS.wrench)
    expect(on.find('.mark__text').text()).toBe('점검 진행 중')
    expect(on.find('.mark__icon').attributes('aria-hidden')).toBe('true')
    expect(on.classes()).toContain('mark--ongoing')

    const up = mount(NoticeStatusMark, { props: { status: 'upcoming' } })
    expect(pathOf(up)).toBe(ICON_PATHS.calendarclock)
    expect(up.find('.mark__text').text()).toBe('점검 예정')
    expect(up.find('.mark__icon').attributes('aria-hidden')).toBe('true')
    expect(up.classes()).toContain('mark--upcoming')
  })

  it('조작 대상이 아니다(버튼·링크·tabindex 없음), 지원하지 않는 "점검 완료" 상태를 만들지 않는다', () => {
    for (const status of ['pinned', 'ongoing', 'upcoming'] as const) {
      const w = mount(NoticeStatusMark, { props: { status } })
      expect(w.findAll('button, a, [tabindex]')).toHaveLength(0)
      expect(w.text()).not.toContain('점검 완료')
    }
    expect(Object.keys(ICON_PATHS)).not.toContain('circlecheck')
  })
})
