// 캔버스는 CSS 변수를 읽지 못하므로 디자인 토큰 값을 꺼내 넘긴다.
export interface ChartTheme {
  line: string
  danger: string
  ink: string
  muted: string
  grid: string
  surface: string
  font: string
}

export function readChartTheme(): ChartTheme {
  const style = getComputedStyle(document.documentElement)
  const token = (name: string) => style.getPropertyValue(name).trim()
  return {
    line: token('--c-chart'),
    danger: token('--c-danger'),
    ink: token('--c-ink'),
    muted: token('--c-muted'),
    grid: token('--c-line'),
    surface: token('--c-surface'),
    font: token('--font-sans'),
  }
}

/** #rrggbb에 투명도(0~1)를 붙인다. */
export function withAlpha(hex: string, alpha: number): string {
  return `${hex}${Math.round(alpha * 255)
    .toString(16)
    .padStart(2, '0')}`
}

export function prefersReducedMotion(): boolean {
  return typeof window.matchMedia === 'function' && window.matchMedia('(prefers-reduced-motion: reduce)').matches
}
