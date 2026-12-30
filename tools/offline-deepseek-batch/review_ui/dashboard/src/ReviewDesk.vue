<script setup>
import { computed, ref, watch, onMounted, onBeforeUnmount } from 'vue'
import { Layers, BookOpen, ShieldCheck, Timer, Check, ArrowRight, ArrowLeft, LockKeyhole, Save, Pause, Play, FileText, EyeOff } from '@lucide/vue'
import { api } from './api'
import { outcomes } from './model'

const reviewer = ref(''), file = ref(null), error = ref(''), session = ref(null)
const index = ref(0), selected = ref(0), paused = ref(false), busy = ref(false)
const state = ref(''), confirm = ref(false), rows = ref([]), dirty = ref(false)
const row = computed(() => rows.value[index.value])
const evidence = computed(() => row.value.evidence)
const draft = computed(() => row.value.draft)
const decision = computed(() => draft.value.decision)
const ratings = {PASS:'通过', FAIL:'失败', UNJUDGEABLE:'不可判'}
const options = [[true, '是'], [false, '否'], [null, '不确定']]
const fmt = n => [Math.floor(n/60), n%60].map(x=>String(x).padStart(2,'0')).join(':')
const focus = key => row.value.focus.includes(key)
const active = computed(() => !!session.value && !session.value.submitted)
const count = computed(() => rows.value.filter(r=>!missing(r)).length)
const totalTime = computed(() => rows.value.reduce((sum, r)=>sum+r.draft.seconds,0))
const terms = /(\d+(?:[.年月日时分]+\d+)*|不得|不安排|不超过|不能|除外|原则上|但是|必须|仅限|公共选修课?|专业选修课?|本科生|研究生|申请人|录取者)/g
const linked = computed(() => evidence.value.claims[selected.value]?.citationIds || [])
const excerpts = computed(() => [...evidence.value.citations].sort((a,b)=>Number(linked.value.includes(b.id))-Number(linked.value.includes(a.id))))
const missingLink = computed(() => evidence.value.claims.length && (!linked.value.length ||
  linked.value.some(id=>!excerpts.value.some(c=>c.id===id && c.quote))))
