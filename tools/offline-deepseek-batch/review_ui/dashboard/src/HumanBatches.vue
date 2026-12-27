<script setup>
import {ref,onMounted} from 'vue'
import {BookOpenCheck, RefreshCw} from '@lucide/vue'
import {api} from './api'
import {prefix,percent} from './model'

const props=defineProps({run:Object, judge:Object})
const labels={all:'全量双评',risk:'风险与分歧',random:'独立随机抽检'}
const batches=ref([]), policy=ref('all'), size=ref(1), error=ref(''), busy=ref(false)
async function load(create=false){
  busy.value=true
  error.value=''
  try {
    const data=create?{policy:policy.value,size:size.value,judgeId:props.judge.id}:undefined
    batches.value=(await api(prefix+'/runs/'+props.run.id+'/human',data)).batches
  }catch(e){error.value=e.message}finally{busy.value=false}
}
onMounted(()=>load())
</script>
<template>
  <section class="panel stack" v-if="judge?.mode==='panel'||batches.length||error">
    <div class="toolbar"><div class="row"><BookOpenCheck/><h2>人工审阅</h2></div>
      <button class="text-btn" :disabled="busy" @click="load()"><RefreshCw/>刷新进度</button></div>
    <form v-if="judge?.mode==='panel'&&judge.status==='COMPLETE'" class="row" @submit.prevent="load(true)">
      <select v-model="policy" aria-label="审阅范围"><option v-for="(name,id) in labels" :key="id" :value="id">{{name}}</option></select>
      <input v-if="policy==='random'" type="number" required min="1" :max="run.total" v-model.number="size" aria-label="抽样数量">
      <button class="btn primary" :disabled="busy||batches.some(b=>b.policy===policy&&b.judgeId===judge.id)">冻结审阅批次</button>
      <small class="muted">每轮每种策略仅冻结一次。不同批次可能重叠，请分别统计。</small>
    </form>
    <p v-if="error" role="alert" class="alert problem">{{error}}</p>
    <div class="stack batch" v-for="b in batches" :key="b.folder">
      <div class="toolbar"><b>{{labels[b.policy]}} · {{b.count}} / {{b.population}} 题</b>
        <span class="badge" :class="b.summary?'good':'warn'">{{b.summary?'已锁定 · 仅分析':b.arbitration?'待第三人仲裁':'待独立双评'}}</span></div>
      <div v-for="(t,role) in b.timing" :key="role" class="small">{{role}} 已提交 · {{t.count}} 题 · 有效 {{t.seconds}} 秒 · 中位数 {{t.median}} 秒 · P90 {{t.p90}} 秒 · 暂停与空闲 {{t.idleSeconds}} 秒</div>
      <template v-if="b.summary">
        <p>原始一致率 {{percent(b.summary.agreement.observed)}} · κ {{b.summary.agreement.kappa?.toFixed(3)??'—'}} · 争议 {{b.summary.disputes}} · 人工不可判 {{b.summary.unknown}} · 错题候选 {{b.summary.failures.length}}</p>
        <div class="row" v-if="b.summary.failures.length">
          <span class="muted small">回看原题</span>
          <a v-for="id in b.summary.failures" :key="id" class="text-btn" :href="'#detail/'+run.id+'/'+id">{{id}}</a>
        </div>
        <p class="small">双方有二元判定时，误放 {{percent(b.summary.falsePass.rate)}}（分母 {{b.summary.falsePass.n}}） · 误杀 {{percent(b.summary.falseFail.rate)}}（分母 {{b.summary.falseFail.n}}）。代号独立性由管理员核实。</p>
      </template>
      <template v-else>
        <p>在仓库根目录单独启动审阅服务。{{b.arbitration?'将 C.json 单独交给第三人。':'分别交付 A.json、B.json。'}} 请隔离管理员页面及批次目录。</p>
        <pre>python3 tools/offline-deepseek-batch/review_ui/server.py --mode desk --port 8766 --input artifacts/eval-runs/{{b.folder}}</pre>
      </template>
    </div>
  </section>
</template>
<style scoped>.batch{border-top:1px solid var(--line);padding-top:14px;gap:9px}pre{margin:0}</style>
