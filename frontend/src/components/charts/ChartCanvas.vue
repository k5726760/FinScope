<script setup lang="ts" generic="T extends ChartType">
// Chart.js 인스턴스를 만들고 고치고 없애는 유일한 곳(P7_FINAL_UI_SPEC §12.2). 쓰는 쪽이 필요한 구성 요소를 등록한다.
// 인스턴스는 Vue 반응형으로 감싸지 않는다. 만들지 못하면 failed를 알리고, 쓰는 쪽이 같은 값을 표로 보여 준다.
import { Chart, type ChartConfiguration, type ChartType } from 'chart.js'
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { readChartTheme } from './chartTheme'

const props = defineProps<{
  config: ChartConfiguration<T>
  /** 화면 읽기 프로그램에 들려줄 요약 */
  label: string
}>()
const emit = defineEmits<{ failed: [] }>()

const canvas = ref<HTMLCanvasElement | null>(null)
let chart: Chart<T> | null = null

function destroy(): void {
  chart?.destroy()
  chart = null
}

onMounted(() => {
  const el = canvas.value
  try {
    if (!el?.getContext('2d')) throw new Error('canvas')
    chart = new Chart<T>(el, props.config)
  } catch {
    destroy()
    emit('failed')
    return
  }
  // 글꼴이 늦게 오면 축 글자 폭이 달라지므로 한 번 다시 그린다. 그 사이 화면을 떠났으면 하지 않는다.
  void document.fonts?.load(`12px ${readChartTheme().font}`, '0123456789년월만억원−,').then(
    () => chart?.update('none'),
    () => undefined,
  )
})

watch(
  () => props.config,
  (next) => {
    if (!chart) return
    chart.data = next.data
    if (next.options) chart.options = next.options
    chart.update('none')
  },
)

onBeforeUnmount(destroy)
</script>

<template>
  <div class="chart-canvas">
    <canvas ref="canvas" role="img" :aria-label="label"></canvas>
  </div>
</template>

<style scoped>
/* Chart.js는 부모의 크기를 따라간다. 높이는 쓰는 쪽이 정한다. */
.chart-canvas {
  position: relative;
  width: 100%;
  min-width: 0;
  height: 100%;
}

.chart-canvas canvas {
  position: absolute;
  inset: 0;
}
</style>