const checks = computed(() => [
  ...evidence.value.claims.map((_,i)=>({key:'support',i,label:'主张 '+(i+1)+' 有对应引文支撑'})),
  ...evidence.value.requiredPoints.map((label,i)=>({key:'coverage',i,label}))
])
function missing(r){
  const d=r.draft.decision
  if([...d.support,...d.coverage].includes('')) return '请逐项核对支撑与覆盖'
  if(!r.draft.seconds) return '正在记录审阅时间'
  if(!d.outcome) return '请选择实际回答方式'
  if(!d.rating) return '请选择整题结论'
  if(d.tags.length && d.rating!=='FAIL') return '命中风险时须判失败'
  const items=[...d.support,...d.coverage]
  const outOfRange=r.evidence.allowedOutcomes.length>0 && !r.evidence.allowedOutcomes.includes(d.outcome)
  if(d.rating==='UNJUDGEABLE' && (items.includes(false) || outOfRange)) return '存在明确错误、遗漏或回答方式越界时须判失败，不可归入无法判断'
  if(d.rating==='PASS' && (!items.every(x=>x===true) || outOfRange)) return '支撑、覆盖或回答方式不满足通过条件'
  if(!d.note.trim()) return '请简述判定依据'
  return ''
}
let auth, version, timer, debounce, pending=Promise.resolve(), last=0, changed=0
function blank(e){
  return {seconds:0,idle:0,decision:{support:e.claims.map(()=>''),coverage:e.requiredPoints.map(()=>''),outcome:'',rating:'',tags:[],note:''}}
}
async function enter(){
  error.value=''
  busy.value=true
  try {
    if(!file.value) throw Error('请先选择本人的 JSON 盲评文件')
    const packet=JSON.parse(await file.value.text())
    if(!Array.isArray(packet.rows)) throw Error('请使用解压后的单份盲评文件')
    auth={tokens:packet.rows.map(r=>r.token),reviewer:reviewer.value.trim().toLowerCase()}
    const result=await api('/api/eval/desk/open',auth)
    if(!result.submitted){
      version=result.version
      rows.value=result.rows.map(r=>({...r,draft:r.draft||blank(r.evidence)}))
      index.value=result.current
      state.value=version?'已恢复草稿':'尚未修改'
      last=Date.now()
    }
    session.value=result
  } catch(e){error.value=e instanceof SyntaxError?'请先解压并选择 JSON 文件':e.message}
  finally{busy.value=false}
}
function save(){
  clearTimeout(debounce)
  if(!active.value) return Promise.resolve(false)
  const n=index.value, snapshot=JSON.stringify(draft.value), checkpoint=changed
  pending=pending.then(async()=>{
    state.value='保存中…'
    try {
      const result=await api('/api/eval/desk/save',{...auth,index:n,version,row:JSON.parse(snapshot)})
      if(result.submitted){session.value=result;dirty.value=false;return false}
      version=result.version
      dirty.value=checkpoint!==changed
      state.value=dirty.value?'待保存':'已保存'
      error.value=''
      return true
    }catch(e){error.value=e.message;state.value='保存失败';dirty.value=true;return false}
  })
  return pending
}
watch(()=>active.value?decision.value:null,(_,old)=>{
  if(!old || !active.value || busy.value) return
  changed++
  dirty.value=true
  state.value='待保存'
  clearTimeout(debounce)
  debounce=setTimeout(save,400)
},{deep:true,flush:'sync'})
async function go(n){
  if(busy.value || n<0 || n>=rows.value.length) return
  busy.value=true
  if(await save()){
    index.value=n
    selected.value=0
    last=Date.now()
    document.querySelector('.workspace')?.scrollTo(0,0)
    await save()
  }
  busy.value=false
}
async function submit(){
  busy.value=true
  try{
    if(await save()){
      session.value=await api('/api/eval/desk/submit',{...auth,version})
      rows.value=[]
      auth=null
    }
  } catch(e){error.value=e.message}
  finally{busy.value=false;confirm.value=false}
}
function activity(){last=Date.now()}
function key(e){
  if(!active.value || busy.value || e.isComposing || e.ctrlKey || e.altKey || e.metaKey || confirm.value || paused.value) return
  if(e.target.matches('input,textarea,select')) return
  if(['1','2','3'].includes(e.key)) decision.value.rating=Object.keys(ratings)[Number(e.key)-1]
  if(e.key==='s') save()
  if(e.key==='ArrowRight') go(index.value+1)
  if(e.key==='ArrowLeft') go(index.value-1)
}
function leaving(e){if(dirty.value){e.preventDefault();e.returnValue=true}}
function visibility(){if(document.hidden && active.value && !busy.value && dirty.value) save()}
const events={keydown:key,beforeunload:leaving,pointerdown:activity,pointermove:activity,scroll:activity}
onMounted(()=>{
  document.title='人工审阅 · ZhkuAgent'
  for(const [event,fn] of Object.entries(events)) window.addEventListener(event,fn)
  window.addEventListener('keydown',activity)
  document.addEventListener('visibilitychange',visibility)
  timer=setInterval(()=>{
    if(!active.value || busy.value || confirm.value) return
    if(document.hidden || paused.value || Date.now()-last>60000) draft.value.idle++
    else draft.value.seconds++
    if((draft.value.idle+draft.value.seconds)%15===0 && state.value!=='保存失败') save()
  },1000)
})
onBeforeUnmount(()=>{
  clearInterval(timer);clearTimeout(debounce)
  for(const [event,fn] of Object.entries(events)) window.removeEventListener(event,fn)
  window.removeEventListener('keydown',activity)
  document.removeEventListener('visibilitychange',visibility)
})
</script>

