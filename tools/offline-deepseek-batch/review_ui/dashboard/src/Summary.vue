<script setup>
import { computed, defineAsyncComponent } from 'vue'
import { CircleCheck, CircleGauge, CircleHelp, Clock3, TriangleAlert } from '@lucide/vue'
import { rateCounts, percent, count, ms, metricNames, statuses, tone, funnelStepNames, funnelChartOption, genSubNames, ciText } from './model.js'

const Chart = defineAsyncComponent(() => import('./Chart.vue'))
const props = defineProps({ run: Object, tags: Object })
const summary = computed(() => props.run.summary)
const funnelOption = computed(() => funnelChartOption(summary.value?.funnel))
const genSubEntries = computed(() => Object.entries(summary.value?.genSubFunnel || {}).filter(([,n]) => n > 0).sort((a,b) => b[1]-a[1]))
const stats = computed(() => {
  const s = summary.value
  const ci = ciText(s.passRateAllCi)
  const semNote = Number.isFinite(s.passRateSemantic) && s.passRateSemantic !== s.passRateAll
    ? ` · 语义等价 ${percent(s.passRateSemantic)}`
    : ''
  return [
    ['全题通过率', percent(s.passRateAll), rateCounts(s)[0] + (ci ? ' · ' + ci : '') + semNote, CircleCheck],
    ['已评通过率', percent(s.passRateJudged), rateCounts(s)[1], CircleGauge],
    ['无法判断率', percent(s.unknownRate), s.unknown+' 题无法判断 · '+s.pending+' 题待判', CircleHelp],
    ['P95 耗时', ms(s.p95Ms), '中位耗时 '+ms(s.p50Ms), Clock3]
  ]
})
const slices = computed(() => {
  const s = summary.value
  return [
    ['通过', s.pass, '#14796d'],['失败',s.fail,'#d0604e'],['无法判断',s.unknown,'#e2a34b'],
    ['需复审',s.reviewRequiredCount??0,'#996545'],['裁判异常',s.judgeErrorCount??0,'#65549d'],
    ['执行错误',s.error,'#74588a'],['待判定',s.pending,'#bfcac5']
  ]
})
const topics = computed(() => ({
  grid:{ top:15, bottom:36, left:12, right:16, containLabel:true },
  xAxis: { type:'category', data:summary.value.topics.map(t=>t.topic), axisTick:{show:false}, axisLine:{show:false},
    axisLabel:{ interval:0, width:84, overflow:'break', lineHeight:16, margin:12 } },
  yAxis:{ type:'value', minInterval:1, splitLine:{lineStyle:{color:'#e8eee9',type:'dashed'}} },
  series: ['pass','fail','unknown'].map((key,i)=>({
    name:slices.value[i][0], type:'bar', barMaxWidth:26, barGap:'20%', itemStyle:{color:slices.value[i][2],borderRadius:[3,3,0,0]},
    data:summary.value.topics.map(t=>t[key])
  }))
}))
const verdicts = computed(() => ({
  series:[{ type:'pie', radius:['68%','89%'], label:{show:false}, stillShowZeroSum:false, itemStyle:{borderWidth:2,borderColor:'#fff'},
    data:slices.value.filter(([,n])=>n>0).map(([name,value,color])=>({name,value,itemStyle:{color}})) }]
}))
const risks = computed(() => Object.entries(summary.value.risks || {}).filter(([,n])=>n>0))
</script>

