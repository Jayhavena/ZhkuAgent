<script setup>
import { computed,ref,watch } from 'vue'
import { api } from './api'
import { rateCounts,prefix,comparable,initialPair,tone,statuses,date,percent,ms,metricNames } from './model'
import Answer from './Answer.vue'
const props=defineProps({runs:Array,baseline:String,candidate:String})
const emit=defineEmits(['started'])
const available=computed(()=>props.runs.filter(comparable))
const initial=initialPair(props.runs,props.baseline,props.candidate)
const before=ref(initial.before),after=ref(initial.after)
const report=ref(null),error=ref(''),filter=ref(''),open=ref(null),answers=ref([]),busy=ref(false)
const categories={REGRESSED:'regressed',IMPROVED:'improved',BOTH_PASS:'bothPass',BOTH_FAIL:'bothFail',EXCLUDED:'excluded'}
const pairs=computed(()=>report.value?.pairs.filter(p=>!filter.value||p.change===filter.value))
let version=0
watch([before,after],async()=>{
  const current=++version
  report.value=null;open.value=null;filter.value='';error.value=''
  if(!before.value||!after.value)return
  try{
    const response=await api(prefix+'/comparisons?'+new URLSearchParams({before:before.value,after:after.value}))
    if(current===version)report.value=response
  }catch(e){if(current===version)error.value=e.message}
},{immediate:true})
async function start(){
  busy.value=true
  try{await api(prefix+'/reviews/start',{before:before.value,after:after.value});emit('started')}
  catch(e){error.value=e.message}finally{busy.value=false}
}
async function detail(pair){
  const current=++version
  open.value=null
  try{
    const rows=await api(prefix+'/comparisons?'+new URLSearchParams({before:before.value,after:after.value,caseId:pair.caseId}))
    if(current===version){answers.value=rows; open.value=pair}
  }catch(e){error.value=e.message}
}
</script>
<template>
  <section class="panel stack">
    <div class="split">
      <label v-for="(role,i) in ['历史基线','候选版本']" :key="role">{{role}}
        <select :value="i?after:before" @change="i ? after=$event.target.value : before=$event.target.value">
          <option disabled value="">选择运行记录</option>
          <option v-for="r in available" :value="r.id" :key="r.id">{{r.name}} · {{date(r.createdAt)}} · {{r.version}}</option>
        </select>
      </label>
    </div>
    <p class="muted small">仅比较相同题集、语料和评分口径的完整运行。历史结果会受时间和模型波动影响。</p>
    <p v-if="!before||!after" class="alert">请选择两次可比的运行，或先完成同一题集的第二次评测。</p>
    <p v-if="error" class="alert problem" role="alert">{{error}}</p>
  </section>
  <template v-if="report">
    <section class="panel stack">
      <div class="toolbar">
        <h2>逐题变化 · 净改善 {{percent(report.net)}}</h2>
        <span class="badge good" v-if="report.reviewed">单人盲评已锁定</span>
        <button v-else class="btn primary" @click="start" :disabled="busy">开始双侧盲评</button>
      </div>
      <small v-if="available.find(r=>r.id===before)?.mode==='demo'" class="warn">模拟示例 · 仅供体验</small>
      <p class="small muted" v-for="(s,i) in [report.summaryBefore,report.summaryAfter]" :key="i">
        {{i?'候选':'基线'}} · 全题通过率 {{percent(s.passRateAll)}}（{{rateCounts(s)[0]}}） · 已评通过率 {{percent(s.passRateJudged)}}（{{rateCounts(s)[1]}}）
      </p>
      <p v-if="available.find(r=>r.id===before)?.mode==='imported_cli'" class="warn small">仅比较导入的同题样本，无法验证两次 CLI 使用了相同语料。</p>
      <div v-if="report.gate" class="alert" :class="{problem:report.reviewed&&!report.gate.passed}">
        <strong>发布门禁 · {{report.gate.passed?'通过':report.reviewed?'未通过':'待锁定'}}</strong>
        <p>新版通过 {{report.gate.passedCases}} / {{report.gate.total}} · 通过率至少 {{report.gate.minimumPassPercent}}% · 零退步 · 零风险标签</p>
        <small>{{report.gate.reasons.join(' · ')}}</small>
      </div>
      <div class="counts">
        <button v-for="(key,code) in categories" :key="key" :aria-pressed="filter===code" @click="filter=filter===code?'':code;open=null">
          {{statuses[code]}}<strong :class="tone(code)">{{report[key]}}</strong>
        </button>
      </div>
      <p class="muted small">净改善按双方均有通过或失败判定的题目计算。待审、无法判定和执行错误单列为未配对。</p>
      <details><summary>对照分层指标</summary>
        <table><thead><tr><th>指标</th><th>基线</th><th>候选</th></tr></thead>
          <tbody><tr v-for="(name,k) in metricNames" :key="k"><td>{{name}}</td><td v-for="s in ['summaryBefore','summaryAfter']" :key="s">{{percent(report[s].metrics[k])}}</td></tr>
            <tr><td>P95</td><td>{{ms(report.summaryBefore.p95Ms)}}</td><td>{{ms(report.summaryAfter.p95Ms)}}</td></tr>
            <tr><td>Tokens</td><td>{{report.summaryBefore.tokens??'—'}}</td><td>{{report.summaryAfter.tokens??'—'}}</td></tr>
          </tbody>
        </table>
      </details>
    </section>
    <section v-if="open" class="stack">
      <div class="toolbar"><h2>{{open.question}}</h2><button class="btn" @click="open=null">返回对比列表</button></div>
      <div class="split"><div class="panel stack" v-for="(row,i) in answers" :key="i"><h2>{{i?'候选版本':'历史基线'}}</h2><Answer :row="row"/></div></div>
    </section>
    <section v-else class="panel table-wrap">
      <table><thead><tr><th>题目 · {{pairs.length}}</th><th>基线</th><th>候选</th><th>变化</th></tr></thead>
        <tbody><tr v-for="p in pairs" :key="p.caseId"><td class="wrap"><button class="text-btn" @click="detail(p)">{{p.question}}</button></td><td>{{statuses[p.before]}}</td><td>{{statuses[p.after]}}</td><td><span :class="['badge',tone(p.change)]">{{statuses[p.change]}}</span></td></tr></tbody>
      </table>
    </section>
  </template>
</template>
<style scoped>
label{display:grid;gap:7px}select{width:100%}.counts{display:grid;grid-template-columns:repeat(auto-fit,minmax(108px,1fr));gap:10px}.counts button{display:grid;gap:4px;border-radius:9px;background:var(--wash);padding:14px}.counts button[aria-pressed=true]{box-shadow:inset 0 0 0 2px var(--teal)}strong{font-size:24px}.text-btn{text-align:left}
</style>
