// 금액 축 눈금. 화면에 그릴 범위와 눈금 자리만 정하고 금액 값은 바꾸지 않는다.
// 눈금은 고른 단위로 나누어떨어지는 값만 쓰므로 눈금 글자에 반올림이 없다.

const UNITS = [
  { size: 100_000_000, text: '억원' },
  { size: 10_000, text: '만원' },
  { size: 1, text: '원' },
] as const

const NUMBER = new Intl.NumberFormat('ko-KR', { maximumFractionDigits: 0 })

export interface MoneyAxis {
  min: number
  max: number
  ticks: number[]
  /** 한 축 안에서는 모두 같은 단위를 쓴다. 0은 단위와 관계없이 "0원" */
  label: (tick: number) => string
}

/** span을 4칸 안팎으로 나누는 1·2·5 × 10ⁿ 간격(1원 이상). */
function niceStep(span: number): number {
  const raw = span / 4
  if (raw <= 1) return 1
  const base = 10 ** Math.floor(Math.log10(raw))
  return [1, 2, 5, 10].map((m) => m * base).find((s) => s >= raw) ?? 10 * base
}

/** 음수가 있으면 0원을 반드시 포함한다. 모두 0원 이상이면 값의 범위에 맞춘다(확정 시안). */
export function moneyAxis(values: readonly number[]): MoneyAxis {
  let lo = Math.min(...values)
  let hi = Math.max(...values)
  if (lo < 0) hi = Math.max(hi, 0)
  if (lo === hi) {
    // 값이 모두 같으면 선이 테두리에 붙지 않게 위아래를 띄운다.
    const pad = Math.max(Math.abs(lo) * 0.1, 10_000)
    lo = Math.max(0, lo - pad)
    hi += pad
  }
  const step = niceStep(hi - lo)
  const first = Math.floor(lo / step)
  const last = Math.ceil(hi / step)
  const ticks = Array.from({ length: last - first + 1 }, (_, i) => (first + i) * step)
  const unit = UNITS.find((u) => step % u.size === 0) ?? UNITS[2]
  return {
    min: first * step,
    max: last * step,
    ticks,
    label: (tick) => (tick === 0 ? '0원' : `${tick < 0 ? '−' : ''}${NUMBER.format(Math.abs(tick) / unit.size)}${unit.text}`),
  }
}