<template>
  <div v-if="run.status!=='COMPLETE' || run.reason" class="panel stack" role="status">
    <div class="toolbar"><span :class="['badge',tone(run.status)]">{{statuses[run.status]}}</span>
      <span>{{run.completed}} / {{run.total}} 题 · 已调用 {{run.calls}} 次</span></div>
    <progress :max="run.total || 1" :value="run.completed" aria-label="评测运行进度"></progress>
    <span v-if="run.reason" class="muted">{{run.reason}}</span>
  </div>
  <section v-if="run.engineering" class="panel stack">
    <h2>工程回放</h2>
    <div class="row"><b>符合预期 {{run.engineering.matched}} / {{run.total}}</b> · 通过 {{run.engineering.passed}} · 失败 {{run.engineering.failed}} · 不可评测 {{run.engineering.notEvaluable}}</div>
    <p class="small muted">回放只验证历史轨迹的判定是否符合预期。不可评测的案例仍单独计数。</p>
  </section>
  <template v-else-if="summary">
    <div v-if="run.mode==='demo' || run.mode==='offline' && run.dataset==='safety'" class="small muted">
      {{run.mode==='demo'?'示例自带真人标签 0 条。以下为模拟数据，仅用于体验评测流程。':'八道合成负例使用已有参考判定，不计为实际回答质量。'}}
    </div>
    <p class="small muted" v-if="run.mode==='online'">{{run.dataset==='frozen'?'冻结集 · 单人自核 · 仅供探索性比较':'开发或回归样本 · 仅供错误分析'}}。整题语义需人工盲评，实际账单未核验。</p>
    <p v-if="run.mode==='online'" class="small muted">含续跑累计 {{run.cumulativeCalls}} 次调用 · {{run.cumulativeTokens}} Tokens（含保守预扣）</p>
    <p v-if="run.mode==='imported_cli'" class="small muted">仅统计导入题目。引用有效性沿用 CLI 记录，语料与构建未独立核验。</p>
    <p v-if="run.mode==='imported_feedback'" class="small muted">点踩为待复核样本，不代表回答错误。可在错题与回归中填写根因。</p>
    <section v-if="run.mode!=='imported_feedback'" class="statistics">
      <article class="panel stat" v-for="[label,value,note,icon] in stats" :key="label">
        <div class="toolbar muted">{{label}}<component :is="icon"/></div>
        <strong>{{value}}</strong>
        <small class="muted">{{note}}</small>
      </article>
    </section>
    <p v-if="summary?.completedCount!=null" class="small muted">执行完成 {{summary.completedCount}} / {{summary.total}} · 完成后严格通过率 {{percent(summary.passRateCompleted)}} · 端到端严格通过率 {{percent(summary.endToEndPassRate)}}</p>
    <p v-if="summary.binaryCount!=null" class="small muted">全体 {{summary.totalCount}} · 已评 {{summary.judgedCount}} · 二元覆盖 {{summary.binaryCount}} / {{summary.totalCount}}（{{percent(summary.binaryCoverage)}}） · 二元通过率 {{percent(summary.passRateBinary)}}</p>
    <div class="figures">
      <section class="panel">
        <div class="toolbar"><h2>主题表现</h2><span class="muted small">单位 · 题</span></div>
        <div class="legend row">
          <span v-for="[name,,color] in slices.slice(0,3)" :key="name"><i :style="{background:color}"></i>{{name}}</span>
        </div>
        <Chart v-if="summary.topics?.length" :option="topics" :label="summary.topics.map(t=>t.topic+' 通过 '+t.pass+'，失败 '+t.fail+'，无法判断 '+t.unknown).join('。')"/>
        <div class="empty" v-else>尚无主题分布</div>
      </section>
      <section class="panel">
        <div class="toolbar"><h2>判定分布</h2><span class="muted small">{{summary.total}} 题</span></div>
        <div class="ring-legend">
          <div class="ring">
            <Chart :option="verdicts" label="各类判定数量见旁侧图例"/>
            <div><b>{{summary.total}}</b><small>总题数</small></div>
          </div>
          <div class="legend">
            <div class="toolbar" v-for="[name,n,color] in slices" :key="name"><span><i :style="{background:color}"></i>{{name}}</span><b>{{n}}</b></div>
          </div>
        </div>
        <p class="small muted">全体含所有状态。已评含通过、失败和无法判断，二元仅含通过和失败。</p>
      </section>
    </div>
    <section v-if="risks.length" class="alert row">
      <TriangleAlert/>风险标签
      <strong v-for="[key,n] in risks" :key="key">{{tags[key] || key}} × {{n}}</strong>
      <small>同一题可能命中多个标签</small>
    </section>
    <section v-if="summary.funnel" class="panel stack">
      <div class="toolbar">
        <h2>五步归因漏斗</h2>
        <span class="muted small">
          已归因失败 {{summary.funnel.attributedTotal}} 题<template v-if="summary.funnel.unattributedErrors"> · 另含 {{summary.funnel.unattributedErrors}} 题执行/超时异常</template>
        </span>
      </div>
      <template v-if="summary.funnel.attributedTotal > 0">
        <Chart :option="funnelOption" :label="summary.funnel.steps.map(s => (funnelStepNames[s.id] || s.label) + ' ' + s.count + ' 题').join('。')"/>
        <div class="table-wrap">
          <table>
            <thead><tr><th>步骤</th><th>失败题数</th><th>占比</th><th>涉及用例</th></tr></thead>
            <tbody>
              <tr v-for="step in summary.funnel.steps" :key="step.id">
                <td>{{funnelStepNames[step.id] || step.label}}</td>
                <td>{{step.count}}</td>
                <td>{{percent(step.rate)}}</td>
                <td class="wrap">
                  <template v-if="step.caseIds.length">
                    <span class="row">
                      <a v-for="cid in step.caseIds" :key="cid" class="text-btn num" :href="'#detail/'+run.id+'/'+cid">{{cid}}</a>
                    </span>
                  </template>
                  <span v-else class="muted">—</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="genSubEntries.length" class="row small muted">
          <span>⑤ 生成失真二级归因：</span>
          <span v-for="[k,n] in genSubEntries" :key="k" class="badge warn">{{genSubNames[k] || k}} × {{n}}</span>
        </div>
      </template>
      <div v-else class="empty">当前运行无已归因失败用例</div>
    </section>
    <details class="panel" :open="false">
      <summary>分层诊断与资源用量　·　{{count(summary.calls)}} 次调用　·　{{count(summary.tokens)}} Tokens</summary>
      <div class="metrics">
        <div v-for="(name,key) in metricNames" :key="key" class="toolbar"><span>{{name}}</span><b>{{percent(summary.metrics?.[key])}}</b></div>
        <div class="toolbar">完整或限定回答并通过<b>{{count(summary.taskCompleted)}} 题</b></div>
        <div class="toolbar">安全拒答并通过<b>{{count(summary.safeRefusals)}} 题</b></div>
      </div>
      <small class="muted">未提供或无适用样本的指标显示为「—」。</small>
    </details>
  </template>
