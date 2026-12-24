// 달이 많은 잔액 차트(12개월·5년)와 비교 차트가 함께 쓰는 월 글자·날짜 표시. 금액은 다루지 않는다.
import type { Plugin } from 'chart.js'
import type { ChartTheme } from './chartTheme'

/** 차트에 표시할 날짜 하나. 놓이는 자리는 그 달이고, 금액 값을 만들지 않는다 */
export interface ChartMarker {
  /** "YYYY-MM" */
  month: string
  /** "소진 예상 9월 19일" */
  label: string
}

/** 월 글자 하나에 필요한 폭(px, "2027년") */
const TICK_WIDTH = 42
/** 금액 축이 차지하는 폭(px) */
const AXIS_WIDTH = 80

/**
 * 가로축 글자. 좁으면 같은 간격으로 건너뛰고 해가 바뀔 때만 연도를 붙인다. 24개월을 넘으면 1월에만 둔다. 두지 않을 달은 null.
 */
export function monthTickText(months: readonly string[], index: number, chartWidth: number): string | string[] | null {
  const month = months[index]
  if (month === undefined) return null
  const text = `${Number(month.slice(5, 7))}월`
  const year = `${month.slice(0, 4)}년`
  if (months.length > 24) return month.endsWith('-01') ? [text, year] : null
  const step = Math.max(1, Math.ceil((months.length * TICK_WIDTH) / Math.max(TICK_WIDTH, chartWidth - AXIS_WIDTH)))
  if (index % step !== 0) return null
  const before = months[index - step]
  return before === undefined || before.slice(0, 4) !== month.slice(0, 4) ? [text, year] : text
}

/** 날짜 글자 한 줄의 높이(px) */
const MARKER_ROW = 22
/** 날짜 글자와 그림 사이(px). 축 맨 위의 점과 금액 글자가 닿지 않는 폭 */
const MARKER_GAP = 8

/** 날짜 글자를 그림 위에 둘 자리. 표시할 날짜가 없으면 기본 여백 그대로다. */
export function markerPadding(markers: readonly ChartMarker[], months: readonly string[]): number {
  return MARKER_GAP + markers.filter((m) => months.includes(m.month)).length * MARKER_ROW
}

/** 표시할 달마다 세로 점선을, 그림 위쪽 빈 자리에 글자를 그린다(markerPadding과 함께 쓴다). 같은 값이 표에도 있다. */
export function markerPlugin(markers: readonly ChartMarker[], months: readonly string[], theme: ChartTheme): Plugin<'line'> {
  return {
    id: 'markers',
    afterDatasetsDraw(chart) {
      const x = chart.scales.x
      if (!x) return
      const { ctx } = chart
      const { top, bottom, left, right } = chart.chartArea
      ctx.save()
      ctx.font = `600 12px ${theme.font}`
      ctx.textBaseline = 'middle'
      const shown = markers.filter((m) => months.includes(m.month))
      shown.forEach((m, i) => {
        const px = x.getPixelForValue(months.indexOf(m.month))
        ctx.strokeStyle = theme.danger
        ctx.lineWidth = 1.5
        ctx.setLineDash([4, 4])
        ctx.beginPath()
        ctx.moveTo(px, top)
        ctx.lineTo(px, bottom)
        ctx.stroke()
        // 글자는 월말 잔액의 선과 점을 가리지 않게 그림 위에 둔다. 여러 개면 줄을 나눈다.
        const width = ctx.measureText(m.label).width + 12
        const boxLeft = Math.max(left, Math.min(px - width / 2, right - width))
        const boxTop = top - MARKER_GAP - (shown.length - i) * MARKER_ROW
        ctx.fillStyle = theme.surface
        ctx.fillRect(boxLeft, boxTop, width, 20)
        ctx.fillStyle = theme.danger
        ctx.fillText(m.label, boxLeft + 6, boxTop + 11)
      })
      ctx.restore()
    },
  }
}
