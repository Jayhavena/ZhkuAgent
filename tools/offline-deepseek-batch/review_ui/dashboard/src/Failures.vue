<script setup>
import {ref,computed,onMounted} from 'vue'
import {api} from './api'
import {prefix, statuses,tone} from './model'
const props=defineProps({runs:Array,tags:Object})
const emit=defineEmits(['saved'])
const entries=ref([]),error=ref(''),selected=ref(''),state=ref(''),message=ref('')
async function load(){
  try{entries.value=(await api(prefix+'/failures')).items.reverse().map(row=>({...row,alreadyEnrolled:row.enrolled}))}catch(e){error.value=e.message}
}
onMounted(load)
const visible=computed(()=>entries.value.filter(i=>(!selected.value||selected.value===i.runId)&&(!state.value||state.value===i.state)))
async function save(row) {
  try{
    error.value=''
    const {runId,caseId,rootCause,fix,state,enrolled}=row
    await api(prefix+'/failures',{runId,caseId,rootCause,fix,state,enrolled})
    message.value='已保存记录 · '+caseId
    await load()
    emit('saved')
  }catch(e){error.value=e.message}
}
</script>
<template>
  <section class="panel stack">
    <div class="toolbar">
      <h2>{{visible.length}} 条待查与历史记录</h2>
      <div class="row">
        <select v-model="selected" aria-label="筛选运行"><option value="">所有运行</option><option v-for="r in runs" :value="r.id" :key="r.id">{{r.name}}</option></select>
        <select v-model="state" aria-label="筛选修复状态"><option value="">全部状态</option><option v-for="s in ['OPEN','FIXED','VERIFIED']" :value="s" :key="s">{{statuses[s]}}</option></select>
        <a class="btn" href="#launch/regression">运行回归集</a>
      </div>
    </div>
    <p class="muted">已确认根因的开发集失败题和线上点踩可加入回归。修复后，新回归任务通过双侧盲评时自动标记为回归通过。</p>
    <p v-if="message" class="good" role="status">{{message}}</p><p v-if="error" class="alert problem" role="alert">{{error}}</p>
  </section>
  <div v-if="!visible.length" class="empty">当前没有符合条件的错题</div>
  <details v-for="row in visible" :key="row.runId+row.caseId" class="panel">
    <summary><span :class="['badge',tone(row.verdict)]">{{statuses[row.verdict]}}</span>　<b>{{row.question}}</b>
      <p class="small">{{row.runName}} · {{row.cause}} · {{statuses[row.state]}}</p></summary>
    <div class="stack">
      <div class="row"><span v-for="t in row.tags" :key="t" class="badge bad">{{tags[t]}}</span><a class="text-btn" :href="'#detail/'+row.runId+'/'+row.caseId">查看链路与原文</a></div>
      <p>{{row.answer}}</p>
      <div class="split"><label>确认根因<textarea :disabled="row.state==='VERIFIED'" maxlength="500" v-model="row.rootCause"/></label><label>修复说明<textarea :disabled="row.state==='VERIFIED'" maxlength="500" v-model="row.fix"/></label></div>
      <div class="row" v-if="row.state!=='VERIFIED'">
        <select v-model="row.state" aria-label="处理状态"><option value="OPEN">待修复</option><option value="FIXED">已修复</option></select>
        <label v-if="runs.some(r=>r.id===row.runId && (r.mode==='imported_feedback'||(r.dataset==='dev' && row.verdict==='FAIL')))"><input type="checkbox" :disabled="row.alreadyEnrolled" v-model="row.enrolled"/>永久加入回归集</label>
        <button class="btn primary" @click="save(row)">保存记录</button>
      </div>
    </div>
  </details>
</template>
<style scoped>
summary b{color:var(--ink);font-size:14px}summary p{margin-top:10px}textarea{width:100%;display:block;margin-top:6px}details>.stack{margin-top:18px}
</style>
