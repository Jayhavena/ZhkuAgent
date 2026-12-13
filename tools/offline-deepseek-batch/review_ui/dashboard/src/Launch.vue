<script setup>
import { ref, computed, watch } from 'vue'
import example from '../../experiment-example.jsonl?raw'
import { api } from './api'
import { prefix, budgetBody } from './model'
const props = defineProps({ datasets:Array, datasetId:String, resume:Object })
const emit = defineEmits(['launched'])
const id = ref(props.resume?.dataset || props.datasetId || 'replay')
const dataset = computed(() => props.datasets.find(d=>d.id===id.value))
const online = computed(()=>dataset.value?.modes.includes('online'))
const budget = ref(props.resume?.maxCalls || 160)
const tokens = ref(props.resume?.maxTokens ?? '')
const seconds = ref(props.resume?.seconds || 1800)
const matrix = ref(!!props.resume?.matrix)
const source = ref('')
const name = ref(props.resume?.name || '')
const topic = ref(props.resume?.topic || '')
const check = ref(null), error = ref(''), busy = ref(false), confirm = ref(false)
watch(id,()=>{ topic.value=''; matrix.value=false; source.value='' })
watch([id,budget,tokens,seconds,name,topic,matrix,source],()=>{check.value=null;confirm.value=false;error.value=''})
async function importQuestions(event) {
  const file=event.target.files[0]
  if(!file)return
  busy.value=true
  error.value=''
  check.value=null
  confirm.value=false
  try {
    if(file.size>800000)throw Error('题目文件过大，请拆分为不超过 50 题的批次')
    const text=await file.text()
    if(!text.trim())throw Error('题目文件为空')
    source.value=text
  }catch(e){error.value=e.message}
  finally{busy.value=false;event.target.value=''}
}
async function submit() {
  busy.value = true
  error.value = ''
  try {
    if (!check.value?.ready) {
      const limits = budgetBody(budget.value,seconds.value,tokens.value)
      const report = props.resume ? await api(prefix+'/runs/'+props.resume.id+'/resume',limits) :
        await api(prefix+'/runs/preflight',{dataset:id.value,name:name.value,mode:dataset.value.modes[0],topic:topic.value,...limits,
          ...(matrix.value ? {matrix:true, ...(source.value.trim() ? {source:source.value} : {})} : {})})
      check.value=report
      if (!report.ready) error.value=report.errors.join(' · ')
    } else {
      const job = await api(prefix+'/runs',{token:check.value.token,confirmOnline:confirm.value})
      emit('launched',job.id)
    }
  } catch(e){ error.value=e.message; check.value=null;confirm.value=false }
  finally {busy.value=false}
}
const kind=ref('bad-cases'), externalSet=ref('dev'), label=ref(''), files=ref([]), importError=ref('')
async function importRun(){
  busy.value=true
  importError.value=''
  try {
    const list=Array.from(files.value)
    const file=list.find(f=>f.name.endsWith('.jsonl'))
    const summary=list.find(f=>f.name==='summary.json')
    if(!file || list.filter(f=>f.name.endsWith('.jsonl')).length!==1) throw Error('请选择一份 JSONL 文件')
    const data={jsonl:await file.text(),label:label.value}
    if(kind.value==='cli-run'){
      data.dataset=externalSet.value
      if(summary) data.summary=await summary.text()
    }
    const job=await api(prefix+'/imports/'+kind.value,data)
    emit('launched',job.id)
  } catch(e){importError.value=e.message} finally{busy.value=false}
}
</script>
<template>
  <form class="panel stack" @submit.prevent="submit">
    <fieldset class="stack" :disabled="!!resume || busy">
      <label>评测集<select v-model="id"><option v-for="d in datasets" :value="d.id" :key="d.id">{{d.title}} · {{d.count}} 题</option></select></label>
      <p class="muted">{{dataset?.description}}</p>
      <label v-if="dataset?.topics.length">主题<select v-model="topic"><option value="">全部主题</option><option v-for="t in dataset.topics" :key="t">{{t}}</option></select></label>
      <template v-if="id==='dev'">
        <label class="row"><input v-model="matrix" type="checkbox"/>四组对照实验</label>
        <div v-if="matrix" class="matrix">
          <strong>每题执行四次，共享下方预算</strong>
          <small>达到 80% 后暂停。若要比较有缓存和无缓存的成本，请分开运行。</small>
          <p>A 基础检索　B 加入记忆　C 加入技能　D 开启补查</p>
          <template v-if="!resume">
            <label>自定义脱敏题目（可选）
              <textarea v-model="source" rows="4" placeholder="每行一个 JSON 对象，最多 50 题。留空使用 20 道开发题。"></textarea>
            </label>
            <small>默认资料为 2025 级、全日制本科，技能自动匹配。自定义题以各题的 scenario 为准。请先取得同意并去除个人信息。</small>
            <label>从文件读取<input type="file" accept=".jsonl" @change="importQuestions"/></label>
            <button class="text-btn" type="button" v-if="!source" @click="source=example">填入两道示例题</button>
          </template>
        </div>
      </template>
      <label>运行名称<input v-model.trim="name" maxlength="80" :placeholder="dataset?.title"/></label>
    </fieldset>
    <fieldset class="stack" :disabled="busy" v-if="online">
      <div class="split">
        <label>供应商调用上限（次）<input type="number" v-model.number="budget" required min="1" max="500"/></label>
        <label>时限（秒）<input type="number" v-model.number="seconds" required min="30" max="14400"/></label>
      </div>
      <label>对话 Token 上限（可选）<input type="number" min="1" max="9007199254740991" v-model.number="tokens" placeholder="留空沿用环境配置"/></label>
    </fieldset>
    <p v-if="dataset?.id==='replay'" class="muted small">检测到已构建的 Java 评测入口时会重新判定，否则读取仓库中的历史报告。</p>
    <p v-if="resume" class="alert">已累计 {{resume.cumulativeCalls}} 次调用、{{resume.cumulativeTokens}} Tokens。已完成的回答将保留。新运行只执行剩余题目与异常题，重新计量预算。</p>
    <p :class="online?'alert':'good'">{{ online?'在线预检只读数据库。启动后向 DashScope 发送问题和资料片段，向量、重排、生成及重试均消耗预算，达到 80% 后停止派发新题。':'离线运行，无需密钥，不调用模型。'}}</p>
    <div v-if="check?.ready" class="stack">
      <strong>预检通过 · {{check.total}} {{matrix ? "次待执行" : "题"}} · {{check.version}}</strong>
      <div v-if="online" class="row"><span class="badge" v-for="(value,k) in check.models" :key="k">{{k}} · {{value}}</span></div>
      <label class="row" v-if="online"><input type="checkbox" v-model="confirm"/>确认本次付费调用上限 {{check.maxCalls}} 次，时限 {{check.seconds}} 秒，对话 Token 上限 {{check.maxTokens??"未设置"}}</label>
    </div>
    <p v-if="error" class="alert problem" role="alert">{{error}}</p>
    <div class="row"><button class="btn primary" :disabled="!dataset?.count||busy||(check?.ready&&online&&!confirm)">{{busy?'处理中…':check?.ready?'启动评测':'环境预检'}}</button><a href="#home" class="btn">取消</a></div>
  </form>
  <details v-if="!resume" class="panel">
    <summary>导入外部结果</summary>
    <form class="stack" @submit.prevent="importRun">
      <label>来源<select v-model="kind"><option value="bad-cases">线上点踩（含详情）</option><option value="cli-run">独立 CLI</option></select></label>
      <label v-if="kind==='cli-run'">对应题集<select v-model="externalSet"><option value="dev">开发集</option><option value="frozen">冻结集</option><option value="safety">安全负例</option></select></label>
      <label>名称（可选）<input v-model.trim="label" maxlength="80"/></label>
      <label>{{kind==='cli-run'?'results.jsonl，可同时选择 summary.json':'已脱敏的点踩 JSONL'}}<input type="file" required multiple accept=".jsonl,.json" @change="files=$event.target.files"/></label>
      <small>请先检查提问、回答和引用中的个人信息。导入数据仅存本机。</small>
      <p class="alert problem" role="alert" v-if="importError">{{importError}}</p>
      <button class="btn" :disabled="busy">导入</button>
    </form>
  </details>
</template>
<style scoped>
form{max-width:740px}fieldset{border:0;padding:0;margin:0;min-width:0}label:not(.row){display:grid;gap:7px;font-weight:550}input,select{font-weight:400}
.matrix{display:grid;gap:10px;border:1px solid var(--line);border-radius:10px;padding:16px;background:var(--wash);font-size:13px}
.matrix small{line-height:1.7;color:var(--muted)}.matrix textarea{width:100%;font:12px/1.65 monospace;resize:vertical}.matrix button{justify-self:start}
</style>
