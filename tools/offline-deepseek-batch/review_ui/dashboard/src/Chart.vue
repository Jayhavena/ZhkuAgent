<script setup>
import { onMounted, onBeforeUnmount, watch, ref } from 'vue'
import { init, use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { BarChart, PieChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'

use([CanvasRenderer, BarChart, PieChart, LineChart, GridComponent, TooltipComponent, LegendComponent])

const props = defineProps({ label: String, option: Object })
const emit = defineEmits(['select'])
const el = ref(null)
let chart
let observer
function paint() {
  chart?.setOption({
    animation: !window.matchMedia('(prefers-reduced-motion: reduce)').matches,
    animationDuration: 290,
    textStyle: { fontFamily: getComputedStyle(el.value).fontFamily, color: '#566664' },
    tooltip: { renderMode: 'richText', confine: true },
    ...props.option
  }, true)
}
onMounted(() => {
  chart = init(el.value)
  chart.on('click', event => emit('select', event))
  observer = new ResizeObserver(() => chart.resize())
  observer.observe(el.value)
  paint()
})
watch(() => props.option, paint)
onBeforeUnmount(() => { observer?.disconnect(); chart?.dispose() })
</script>
<template>
  <div class="chart" ref="el" role="img" :aria-label="label"></div>
</template>