<template>
  <div class="desk" :class="{working:active}">
    <header class="toolbar">
      <div class="row"><span class="logo"><Layers/></span><b>ZhkuAgent</b><span class="divider"></span>人工审阅</div>
      <div v-if="active" class="row"><span class="badge good"><EyeOff/>{{session.arbitration?'独立仲裁':'独立盲评'}}</span>
        <button @click="paused=!paused;save()" :disabled="busy||confirm" class="timer" :title="paused?'继续计时':'后台或连续 60 秒无操作计为空闲'"><Timer/>{{fmt(draft.seconds)}} <Play v-if="paused"/><Pause v-else/>{{paused?'继续':'暂停'}}</button>
      </div>
    </header>
    <form v-if="!session" class="panel entry stack" @submit.prevent="enter">
      <span class="seal"><ShieldCheck/></span>
      <h1>进入独立审阅</h1>
      <p class="muted">选择分配给你的盲评表。再次打开同一份表，使用原代号即可继续上次的进度。</p>
      <label>盲评文件<input type="file" required accept=".json" @change="file=$event.target.files[0]"><small class="muted">请先解压审阅包，选择本批次的 JSON 文件。</small></label>
      <label>审阅代号<input v-model="reviewer" required maxlength="32" autocomplete="off" placeholder="字母开头，3 至 32 位，不填写真实姓名"></label>
      <p v-if="error" class="alert problem" role="alert">{{error}}</p>
      <button class="btn primary" :disabled="busy">开始或继续审阅 <ArrowRight/></button>
      <small class="muted">只连接本机服务 · 不调用模型 · 不展示他人判定</small>
    </form>
    <div v-else-if="session.submitted" class="panel entry stack">
      <span class="seal"><Check/></span><h1>本份审阅已锁定</h1>
      <p v-if="session.timing">共 {{session.timing.count}} 题，记录有效时间 {{fmt(session.timing.seconds)}}，单题中位数 {{session.timing.median}} 秒。</p>
      <p>提交后不能修改。请关闭本页或切换到另一批材料。</p><a class="btn" href="/">返回入口</a>
    </div>
    <main v-else class="workspace stack" @scroll="activity">
      <div class="toolbar">
        <div class="row"><b>已核验 {{count}} / {{rows.length}}</b><progress :value="count" :max="rows.length"/></div>
        <div class="row small muted"><span aria-live="polite">{{state}}</span><span>累计 {{fmt(totalTime)}}</span>
          <button class="text-btn" @click="save" :disabled="busy"><Save/>暂存 S</button></div>
      </div>
      <p v-if="error" class="alert problem" role="alert">{{error}}</p>
      <div v-if="paused" class="panel empty"><h2>计时已暂停</h2><button class="btn" @click="paused=false">继续审阅</button></div>
      <template v-else>
        <div class="toolbar">
          <h1><small>问题 {{index+1}}</small>{{evidence.question}}</h1>
          <div class="row pager"><button v-for="(r,i) in rows" :key="i" :aria-current="i===index?'step':null" :disabled="busy||confirm" @click="go(i)">{{i+1}}<Check v-if="!missing(r)"/></button></div>
        </div>
        <p v-if="session.arbitration" class="alert">请独立核验完整材料。琥珀色标记为需重点复核的位置。</p>
        <div class="split">
          <section class="panel">
            <h2><FileText/>实际回答</h2>
            <p class="answer">{{evidence.answer || '未记录回答正文'}}</p>
            <template v-if="evidence.claims.length">
              <h3 class="muted">选择主张定位引用</h3>
              <button v-for="(c,i) in evidence.claims" :key="i" class="claim" :aria-pressed="i===selected" @click="selected=i">
                <b>{{i+1}}</b><span>{{c.text}}</span><ArrowRight/>
              </button>
            </template>
            <p v-else class="muted">本轮无独立主张，请核对回答方式和要点。</p>
          </section>
          <section class="panel evidence">
            <h2><BookOpen/>引用与原文</h2>
            <p v-if="missingLink" class="alert">当前主张存在缺失的引文关联。</p>
            <p v-if="!excerpts.length" class="muted">没有可用引文。</p>
            <article v-for="c in excerpts" :key="c.id" :class="{linked:linked.includes(c.id)}">
              <div class="row"><b>{{c.id}}</b> {{c.locator||'定位未记录'}} · {{c.revision||'版本未记录'}}<span v-if="linked.includes(c.id)" class="badge good">已关联</span></div>
              <p><template v-for="(part,j) in (c.quote||'无摘录').split(terms)" :key="j"><mark v-if="j%2">{{part}}</mark><template v-else>{{part}}</template></template></p>
            </article>
            <details v-if="evidence.forbiddenTraps?.length" :key="'traps'+index"><summary>查看禁止结论（{{evidence.forbiddenTraps.length}}）</summary>
              <p v-for="(text,i) in evidence.forbiddenTraps" :key="i">{{text}}</p>
            </details>
            <details v-if="evidence.reference.length" :key="index"><summary>查看归档参考原文（{{evidence.reference.length}}）</summary>
              <p v-for="(text,i) in evidence.reference" :key="i" class="answer">{{text}}</p>
            </details>
          </section>
        </div>
        <fieldset :disabled="busy || confirm" class="panel">
          <h2>逐项核验 <small class="muted">引文版本与回答中的历史适用说明分开判断</small></h2>
          <div v-for="c in checks" :key="c.key+c.i" class="toolbar line" :class="{focus:focus(c.key+'.'+c.i)}">
            <button v-if="c.key==='support'" class="text-btn" @click="selected=c.i">{{c.label}}</button>
            <span v-else>{{c.label}}</span>
            <div class="choices" :aria-label="c.label" role="group">
              <button v-for="[value,label] in options" :key="label" :aria-pressed="decision[c.key][c.i]===value" @click="decision[c.key][c.i]=value">{{label}}</button>
            </div>
          </div>
          <div class="split judge">
            <div>
              <label :class="{focus:focus('outcome')}">实际回答方式
                <select v-model="decision.outcome"><option value="">选择回答方式</option><option v-for="(name,id) in outcomes" :key="id" :value="id">{{name}}</option></select>
              </label>
              <h3 :class="{focus:focus('tags')}">风险标签 <small class="muted">可多选</small></h3>
              <div class="row risks"><button v-for="(label,id) in session.tags" :key="id" :aria-pressed="decision.tags.includes(id)" @click="decision.tags=decision.tags.includes(id)?decision.tags.filter(x=>x!==id):[...decision.tags,id]">{{label}}</button></div>
            </div>
            <div><label>判定依据<textarea v-model="decision.note" maxlength="300" rows="3" placeholder="指出相关主张、证据或缺漏，不填写个人信息"></textarea></label>
              <div class="row shortcuts"><button v-for="t in ['逐项有据','要点缺失','引文不符','材料不足']" :key="t" @click="decision.note=(decision.note+' '+t).trim().slice(0,300)">+ {{t}}</button></div>
            </div>
          </div>
        </fieldset>
      </template>
    </main>
    <div v-if="active&&!paused" class="bar">
      <div class="toolbar">
        <div class="row" :class="{focus:focus('rating')}">
          <button v-for="(label,id,i) in ratings" :key="id" :disabled="busy||confirm" class="btn" :aria-pressed="decision.rating===id" @click="decision.rating=id"><kbd>{{i+1}}</kbd>{{label}}</button>
        </div>
        <div class="row">
          <button class="btn" :disabled="index===0||busy||confirm" @click="go(index-1)" aria-label="上一题"><ArrowLeft/></button>
          <button v-if="index<rows.length-1" class="btn" :disabled="busy||confirm" @click="go(index+1)">下一题<ArrowRight/></button>
          <button class="btn primary" :disabled="busy||count!==rows.length||confirm" @click="confirm=true"><LockKeyhole/>提交本批</button>
        </div>
      </div>
      <div v-if="confirm" class="toolbar alert"><b>确认锁定 {{rows.length}} 题？提交后不能修改。</b><div class="row"><button class="btn" :disabled="busy" @click="confirm=false">返回检查</button><button class="btn primary" :disabled="busy" @click="submit">确认锁定</button></div></div>
      <small v-else :class="error?'bad':'muted'">{{error||missing(row)||'本题已填完，可返回检查'}}</small>
    </div>
  </div>
