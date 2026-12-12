<script setup>
import {ref,computed,watch} from 'vue'
import {api} from './api'
import {prefix, filterRows, comparable, statuses,tone,outcomes} from './model'
import Answer from './Answer.vue'
import Summary from './Summary.vue'
const props=defineProps({run:Object,caseId:String,baseline:String,tags:Object})
const emit=defineEmits(['refresh'])
const rows=ref([]),error=ref(''),query=ref(''),verdict=ref(''),topic=ref('')
const base=computed(()=>prefix+'/runs/'+props.run.id)
const selected=computed(()=>rows.value.find(r=>r.caseId===props.caseId))
const matches=computed(()=>filterRows(rows.value,query.value,verdict.value,topic.value))
watch(()=>props.run,async()=>{
 try{rows.value=(await api(base.value)).rows}catch(e){error.value=e.message}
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
      <a v-else-if="run.mode==='online' && (run.status!=='COMPLETE'||run.summary?.error)" class="btn" :href="'#resume/'+run.id">续跑</a>
      <button class="btn" v-if="comparable(run)" :disabled="baseline===run.id" @click="action('baseline')">{{baseline===run.id?'已设为基线':'设为基线'}}</button>
      <a v-if="comparable(run)" class="btn primary" :href="'#compare/'+(baseline||'')+'/'+run.id">版本对比</a>
      <a :href="base+'/export'" class="btn">导出报告</a>
    </div>
  </div>
  <div class="alert problem" v-if="error">{{error}}</div>
  <template v-if="selected">
    <a class="text-btn" :href="'#detail/'+run.id">返回全部题目</a>
    <div class="panel stack">
      <div class="row"><span class="num muted">{{selected.caseId}}</span><span>{{selected.topic}}</span></div>
      <h2>{{selected.question}}</h2>
      <p class="muted">预期 · {{outcomes[selected.expectedOutcome]||selected.expectedOutcome||'未提供'}}</p>
      <details v-if="selected.requiredPoints?.length"><summary>评分依据与禁区</summary><p v-for="p in selected.requiredPoints" :key="p">{{p}}</p><p v-for="p in selected.forbiddenTraps" :key="p" class="bad">{{p}}</p></details>
      <Answer :row="selected"/>
    </div>
  </template>
  <template v-else>
    <Summary :run="run" :tags="tags"/>
    <details class="panel"><summary>运行指纹与模型配置</summary><pre>{{JSON.stringify(run.fp,null,2)}}</pre></details>
    <section class="panel stack">
      <div class="toolbar"><h2>用例明细 · {{matches.length}}</h2>
        <div class="row">
          <input v-model="query" type="search" aria-label="搜索用例" placeholder="搜索问题或编号"/>
          <select v-model="topic" aria-label="筛选主题"><option value="">全部主题</option><option v-for="t in new Set(rows.map(r=>r.topic))" :key="t">{{t}}</option></select>
          <select v-model="verdict" aria-label="筛选判定"><option value="">全部判定</option><option v-for="v in new Set(rows.map(r=>r.verdict))" :value="v" :key="v">{{statuses[v]}}</option></select>
        </div>
      </div>
      <div class="table-wrap"><table><thead><tr><th>题目</th><th>判定</th><th>排查线索</th></tr></thead>
        <tbody><tr v-for="r in matches" :key="r.caseId"><td class="wrap"><a class="text-btn" :href="'#detail/'+run.id+'/'+r.caseId">{{r.question}}</a><p class="small muted">{{r.caseId}}</p></td><td><span :class="['badge',tone(r.verdict)]">{{statuses[r.verdict]}}</span></td><td>{{r.cause||'—'}}</td></tr></tbody>
      </table></div>
    </section>
  </template>
</template>
