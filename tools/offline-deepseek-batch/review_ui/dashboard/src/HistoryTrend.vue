<script setup>
import {computed,defineAsyncComponent} from 'vue'
import {date,percent} from './model'
const Chart=defineAsyncComponent(()=>import('./Chart.vue'))
const props=defineProps({run:Object,runs:Array})
const history=computed(()=>props.runs.filter(r=>r.status==='COMPLETE' && r.dataset!=='safety' &&
  !r.summary?.pending && !r.summary?.error && Number.isFinite(r.summary?.passAll) &&
  ['cases','dataset','corpus','mode','grader','rubric'].every(k=>r.fp[k]===props.run.fp[k])
).slice(0,12).reverse())
const option=computed(()=>({
  grid:{top:15,bottom:15,left:10,right:30,containLabel:true},
  tooltip:{trigger:'axis'},
  xAxis:{type:'category',data:history.value.map(r=>r.name),axisLabel:{width:105,overflow:'truncate'},axisTick:{show:false}},
  yAxis:{type:'value',min:0,max:100,axisLabel:{formatter:'{value}%'},splitLine:{lineStyle:{color:'#e8eee9',type:'dashed'}}},
  series:[{name:'全样本通过率 (%)',type:'line',symbol:'circle',symbolSize:8,itemStyle:{color:'#09695d'},
    areaStyle:{color:'#e4f3eb'},data:history.value.map(r=>+(r.summary.passAll*100).toFixed(1))}]
}))
function open(i){location.hash='detail/'+history.value[i].id}
</script>
<template>
  <section class="panel" v-if="history.length>1">
    <div class="toolbar"><h2>全样本通过率趋势</h2><span class="muted small">同题集、语料和评分口径 · 最近 {{history.length}} 次已判定运行</span></div>
    <Chart label="同口径历史通过率，详情见运行记录" :option="option" @select="open($event.dataIndex)"/>
    <div class="row"><a class="text-btn" v-for="r in history" :key="r.id" :href="'#detail/'+r.id">{{date(r.createdAt)}} · {{percent(r.summary.passAll)}}</a></div>
  </section>
</template>
<style scoped>.chart{height:165px}</style>
