<script setup>
import { computed, defineAsyncComponent, ref } from 'vue'
import { percent, ms, count, paretoPoints, paretoChartOption } from './model'
const Chart = defineAsyncComponent(() => import('./Chart.vue'))
const props = defineProps({stats:Object,groups:Object})
const labels={A:'基础检索',B:'加入记忆',C:'加入技能',D:'开启补查'}
const quality={conditions:'资料匹配',routing:'技能匹配',tools:'工具集合匹配',recallAt8:'前 8 条召回',citations:'必要引文覆盖',unsupported:'存在无支撑主张'}
const costs=ref(false)
const pareto=computed(()=>paretoPoints(props.stats))
const paretoOpt=computed(()=>paretoChartOption(pareto.value))
const hasPareto=computed(()=>pareto.value.some(p=>p.isParetoOptimal!==null))
</script>
<template>
  <section class="panel stack">
    <div class="toolbar">
      <div><h2>四组对照</h2><p class="small muted">每组 {{stats.A.total}} 题 · 从同一批运行读取</p></div>
      <div class="row"><button class="btn" :class="{primary:!costs}" :aria-pressed="!costs" @click="costs=false">回答质量</button>
      <button class="btn" :class="{primary:costs}" :aria-pressed="costs" @click="costs=true">用量与耗时</button></div>
    </div>
    <div class="table-wrap">
      <table>
        <thead><tr><th>指标</th><th v-for="(label,k) in labels" :key="k">
          <a class="text-btn" :href="'#detail/'+groups[k]">{{k}} · {{label}}</a>
        </th></tr></thead>
        <tbody v-if="!costs">
          <tr><td>通过 / 失败 / 待评</td><td v-for="(r,k) in stats" :key="k">{{r.passed}} / {{r.failed}} / {{r.pending}}</td></tr>
          <tr><td>无法判断 / 异常</td><td v-for="(r,k) in stats" :key="k">{{r.unknown}} / {{r.errors}}</td></tr>
          <tr v-for="(label,field) in quality" :key="field">
            <td>{{label}}</td><td v-for="(r,k) in stats" :key="k">
              {{percent(r[field].rate)}} <small v-if="r[field].n" class="muted">{{r[field].n}} 题</small>
            </td>
          </tr>
        </tbody>
        <tbody v-else>
          <tr v-for="(label,field) in {calls:'供应商调用',plans:'模型规划',checks:'补查次数',meanTokens:'平均 Token',p95Ms:'P95 耗时'}" :key="field">
            <td>{{label}}</td><td v-for="(r,k) in stats" :key="k">
              {{field==='p95Ms'?ms(r[field]):count(field==='meanTokens' && r[field]!=null?Math.round(r[field]):r[field])}}
              <small v-if="field==='meanTokens'" class="muted">{{r.tokenSamples}} 题</small>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-if="hasPareto" class="pareto-box stack">
      <div class="toolbar">
        <h3>质量–成本 Pareto 前沿</h3>
        <span class="small muted">
          最优：<b>{{pareto.filter(p=>p.isParetoOptimal).map(p=>p.name).join(' / ') || '—'}}</b>
        </span>
      </div>
      <Chart :option="paretoOpt" :label="pareto.map(p=>p.name+' 通过率 '+percent(p.quality)+'，平均 Token '+count(p.cost!=null?Math.round(p.cost):null)).join('；')"/>
    </div>
    <p class="muted small">{{costs?'各组按逐题最终记录统计。历次重试费用以原批累计和供应商账单为准。':'仅计有标注且可判定的题。横线表示暂无样本。与金标匹配不代表语义正确，请完成双侧盲评。'}}</p>
    <div class="row">
      <a v-for="pair in ['AB','BC','CD','AD']" :key="pair" class="btn" :href="'#compare/'+groups[pair[0]]+'/'+groups[pair[1]]">{{pair[0]}} 与 {{pair[1]}} 对比</a>
    </div>
  </section>
</template>
<style scoped>
table{font-variant-numeric:tabular-nums}
td:not(:first-child),th:not(:first-child){text-align:right}
small{margin-left:4px}
.pareto-box h3{font-size:15px;margin:0}
.pareto-box :deep(.chart){height:230px}
</style>
