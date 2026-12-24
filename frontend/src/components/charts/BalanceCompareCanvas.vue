<script setup lang="ts">
// 기존·변경 소득의 월말 예상 잔액 비교 차트. chart.js가 들어 있어 필요할 때만 내려받는다.
// 두 선은 밝기가 비슷하므로 점선·실선과 마름모·동그라미 점으로 구분하고, 범례는 쓰는 화면이 글자로 둔다.
import { CategoryScale, Chart, Filler, LinearScale, LineController, LineElement, PointElement, Tooltip, type ChartConfiguration } from 'chart.js'
import { computed } from 'vue'
import type { MonthlyBalance } from '@/api/types'
import { formatWon } from '@/utils/format'
import ChartCanvas from './ChartCanvas.vue'
import { monthEndText } from './balancePoints'
import { CHART_TEXT as T } from './chartText'
import { prefersReducedMotion, readChartTheme, withAlpha } from './chartTheme'
import { markerPadding, markerPlugin, monthTickText, type ChartMarker } from './longChart'
import { moneyAxis } from './moneyTicks'

Chart.register(LineController, LineElement, PointElement, CategoryScale, LinearScale, Filler, Tooltip)

/** 두 배열은 같은 달을 같은 순서로 담는다(쓰는 쪽이 확인한다). */
const props = defineProps<{ current: readonly MonthlyBalance[]; changed: readonly MonthlyBalance[]; markers: readonly ChartMarker[] }>()
defineEmits<{ failed: [] }>()

const theme = readChartTheme()
const reduced = prefersReducedMotion()

const label = computed(() => {
  const at = props.changed.length - 1
  const a = props.current[at]
  const b = props.changed[at]
  return a && b
    ? `월말 예상 잔액 비교 차트. ${monthEndText(b.month)} ${T.currentIncome} ${formatWon(a.endBalance)}, ${T.changedIncome} ${formatWon(b.endBalance)}.`
    : '월말 예상 잔액 비교 차트.'
})

const config = computed<ChartConfiguration<'line'>>(() => {
  const months = props.changed.map((p) => p.month)
  const series = [
    { name: T.changedIncome, values: props.changed.map((p) => p.endBalance) },
    { name: T.currentIncome, values: props.current.map((p) => p.endBalance) },
  ]
  const axis = moneyAxis(series.flatMap((s) => s.values))
  const base = { tension: 0, clip: false as const, pointRadius: 4, pointHoverRadius: 6, pointBorderWidth: 2, pointHoverBorderWidth: 2 }

  return {
    type: 'line',
    data: {
      labels: months,
      datasets: [
        {
          ...base,
          label: series[0]!.name,
          data: series[0]!.values,
          order: 1,
          borderWidth: 2.5,
          borderColor: theme.line,
          backgroundColor: withAlpha(theme.line, 0.1),
          fill: axis.min < 0 ? 'origin' : 'start',
          pointBorderColor: theme.line,
          pointBackgroundColor: theme.surface,
          pointHoverBackgroundColor: theme.line,
        },
        {
          ...base,
          label: series[1]!.name,
          data: series[1]!.values,
          // 두 값이 같아도 점선이 보이게 위에 그린다.
          order: 0,
          borderWidth: 2,
          borderDash: [6, 4],
          borderColor: theme.muted,
          fill: false,
          pointStyle: 'rectRot',
          pointBorderColor: theme.muted,
          pointBackgroundColor: theme.surface,
          pointHoverBackgroundColor: theme.muted,
        },
      ],
    },
    plugins: [markerPlugin(props.markers, months, theme)],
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
            callback(_, index) {
              return monthTickText(months, index, this.chart.width)
            },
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
            color: ({ tick }) => (axis.min < 0 && tick?.value === 0 ? theme.muted : theme.grid),
            lineWidth: ({ tick }) => (axis.min < 0 && tick?.value === 0 ? 1.5 : 1),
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
          // 표와 같은 순서(기존 → 변경)로 보여 준다.
          itemSort: (a, b) => b.datasetIndex - a.datasetIndex,
          callbacks: {
            title: ([item]) => (item ? monthEndText(months[item.dataIndex]!) : ''),
            label: (item) => `${series[item.datasetIndex]!.name} ${formatWon(series[item.datasetIndex]!.values[item.dataIndex]!)}`,
          },
        },
      },
    },
  }
})
</script>

<template>
  <ChartCanvas :config="config" :label="label" @failed="$emit('failed')" />
</template>
