<script setup>
import { ref, computed, watch } from 'vue'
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
const name = ref(props.resume?.name || '')
const topic = ref(props.resume?.topic || '')
const check = ref(null), error = ref(''), busy = ref(false), confirm = ref(false)
watch(id,()=>{ topic.value='' })
watch([id,budget,tokens,seconds,name,topic],()=>{check.value=null;confirm.value=false;error.value=''})
async function submit() {
  busy.value = true
  error.value = ''
  try {
    if (!check.value?.ready) {
      const limits = budgetBody(budget.value,seconds.value,tokens.value)
      const report = props.resume ? await api(prefix+'/runs/'+props.resume.id+'/resume',limits) :
        await api(prefix+'/runs/preflight',{dataset:id.value,name:name.value,mode:dataset.value.modes[0],topic:topic.value,...limits})
      check.value=report
      if (!report.ready) error.value=report.errors.join(' · ')
    } else {
      const job = await api(prefix+'/runs',{token:check.value.token,confirmOnline:confirm.value})
      emit('launched',job.id)
    }
  } catch(e){ error.value=e.message; check.value=null;confirm.value=false }
  finally {busy.value=false}
}
</script>
<template>
  <form class="panel stack" @submit.prevent="submit">
    <fieldset class="stack" :disabled="!!resume || busy">
      <label>评测集<select v-model="id"><option v-for="d in datasets" :value="d.id" :key="d.id">{{d.title}} · {{d.count}} 题</option></select></label>
      <p class="muted">{{dataset?.description}}</p>
      <label v-if="dataset?.topics.length">主题<select v-model="topic"><option value="">全部主题</option><option v-for="t in dataset.topics" :key="t">{{t}}</option></select></label>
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
      <strong>预检通过 · {{check.total}} 题 · {{check.version}}</strong>
      <div v-if="online" class="row"><span class="badge" v-for="(value,k) in check.models" :key="k">{{k}} · {{value}}</span></div>
      <label class="row" v-if="online"><input type="checkbox" v-model="confirm"/>确认本次付费调用上限 {{check.maxCalls}} 次，时限 {{check.seconds}} 秒，对话 Token 上限 {{check.maxTokens??"未设置"}}</label>
    </div>
    <p v-if="error" class="alert problem" role="alert">{{error}}</p>
    <div class="row"><button class="btn primary" :disabled="!dataset?.count||busy||(check?.ready&&online&&!confirm)">{{busy?'处理中…':check?.ready?'启动评测':'环境预检'}}</button><a href="#home" class="btn">取消</a></div>
  </form>
</template>
<style scoped>
form{max-width:740px}fieldset{border:0;padding:0;margin:0;min-width:0}label:not(.row){display:grid;gap:7px;font-weight:550}input,select{font-weight:400}
</style>
