<script setup lang="ts">
// 카테고리 비중 도넛. 조각 하나가 서버 카테고리 하나다(합치지 않는다). chart.js가 들어 있어 필요할 때만 내려받는다.
// 캔버스가 작아 기본 툴팁은 글자가 잘리므로, 가리킨 조각의 순서만 알리고 글자는 쓰는 쪽이 HTML로 보여 준다.
import { ArcElement, Chart, DoughnutController, Tooltip, type ChartConfiguration } from 'chart.js'
import { computed } from 'vue'
import ChartCanvas from './ChartCanvas.vue'
import { prefersReducedMotion, readChartTheme } from './chartTheme'

Chart.register(DoughnutController, ArcElement, Tooltip)

const props = defineProps<{ amounts: readonly number[]; colors: readonly string[]; label: string }>()
const emit = defineEmits<{ failed: []; point: [index: number | null] }>()

const theme = readChartTheme()
const reduced = prefersReducedMotion()

const config = computed<ChartConfiguration<'doughnut'>>(() => ({
  type: 'doughnut',
  data: {
    datasets: [{ data: [...props.amounts], backgroundColor: [...props.colors], borderColor: theme.surface, borderWidth: props.amounts.length > 1 ? 1.5 : 0 }],
  },
  options: {
    responsive: true,
    maintainAspectRatio: false,
    animation: reduced ? false : { duration: 400 },
    cutout: '62%',
    plugins: {
      tooltip: {
        enabled: false,
        external: ({ tooltip }) => emit('point', tooltip.opacity === 0 ? null : (tooltip.dataPoints[0]?.dataIndex ?? null)),
      },
    },
  },
}))
</script>

<template>
  <ChartCanvas :config="config" :label="label" @failed="emit('failed')" />
</template>
