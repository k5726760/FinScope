import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import LandingScenes from '../LandingScenes.vue'
import { LANDING_SCENES } from '../scenes'

beforeEach(() => {
  vi.useFakeTimers()
  window.matchMedia = vi.fn<(q: string) => MediaQueryList>().mockImplementation(
    () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} }) as unknown as MediaQueryList,
  )
  // 사전 로드용 Image().decode()를 즉시 성공시킨다(jsdom에는 디코드가 없다).
  Object.defineProperty(HTMLImageElement.prototype, 'decode', { configurable: true, value: () => Promise.resolve() })
})

afterEach(() => {
  vi.useRealTimers()
})

describe('랜딩 장면 컴포넌트', () => {
  it('확정 순서 5장면, 첫 장면만 처음부터 src가 있고 나머지는 첫 장면 뒤 순서대로 준비된다', async () => {
    const w = mount(LandingScenes)
    const imgs = w.findAll('img')
    expect(imgs.map((i) => i.attributes('alt'))).toEqual(LANDING_SCENES.map((s) => `${s.label} 화면 소개 이미지`))
    expect(LANDING_SCENES.map((s) => s.label)).toEqual(['홈', '거래 내역', '소비 분석', '잔액 전망', '소득 변화 분석'])
    expect(imgs[0]?.attributes('src')).toBe('/landing/scene-1-home.png')
    expect(imgs[0]?.attributes('fetchpriority')).toBe('high')
    expect(imgs.slice(1).every((i) => i.attributes('src') === undefined)).toBe(true)
    for (const img of imgs) {
      expect(img.attributes('width')).toBe('1586')
      expect(img.attributes('height')).toBe('992')
    }
    await imgs[0]?.trigger('load')
    await flushPromises()
    expect(w.findAll('img').every((i) => typeof i.attributes('src') === 'string')).toBe(true)
  })

  it('현재 장면만 스크린리더에 노출, 점은 이름과 aria-current, 조작 가능한 요소는 점 5개와 재생 버튼뿐', () => {
    const w = mount(LandingScenes)
    const imgs = w.findAll('img')
    expect(imgs[0]?.attributes('aria-hidden')).toBeUndefined()
    expect(imgs.slice(1).every((i) => i.attributes('aria-hidden') === 'true')).toBe(true)
    const dots = w.findAll('.scenes__dot')
    expect(dots.map((d) => d.attributes('aria-label'))).toEqual(['1번째 화면: 홈', '2번째 화면: 거래 내역', '3번째 화면: 소비 분석', '4번째 화면: 잔액 전망', '5번째 화면: 소득 변화 분석'])
    expect(dots.map((d) => d.attributes('aria-current'))).toEqual(['true', 'false', 'false', 'false', 'false'])
    expect(w.findAll('button')).toHaveLength(6)
    expect(w.findAll('a, input, select, textarea, [tabindex]')).toHaveLength(0)
    expect(w.attributes('role')).toBe('region')
    expect(w.attributes('aria-roledescription')).toBe('carousel')
  })

  it('재생·일시정지는 버튼 하나로 이름이 바뀐다', async () => {
    const w = mount(LandingScenes)
    const toggle = w.find('.scenes__toggle')
    expect(toggle.attributes('aria-label')).toBe('자동 전환 일시정지')
    await toggle.trigger('click')
    expect(toggle.attributes('aria-label')).toBe('자동 전환 재생')
  })

  it('자동 전환 때는 알림 문구가 비어 있고, 사용자가 고를 때만 알린다', async () => {
    const w = mount(LandingScenes)
    await w.findAll('img')[0]?.trigger('load')
    await flushPromises()
    vi.advanceTimersByTime(6000)
    await flushPromises()
    expect(w.findAll('.scenes__dot')[1]?.attributes('aria-current')).toBe('true')
    const live = w.find('[aria-live="polite"]')
    expect(live.text()).toBe('')
    await w.findAll('.scenes__dot')[3]?.trigger('click')
    expect(live.text()).toBe('4번째 화면: 잔액 전망')
    expect(w.findAll('.scenes__dot')[3]?.attributes('aria-current')).toBe('true')
  })
})
