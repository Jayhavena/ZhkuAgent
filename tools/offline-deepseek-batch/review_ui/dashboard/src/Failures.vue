<script setup>
import {ref,computed,onMounted} from 'vue'
import {api} from './api'
import {prefix, statuses,tone,outcomes} from './model'
const props=defineProps({runs:Array,tags:Object})
const emit=defineEmits(['saved'])
const entries=ref([]),error=ref(''),selected=ref(''),state=ref(''),message=ref('')
const cause=ref('')
const causes=computed(()=>[...new Set(entries.value.filter(i=>i.feedback).map(i=>i.cause))])
function edit(row){
  const gold=row.gold || {}
  return {...row, alreadyEnrolled:row.enrolled, expected:gold.expectedOutcome||'',
    points:(gold.requiredPoints||[]).join('\n'), anchors:(gold.anchorKeys||[]).join('\n'),
    scenario:{...gold.scenario}}
}
async function load(){
  try{entries.value=(await api(prefix+'/failures')).items.reverse().map(edit)}catch(e){error.value=e.message}
}
onMounted(load)
const visible=computed(()=>entries.value.filter(i=>(!cause.value||i.feedback&&cause.value===i.cause)&&(!selected.value||selected.value===i.runId)&&(!state.value||state.value===i.state)))
async function save(row) {
  try{
    error.value=''
    const {runId,caseId,rootCause,fix,state,enrolled}=row
    const lines=value=>value.split('\n').map(s=>s.trim()).filter(Boolean)
    const payload={runId,caseId,rootCause,fix,state,enrolled}
    if(row.feedback && enrolled && !row.alreadyEnrolled){
      payload.gold={expectedOutcome:row.expected,requiredPoints:lines(row.points),anchorKeys:lines(row.anchors),
        scenario:Object.fromEntries(Object.entries(row.scenario).filter(([,value])=>value?.trim()))}
    }
    await api(prefix+'/failures',payload)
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
        <select v-if="causes.length" v-model="cause" aria-label="筛选反馈线索"><option value="">全部线索</option><option v-for="c in causes" :key="c">{{c}}</option></select>
        <select v-model="state" aria-label="筛选修复状态"><option value="">全部状态</option><option v-for="s in ['OPEN','FIXED','VERIFIED']" :value="s" :key="s">{{statuses[s]}}</option></select>
        <a class="btn" href="#launch/regression">运行回归集</a>
      </div>
    </div>
    <p class="muted">先确认根因并入集，运行一次回归作为基线。记录修复后再运行，锁定双侧盲评，基线失败且新版通过的题目将自动标为回归通过。</p>
    <p v-if="message" class="good" role="status">{{message}}</p><p v-if="error" class="alert problem" role="alert">{{error}}</p>
  </section>
  <div v-if="!visible.length" class="empty">当前没有符合条件的错题</div>
  <details v-for="row in visible" :key="row.runId+row.caseId" class="panel">
    <summary><span :class="['badge',tone(row.verdict)]">{{statuses[row.verdict]}}</span>　<b>{{row.question}}</b>
      <p class="small">{{row.runName}} · {{row.cause}} · {{statuses[row.state]}}</p></summary>
    <div class="stack">
      <div class="row"><span v-for="t in row.tags" :key="t" class="badge bad">{{tags[t]}}</span><a class="text-btn" :href="'#detail/'+row.runId+'/'+row.caseId">查看链路与原文</a></div>
      <div v-if="row.feedback" class="alert">
        <strong>排查线索 · {{row.cause}}</strong>
        <p>{{row.diagnosis?.basis || '历史反馈待复核'}}</p>
        <small>Trace ID　{{row.feedback.traceId}} · {{row.feedback.reason}}</small>
      </div>
      <p>{{row.answer}}</p>
      <p v-if="row.needsGold" class="muted">此历史反馈缺少金标，请补充金标后重新加入回归集。</p>
      <p v-if="row.verifiedBy" class="good">已验证 · 基线 {{row.baseline}} → 新版 {{row.verifiedBy}}</p>
      <div class="split"><label>确认根因<textarea :disabled="row.state==='VERIFIED'" maxlength="500" v-model="row.rootCause"/></label><label>修复说明<textarea :disabled="row.state==='VERIFIED'" maxlength="500" v-model="row.fix"/></label></div>
      <fieldset class="stack" v-if="row.feedback && row.enrolled" :disabled="row.alreadyEnrolled">
        <legend>回归金标{{row.alreadyEnrolled?' · 已锁定':''}}</legend>
        <p class="muted">仅填脱敏的复现条件。默认运行 D 组，按需启用记忆、技能和补查。核验要点仅供评审查看。</p>
        <label>预期终态
          <select v-model="row.expected"><option value="">请选择</option><option v-for="(label,key) in outcomes" :value="key" :key="key">{{label}}</option></select>
        </label>
        <div class="split">
          <label>核验要点<textarea v-model="row.points" placeholder="每行一条，至少一条"/></label>
          <label>已核验条款编号（选填）<textarea v-model="row.anchors" placeholder="开发集中的条款编号，每行一个"/></label>
        </div>
        <div class="row">
          <label>入学年级 <input v-model.trim="row.scenario.cohort" maxlength="4" placeholder="如 2025" size="6"/></label>
          <label>培养层次 <select v-model="row.scenario.educationLevel"><option :value="undefined">不指定</option><option value="UNDERGRADUATE">本科</option><option value="UPGRADE">专升本</option><option value="GRADUATE">研究生</option></select></label>
          <label>技能 <input v-model.trim="row.scenario.skill" placeholder="auto、off 或技能 ID"/></label>
        </div>
        <label>上一题（选填）<textarea v-model.trim="row.scenario.previousQuestion" maxlength="2048" placeholder="复现追问时填写"/></label>
      </fieldset>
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
fieldset{border:1px solid var(--line);border-radius:10px;padding:16px;min-width:0}legend{font-weight:600;padding:0 6px}input{max-width:100%}.alert,.good{overflow-wrap:anywhere}
</style>
