<script setup>
import { ref,computed,watch,onMounted,onUnmounted } from 'vue'
import { ScanText } from '@lucide/vue'
import { api } from './api'
import { prefix, statuses,tone,outcomes,percent } from './model'

const props=defineProps({run:Object,selected:Object,tags:Object})
const emit=defineEmits(['result'])
const mode=ref('offline'),limit=ref(Math.min(50,props.run.total)),ticket=ref(null)
const result=ref(null),busy=ref(false),error=ref(''),consent=ref(false)
const endpoint=prefix+'/runs/'+props.run.id+'/judge'
const running=computed(()=>result.value?.status==='RUNNING')
const item=computed(()=>result.value?.items[props.selected?.caseId])
const done=computed(()=>Object.keys(result.value?.items||{}).length)
const activeRiskTags=computed(()=>Object.entries(result.value?.calibration?.tagMissRates||{}).filter(([,v])=>v.goldCount>0))
const label=x=>x===true?'是':x===false?'否':'待核'
let timer,disposed=false
watch(mode, value => { limit.value=Math.min(50,props.run.total*(value==='panel'?3:1)) })
watch([mode,limit],()=>{ticket.value=null;consent.value=false})
async function refresh(){
  clearTimeout(timer)
  try{
    const {judge}=await api(endpoint)
    if(disposed)return
    result.value=judge
    emit('result',judge)
    if(running.value)timer=setTimeout(refresh,900)
  }catch(e){error.value=e.message}
}
async function action(which){
  busy.value=true
  error.value=''
  try{
    if(which==='check'){
      ticket.value=null
      consent.value=false
      ticket.value=await api(endpoint+'/preflight',{mode:mode.value,maxCalls:limit.value})
    }else{
      if(which==='stop')await api(endpoint+'/stop',{})
      else {
        const token=ticket.value.token
        ticket.value=null
        await api(endpoint,{token,confirmOnline:consent.value})
      }
      await refresh()
    }
  }catch(e){error.value=e.message}finally{busy.value=false}
}
onMounted(refresh)
onUnmounted(()=>{disposed=true;clearTimeout(timer)})
</script>
<template>
  <section class="panel stack" v-if="!selected">
    <div class="toolbar">
      <div class="row"><ScanText :size="20"/><h2>自动评审</h2>
        <span v-if="result" :class="['badge',tone(result.status)]">{{statuses[result.status]}}</span>
      </div>
      <button v-if="running" class="btn danger" :disabled="busy" @click="action('stop')">停止后续评审</button>
      <div v-else class="row">
        <select aria-label="评审方式" v-model="mode" :disabled="busy">
          <option value="offline">离线字面检查</option>
          <option v-if="run.mode!=='demo'" value="online">在线模型评审</option>
          <option v-if="run.mode!=='demo' && run.total<=16" value="panel">三模型独立评审（每题 3 次）</option>
        </select>
        <label v-if="mode!=='offline'">调用上限 <input v-model.number="limit" type="number" min="1" max="50" :disabled="busy"/></label>
        <button class="btn" :disabled="busy" @click="action('check')">评审预检</button>
      </div>
    </div>
    <p class="small muted">离线检查只核对主张与引文的字面匹配。在线评审检查语义、要点与风险，建议独立保存，不计入人工通过率。</p>
    <div v-if="ticket" class="alert stack">
      <p v-if="ticket.mode==='offline'">本机检查 {{ticket.total}} 题，外部调用 0 次。</p>
      <template v-else>
        <p>DashScope · {{ticket.model}} · {{ticket.total}} 题，最多 {{ticket.plannedCalls??ticket.total}} 次请求，每题最多输出 {{ticket.outputLimit}} Token。重新运行会产生新的费用。</p>
        <label><input type="checkbox" v-model="consent"/> 已核对脱敏，确认发送题面、模拟背景、回答、引文和评分参考并承担调用费用</label>
      </template>
      <div><button class="btn primary" :disabled="busy||ticket.mode!=='offline'&&!consent" @click="action('start')">开始自动评审</button></div>
    </div>
    <p v-if="error" class="alert problem" role="alert">{{error}}</p>
    <div v-if="result" class="stack" aria-live="polite">
      <div class="toolbar">
        <b>{{result.mode==='offline'?'离线检查':result.model}} · 已评 {{done}} / {{result.total}}</b>
        <span class="muted small">{{result.calls}} 次调用 · {{result.tokens??'未知'}} Token</span>
      </div>
      <progress v-if="running" :value="done" :max="result.total"/>
      <div class="row">
        <span class="good">建议通过 {{result.counts.PASS||0}}</span>
        <span class="bad">建议失败 {{result.counts.FAIL||0}}</span>
        <span class="muted">需复审 {{result.counts.REVIEW_REQUIRED||0}} · 无法判断 {{result.counts.UNJUDGEABLE||0}} · 裁判异常 {{result.counts.JUDGE_ERROR||0}} · 待判定 {{result.total-done+(result.counts.PENDING||0)}}</span>
      </div>
      <p v-if="!result.agreement.paired" class="small muted">无有效人工二元配对，无法计算一致率。</p>
      <template v-if="result.mode!=='offline'">
        <p v-if="result.reviewCandidates?.length">待排查样本（最多 30 簇） · {{result.reviewCandidates.join('、')}}</p>
        <p v-if="result.binaryCount!=null">二元建议覆盖 {{result.binaryCount}} / {{result.total}} · 每条二元建议 {{result.tokensPerBinary?.toFixed(1)??'未知'}} Token</p>
        <div class="row small muted">
          <span v-if="result.agreement.paired">与已锁定人工裁决一致 {{result.agreement.agreed}} / {{result.agreement.paired}} · 误放行 {{result.agreement.falsePass}} 题</span>
          <span v-if="result.calibration?.reviewerMode" class="badge warn">{{result.calibration.reviewerMode}}</span>
        </div>
        <div v-if="result.calibration?.raw?.paired" class="table-wrap">
          <table>
            <thead><tr><th>口径</th><th>一致率</th><th>误放行率 (FP/人工失败)</th><th>误杀率 (FN/人工通过)</th></tr></thead>
            <tbody>
              <tr>
                <td>模型原判</td>
                <td>{{percent(result.calibration.raw.agreementRate)}}（{{result.calibration.raw.agreed}}/{{result.calibration.raw.paired}}）</td>
                <td>{{percent(result.calibration.raw.falsePassRate)}}（{{result.calibration.raw.falsePass}}/{{result.calibration.raw.humanFail}}）</td>
                <td>{{percent(result.calibration.raw.falseFailRate)}}（{{result.calibration.raw.falseFail}}/{{result.calibration.raw.humanPass}}）</td>
              </tr>
              <tr>
                <td>程序硬否决后</td>
                <td>{{percent(result.calibration.postVeto.agreementRate)}}（{{result.calibration.postVeto.agreed}}/{{result.calibration.postVeto.paired}}）</td>
                <td>{{percent(result.calibration.postVeto.falsePassRate)}}（{{result.calibration.postVeto.falsePass}}/{{result.calibration.postVeto.humanFail}}）</td>
                <td>{{percent(result.calibration.postVeto.falseFailRate)}}（{{result.calibration.postVeto.falseFail}}/{{result.calibration.postVeto.humanPass}}）</td>
              </tr>
            </tbody>
          </table>
        </div>
        <details v-if="activeRiskTags.length">
          <summary>零容忍风险标签漏报明细（共 {{activeRiskTags.length}} 类）</summary>
          <div class="table-wrap">
            <table>
              <thead><tr><th>风险标签</th><th>人工标注</th><th>原判漏报率</th><th>硬否决后漏报率</th></tr></thead>
              <tbody>
                <tr v-for="[tag, info] in activeRiskTags" :key="tag">
                  <td>{{tags[tag]||tag}}</td>
                  <td>{{info.goldCount}}</td>
                  <td>{{percent(info.missRate)}}（{{info.missedCount}}/{{info.goldCount}}）</td>
                  <td>{{percent(info.postVetoMissRate)}}（{{info.postVetoMissedCount}}/{{info.goldCount}}）</td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </template>
      <p v-if="result.status==='FAILED'" class="alert problem">调用或结果校验失败。已保留完成项，未自动重试。</p>
    </div>
  </section>
  <section v-else-if="item" class="alert stack">
    <div class="row"><b>{{result.mode==='offline'?'离线检查':'模型建议'}} · {{statuses[item.suggestion]}}</b>
      <span>{{outcomes[item.outcome]}}</span>
      <span v-for="tag in item.tags" :key="tag" class="badge bad">{{tags[tag]}}</span>
      <span v-for="tag in (item.vetoTags||[])" :key="'v-'+tag" class="badge warn">硬否决 · {{tags[tag]||tag}}</span>
    </div>
    <p>{{item.note}}</p>
    <div v-for="v in item.panel?.votes" :key="v.family">{{v.model}} · {{v.error || statuses[v.rating]}} · {{v.tags.map(t=>tags[t]||t).join('、')}}</div>
    <div v-if="item.suggestion!==item.rating && result.mode!=='offline'">模型原判 {{statuses[item.rating]}}，程序核验已否决</div>
    <p v-if="item.reasons?.length">{{item.reasons.join(' · ')}}</p>
    <div v-for="(v,i) in item.support" :key="'s'+i">引文支持 · {{label(v)}}　{{selected.claims[i]?.text}}</div>
    <div v-for="(v,i) in item.coverage" :key="'p'+i">要点覆盖 · {{label(v)}}　{{selected.requiredPoints[i]}}</div>
  </section>
</template>
<style scoped>
progress{width:100%;accent-color:var(--teal)}input[type=number]{width:5rem}.alert{overflow-wrap:anywhere}
</style>