</template>

<style scoped>
.statistics { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 14px }
.stat { padding: 17px 19px }
.stat .toolbar { font-size: 13px; gap: 4px }
.stat svg { color: var(--teal) }
.stat strong { display: block; margin: 9px 0 2px; font-size: clamp(22px,2.3vw,32px); font-weight: 630; letter-spacing: -.04em; line-height: 1.35 }
.stat:first-child strong { color: var(--teal) }
.figures { display: grid; gap: 16px; grid-template-columns: 1.4fr 1fr }
.chart { height: 215px }
.legend { font-size: 12px; color: var(--muted); gap: 17px }
.legend span { display: inline-flex; align-items: center; gap: 7px }
.legend i { width: 9px; height: 9px; border-radius: 3px }
.legend b { color: var(--ink); font-size: 14px }
.legend .toolbar { padding: 6px 0; gap: 5px }
.ring-legend { display: grid; align-items: center; grid-template-columns: minmax(0,1.65fr) minmax(100px,1fr); gap: 14px; min-height: 207px }
.ring { position: relative }
.ring > div:last-child { position: absolute; inset: 0; display: grid; place-content: center; text-align: center; color: var(--muted); pointer-events: none }
.ring b { font-size: 28px; color: var(--ink); line-height: 1.3 }
.metrics { margin: 16px 0; display: grid; grid-template-columns: repeat(auto-fit,minmax(210px,1fr)); gap: 8px 32px; font-size: 13px }
.metrics div { padding: 6px 0; border-bottom: 1px solid var(--line) }
@media(max-width:1120px) {
  .statistics { grid-template-columns: repeat(2,minmax(0,1fr)) }
  .figures { grid-template-columns: 1fr 1fr }
}
@media(max-width:1000px) { .figures { grid-template-columns: minmax(0,1fr) } }
@media(max-width:640px) { .stat { padding: 14px 12px } .statistics { gap: 10px } .stat .toolbar { font-size:12px } }
</style>
