<script setup>
import {ref,computed,watch} from 'vue'
import {api} from './api'
import {prefix, filterRows, comparable, statuses,tone,outcomes,funnelStepNames} from './model'
import Experiment from './Experiment.vue'
import Answer from './Answer.vue'
import Judge from './Judge.vue'
import HumanBatches from './HumanBatches.vue'
import Summary from './Summary.vue'
const props=defineProps({run:Object,caseId:String,baseline:String,tags:Object})
const emit=defineEmits(['refresh'])
const comparison=ref(null),judge=ref(null),suggestion=ref('')
const canJudge=computed(()=>comparable(props.run)&&props.run.dataset!=='safety')
const rows=ref([]),error=ref(''),query=ref(''),verdict=ref(''),topic=ref(''),funnelStep=ref('')
const hasFunnelSteps=computed(()=>rows.value.some(r=>r.funnelStep))
const base=computed(()=>prefix+'/runs/'+props.run.id)
const selected=computed(()=>rows.value.find(r=>r.caseId===props.caseId))
const matches=computed(()=>filterRows(rows.value,query.value,verdict.value,topic.value,funnelStep.value)
  .filter(row=>!suggestion.value||judge.value?.items[row.caseId]?.suggestion===suggestion.value))
watch(()=>props.run,async()=>{
 try{const detail=await api(base.value);rows.value=detail.rows;comparison.value=detail.comparison}catch(e){error.value=e.message}
},{immediate:true})
async function action(type){
 try{await api(base.value+'/'+type,{});emit('refresh')}catch(e){error.value=e.message}
}
</script>
<template>
  <div class="toolbar">
    <div><h2>{{run.name}}</h2><span class="small muted">{{run.version}} · {{run.id}}</span></div>
    <div class="row">
      <button v-if="run.status==='RUNNING'" class="btn danger" @click="action('stop')">停止</button>
      <a v-else-if="!run.experimentId && run.mode==='online' && (run.status!=='COMPLETE'||run.summary?.error)" class="btn" :href="'#resume/'+run.id">续跑</a>
      <button class="btn" v-if="comparable(run)" :disabled="baseline===run.id" @click="action('baseline')">{{baseline===run.id?'已设为基线':'设为基线'}}</button>
      <a v-if="comparable(run)" class="btn primary" :href="'#compare/'+(baseline||'')+'/'+run.id">版本对比</a>
      <a :href="base+'/export'" class="btn">导出报告</a>
    </div>
  </div>
  <div class="alert problem" v-if="error">{{error}}</div>
  <a v-if="run.experimentId" class="text-btn" :href="'#detail/'+run.experimentId">返回四组对照 · 本组用量已计入原批次</a>
  <Judge v-if="canJudge && (!caseId||selected)" :run="run" :selected="selected" :tags="tags" @result="judge=$event"/>
  <HumanBatches v-if="canJudge && !caseId && run.mode==='online'" :key="run.id" :run="run" :judge="judge"/>
  <template v-if="selected">
    <a class="text-btn" :href="'#detail/'+run.id">返回全部题目</a>
    <div class="panel stack">
      <div class="row"><span class="num muted">{{selected.caseId}}</span><span>{{selected.topic}}</span></div>
      <h2>{{selected.question}}</h2>
      <p class="muted">预期 · {{outcomes[selected.expectedOutcome]||selected.expectedOutcome||'未提供'}}</p>
      <details v-if="selected.requiredPoints?.length"><summary>评分依据与禁区</summary><p v-for="p in selected.requiredPoints" :key="p">{{p}}</p><p v-for="p in selected.forbiddenTraps" :key="p" class="bad">{{p}}</p></details>
      <div v-if="selected.variant" class="stack">
        <p>{{selected.variant}} 组 · 生效条件 {{Object.values(selected.appliedConditions||{}).join(' / ')||'无'}} · {{selected.followUp?'接续上一题':'独立问题'}}</p>
        <p v-if="selected.scenario?.previousQuestion">上题　{{selected.scenario.previousQuestion}}</p>
        <p>技能 {{selected.skill||'未选择'}} · {{selected.skillApplied?'指引已提交':'未提交指引'}} · 规划 {{selected.planAttempts??0}} 次　{{selected.loopStop}}</p>
        <ul v-if="selected.skillChecks?.length"><li v-for="check in selected.skillChecks" :key="check.tool">{{check.tool}} · {{check.status}}</li></ul>
      </div>
      <Answer :row="selected"/>
    </div>
  </template>
  <template v-else>
    <div v-if="run.matrix" class="row muted small">原批累计 {{run.cumulativeCalls}} 次调用 · {{run.cumulativeTokens}} Tokens（含续跑） · {{run.completed}} / {{run.total}} 次执行</div>
    <Experiment v-if="comparison" :stats="comparison" :groups="run.groups"/>
    <Summary v-else :run="run" :tags="tags"/>
    <details class="panel"><summary>运行指纹与模型配置</summary><pre>{{JSON.stringify(run.fp,null,2)}}</pre></details>
    <section class="panel stack">
      <div class="toolbar"><h2>用例明细 · {{matches.length}}</h2>
        <div class="row">
          <input v-model="query" type="search" aria-label="搜索用例" placeholder="搜索问题或编号"/>
          <select v-model="topic" aria-label="筛选主题"><option value="">全部主题</option><option v-for="t in new Set(rows.map(r=>r.topic))" :key="t">{{t}}</option></select>
          <select v-if="hasFunnelSteps" v-model="funnelStep" aria-label="筛选归因阶段"><option value="">全部归因</option><option v-for="(label,key) in funnelStepNames" :value="key" :key="key">{{label}}</option></select>
          <select v-if="judge" v-model="suggestion" aria-label="筛选自动评审"><option value="">全部建议</option><option v-for="v in Object.keys(judge.counts)" :value="v" :key="v">{{statuses[v]}}</option></select>
          <select v-model="verdict" aria-label="筛选判定"><option value="">全部判定</option><option v-for="v in new Set(rows.map(r=>r.verdict))" :value="v" :key="v">{{statuses[v]}}</option></select>
        </div>
      </div>
      <div class="table-wrap"><table><thead><tr><th>题目</th><th>判定</th><th v-if="judge">自动建议</th><th>排查线索</th></tr></thead>
        <tbody><tr v-for="r in matches" :key="r.caseId"><td class="wrap"><a class="text-btn" :href="'#detail/'+run.id+'/'+r.caseId">{{r.question}}</a><p class="small muted">{{r.caseId}}</p></td><td><span :class="['badge',tone(r.verdict)]">{{statuses[r.verdict]}}</span></td><td v-if="judge">{{statuses[judge.items[r.caseId]?.suggestion]||"—"}}</td><td>{{funnelStepNames[r.funnelStep]||r.cause||'—'}}</td></tr></tbody>
      </table></div>
    </section>
  </template>
</template>
