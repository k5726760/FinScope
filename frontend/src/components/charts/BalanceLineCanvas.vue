<script setup lang="ts">
// 월말 예상 잔액 선 차트. chart.js가 들어 있어 필요할 때만 내려받는다(BalanceChart가 불러온다).
import {
  CategoryScale,
  Chart,
  Filler,
  LinearScale,
  LineController,
  LineElement,
  PointElement,
  Tooltip,
  type ChartConfiguration,
  type ScriptableContext,
} from 'chart.js'
import { computed } from 'vue'
import type { MonthlyBalance } from '@/api/types'
import { formatWon } from '@/utils/format'
import ChartCanvas from './ChartCanvas.vue'
import { balanceSummary, monthAxisLabels, monthEndText } from './balancePoints'
import { prefersReducedMotion, readChartTheme, withAlpha } from './chartTheme'
import { markerPadding, markerPlugin, monthTickText, type ChartMarker } from './longChart'
import { moneyAxis } from './moneyTicks'

Chart.register(LineController, LineElement, PointElement, CategoryScale, LinearScale, Filler, Tooltip)

const props = withDefaults(
  defineProps<{
    points: readonly MonthlyBalance[]
    /** 달이 많은 차트: 좁으면 월 글자를 건너뛰고, 24개월을 넘으면 점을 숨긴다 */
    long?: boolean
    /** 세로 점선으로 표시할 달(소진·부족 예상) */
    markers?: readonly ChartMarker[]
  }>(),
  { long: false, markers: () => [] },
)
defineEmits<{ failed: [] }>()

const theme = readChartTheme()
const reduced = prefersReducedMotion()

const config = computed<ChartConfiguration<'line'>>(() => {
  const values = props.points.map((p) => p.endBalance)
  const months = props.points.map((p) => p.month)
  const axis = moneyAxis(values)
  const negative = values.some((v) => v < 0)
  const pointColor = values.map((v) => (v < 0 ? theme.danger : theme.line))

  // 0원에서 색이 정확히 바뀌도록 0원 높이에서 끊은 세로 그러데이션을 쓴다. 자리가 정해지기 전에는 기본 색이다.
  const lineColor = ({ chart }: ScriptableContext<'line'>) => {
    const y = chart.scales.y
    if (!negative || !chart.chartArea || !y) return theme.line
    const { top, bottom } = chart.chartArea
    const zero = Math.min(1, Math.max(0, (y.getPixelForValue(0) - top) / (bottom - top)))
    const g = chart.ctx.createLinearGradient(0, top, 0, bottom)
    g.addColorStop(0, theme.line)
    g.addColorStop(zero, theme.line)
    g.addColorStop(zero, theme.danger)
    g.addColorStop(1, theme.danger)
    return g
  }
  const areaColor = ({ chart }: ScriptableContext<'line'>) => {
    if (!chart.chartArea) return withAlpha(theme.line, 0.1)
    const { top, bottom } = chart.chartArea
    const g = chart.ctx.createLinearGradient(0, top, 0, bottom)
    g.addColorStop(0, withAlpha(theme.line, 0.2))
    g.addColorStop(1, withAlpha(theme.line, 0.04))
    return g
  }

  return {
    type: 'line',
    data: {
      labels: monthAxisLabels(props.points),
      datasets: [
        {
          data: values,
          tension: 0,
          // 값은 늘 축 범위 안이다. 축 끝(0원)에 놓인 점의 절반이 잘리지 않게 한다.
          clip: false,
          borderWidth: 2.5,
          borderColor: lineColor,
          backgroundColor: areaColor,
          fill: negative ? { target: 'origin', above: withAlpha(theme.line, 0.12), below: withAlpha(theme.danger, 0.14) } : 'start',
          pointRadius: props.long && months.length > 24 ? 0 : 4,
          pointHoverRadius: 6,
          pointBorderWidth: 2,
          pointHoverBorderWidth: 2,
          pointBorderColor: pointColor,
          pointHoverBorderColor: pointColor,
          // 0원보다 적은 달은 속을 채운 점으로도 구분한다.
          pointBackgroundColor: values.map((v) => (v < 0 ? theme.danger : theme.surface)),
          pointHoverBackgroundColor: pointColor,
        },
      ],
    },
    ...(props.markers.length > 0 ? { plugins: [markerPlugin(props.markers, months, theme)] } : {}),
    options: {
      responsive: true,
      maintainAspectRatio: false,
      animation: reduced ? false : { duration: 400 },
      layout: { padding: { top: markerPadding(props.markers, months), right: 8 } },
      interaction: { mode: 'index', intersect: false },
      font: { family: theme.font, size: 12 },
      scales: {
        x: {
          grid: { display: false },
          border: { display: false },
          ticks: {
            autoSkip: false,
            maxRotation: 0,
            color: theme.muted,
            padding: 4,
            ...(props.long
              ? {
                  callback(_, index) {
                    return monthTickText(months, index, this.chart.width)
                  },
                }
              : {}),
          },
        },
        y: {
          min: axis.min,
          max: axis.max,
          afterBuildTicks: (scale) => {
            scale.ticks = axis.ticks.map((value) => ({ value }))
          },
          border: { display: false },
          grid: {
            drawTicks: false,
            color: ({ tick }) => (negative && tick?.value === 0 ? theme.muted : theme.grid),
            lineWidth: ({ tick }) => (negative && tick?.value === 0 ? 1.5 : 1),
          },
          ticks: { autoSkip: false, color: theme.muted, padding: 8, callback: (value) => axis.label(Number(value)) },
        },
      },
      plugins: {
        tooltip: {
          displayColors: false,
          backgroundColor: theme.ink,
          padding: 10,
          cornerRadius: 8,
          titleFont: { weight: 'normal' },
          bodyFont: { size: 14, weight: 'bold' },
          callbacks: {
            title: ([item]) => (item ? monthEndText(months[item.dataIndex]!) : ''),
            label: (item) => formatWon(values[item.dataIndex]!),
          },
        },
      },
    },
  }
})
</script>

<template>
  <ChartCanvas :config="config" :label="balanceSummary(points)" @failed="$emit('failed')" />
</template>
