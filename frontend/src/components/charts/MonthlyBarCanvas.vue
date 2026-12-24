<script setup lang="ts">
// 월별 금액 막대 차트. 0원에서 시작한다. chart.js가 들어 있어 필요할 때만 내려받는다.
import { BarController, BarElement, CategoryScale, Chart, LinearScale, Tooltip, type ChartConfiguration, type Plugin } from 'chart.js'
import { computed } from 'vue'
import { formatWon } from '@/utils/format'
import ChartCanvas from './ChartCanvas.vue'
import { monthAxisLabels } from './balancePoints'
import { prefersReducedMotion, readChartTheme, withAlpha } from './chartTheme'
import { moneyAxis } from './moneyTicks'

Chart.register(BarController, BarElement, CategoryScale, LinearScale, Tooltip)

export interface MonthBar {
  month: string
  /** 툴팁 제목 */
  name: string
  amount: number
  /** 아직 끝나지 않은 달: 옅은 바탕에 점선 테두리 */
  partial: boolean
}
const props = defineProps<{ bars: readonly MonthBar[]; label: string }>()
defineEmits<{ failed: [] }>()

const theme = readChartTheme()
const reduced = prefersReducedMotion()

/** Chart.js 막대에는 점선 테두리가 없어 끝나지 않은 달만 직접 그린다. */
const dashedPartial: Plugin<'bar'> = {
  id: 'dashedPartial',
  afterDatasetsDraw(chart) {
    chart.getDatasetMeta(0).data.forEach((bar, i) => {
      if (!props.bars[i]?.partial) return
      const { x, y, base, width } = bar.getProps(['x', 'y', 'base', 'width'] as never[]) as unknown as { x: number; y: number; base: number; width: number }
      if (base - y < 2) return
      const { ctx } = chart
      ctx.save()
      ctx.strokeStyle = theme.line
      ctx.lineWidth = 1.5
      ctx.setLineDash([4, 3])
      ctx.strokeRect(x - width / 2 + 0.75, y + 0.75, width - 1.5, base - y - 0.75)
      ctx.restore()
    })
  },
}

const config = computed<ChartConfiguration<'bar'>>(() => {
  const amounts = props.bars.map((b) => b.amount)
  const axis = moneyAxis([0, ...amounts])
  return {
    type: 'bar',
    data: {
      labels: monthAxisLabels(props.bars),
      datasets: [
        {
          data: amounts,
          backgroundColor: props.bars.map((b) => (b.partial ? withAlpha(theme.line, 0.12) : theme.line)),
          hoverBackgroundColor: props.bars.map((b) => (b.partial ? withAlpha(theme.line, 0.24) : theme.line)),
          categoryPercentage: 0.8,
          barPercentage: 0.7,
          maxBarThickness: 44,
        },
      ],
    },
    options: {
      responsive: true,
      maintainAspectRatio: false,
      animation: reduced ? false : { duration: 400 },
      layout: { padding: { top: 8, right: 4 } },
      interaction: { mode: 'index', intersect: false },
      font: { family: theme.font, size: 12 },
      scales: {
        x: {
          grid: { display: false },
          border: { display: false },
          // 좁으면 글자가 맞붙지 않게 한 달씩 건너뛴다. 막대와 툴팁·표는 모든 달을 보여 준다.
          ticks: { autoSkip: true, autoSkipPadding: 4, maxRotation: 0, color: theme.muted, padding: 4 },
        },
        y: {
          min: axis.min,
          max: axis.max,
          afterBuildTicks: (scale) => {
            scale.ticks = axis.ticks.map((value) => ({ value }))
          },
          border: { display: false },
          grid: { drawTicks: false, color: theme.grid },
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
            title: ([item]) => (item ? props.bars[item.dataIndex]!.name : ''),
            label: (item) => formatWon(amounts[item.dataIndex]!),
          },
        },
      },
    },
    plugins: [dashedPartial],
  }
})
</script>

<template>
  <ChartCanvas :config="config" :label="label" @failed="$emit('failed')" />
</template>