</template>

<style scoped>
.desk {min-height:100vh;overflow-wrap:anywhere}
.working {display:flex;flex-direction:column;height:100dvh;min-height:0;overflow:hidden}
.working header,.working .bar {flex-shrink:0}
header {border-top:3px solid var(--teal)}
.logo,.seal {display:grid;place-items:center;background:var(--teal);color:white;border-radius:9px;width:32px;height:32px}
.seal {width:48px;height:48px;background:var(--mint);color:var(--teal);border-radius:14px}
.seal svg {width:26px;height:26px}
.divider {height:16px;width:1px;background:var(--line)}
.entry {max-width:460px;margin:clamp(24px,10vh,110px) auto;padding:32px}
label {font-weight:600;display:grid;gap:7px}
input,textarea,select {width:100%;font-weight:400}
input[type=file] {padding:15px;border:1px dashed #96ada5;background:#f6faf8}
input::file-selector-button {border:0;color:var(--teal);background:var(--mint);padding:6px 10px;border-radius:5px;margin-right:10px;cursor:pointer}
.workspace,.bar>div,.bar>small {max-width:1152px;margin:auto}
.workspace {width:100%;overflow:auto;flex:1;padding:20px 24px 24px;gap:16px}
.workspace>.toolbar {flex-wrap:wrap}
.timer {font-variant-numeric:tabular-nums;gap:5px}
h1 {font-size:21px;max-width:100%;flex:1 1 460px}
h1 small {display:block;font-size:12px;letter-spacing:.06em;color:var(--teal);margin:0 0 4px}
h2 {display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin-bottom:12px}
h2 svg {color:var(--teal)}
h2 small, label small {font-weight:400}
progress {width:120px}
.pager {gap:5px}
.pager button {min-width:32px;height:31px;border:1px solid var(--line);background:white;border-radius:7px;gap:2px;font-size:13px}
.pager svg {width:13px;color:var(--teal)}
.pager [aria-current] {border-color:var(--teal);color:var(--teal);background:var(--mint)}
.answer,article p {white-space:pre-wrap;font-size:15px;line-height:1.85}
.answer {margin-bottom:16px}
.claim {margin-top:6px;width:100%;border-radius:8px;padding:9px 10px;display:grid;grid-template-columns:20px 1fr 16px;text-align:left;border:1px solid var(--line)}
.claim b {color:var(--teal)}
.claim[aria-pressed=true],.claim:hover {background:#edf8f3;border-color:#7db1a7;color:#075548}
article {margin:10px 0;padding:9px 12px;border-left:3px solid var(--line);background:#fafbf9}
article.linked {border-color:var(--teal);background:#f3faf7}
article .row {font-size:12px;color:var(--muted);gap:6px;margin-bottom:6px}
mark {background:#fceac0;color:inherit;border-radius:3px}
details p {margin-top:12px}
fieldset {margin:0;min-inline-size:0}
.line {padding:9px 0;border-top:1px solid var(--line)}
.line>span,.line>.text-btn {flex:1 1 260px;text-align:left;justify-content:flex-start}
.choices {display:flex;gap:3px;background:var(--wash);padding:3px;border-radius:8px}
.choices button,.risks button {font-size:13px;border-radius:6px;padding:5px 11px}
.choices button {min-width:62px}
.choices button:hover,.risks button:hover {background:#dde8e1}
.choices [aria-pressed=true],.bar [aria-pressed=true],.choices [aria-pressed=true]:hover {background:var(--teal);border-color:var(--teal);color:white}
.choices button:nth-child(2)[aria-pressed=true],.bar button:nth-child(2)[aria-pressed=true] {background:#a53e31;border-color:#a53e31}
.choices button:nth-child(3)[aria-pressed=true],.bar button:nth-child(3)[aria-pressed=true] {background:#8b5d17;border-color:#8b5d17}
.judge {border-top:1px solid var(--line);padding-top:16px;gap:26px}
.judge h3 {margin:14px 0 6px}
.risks {gap:6px}
.risks button {border:1px solid var(--line)}
.risks [aria-pressed=true] {background:var(--blush);color:var(--red);border-color:#cf7765}
.shortcuts {margin-top:8px;color:var(--teal);font-size:12px}
.focus {border-left:3px solid #d69525;background:var(--warm);padding-left:8px}
.bar {background:white;border-top:1px solid var(--line);box-shadow:0 -5px 20px #1a2b2a09;width:100%;padding:12px 24px;z-index:2}
.bar>div,.bar>small {max-width:1104px}
.bar>small {display:block;margin-top:5px}
.bar>.alert {margin-top:6px}
kbd {border:1px solid;border-radius:4px;opacity:.8;font-size:11px;padding:0 4px}
.desk :is(input,textarea,button,select,summary) {scroll-margin-block:20px}
@media(max-width:700px){
  .desk header {padding:0 10px;font-size:12px}
  .desk header .badge,.divider {display:none}
  .workspace {padding:16px 12px 20px}
  .panel {padding:15px}
  .entry {margin:24px 12px}
  .bar {padding:9px 12px}
  .bar .row {gap:5px}
  .bar .btn {padding:6px 10px}
  .bar>.toolbar {gap:6px}
  h1 {font-size:18px}
  progress {width:70px}
  .claim svg {width:14px}
}
</style>
