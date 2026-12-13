<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { Layers, LayoutDashboard, GitCompareArrows, BookOpenCheck, Plus, History, RefreshCw, FlaskConical, PanelLeft, Monitor, ChevronRight, Database } from '@lucide/vue'
import { api } from './api.js'
import { prefix, modes, statuses, date, tone, percent, comparable } from './model.js'
import HistoryTrend from './HistoryTrend.vue'
import Summary from './Summary.vue'
import Launch from './Launch.vue'
import RunDetail from './RunDetail.vue'
import Comparison from './Comparison.vue'
import BlindReview from './BlindReview.vue'
import Failures from './Failures.vue'

const navigation = [
  ['home','评测概览',LayoutDashboard], ['runs','运行记录',History],
  ['compare','版本对比',GitCompareArrows], ['failures','错题与回归',BookOpenCheck]
]
const titles = { launch:'新建评测', resume:'续跑评测', detail:'运行详情', ...Object.fromEntries(navigation.map(([key,label]) => [key,label])) }
const hash = ref(location.hash)
const parts = computed(() => hash.value.slice(1).split('/'))
const page = computed(() => Object.hasOwn(titles, parts.value[0]) ? parts.value[0] : 'home')
const selected = ref('')
const listing = ref({ runs: [], baseline: null, review: null })
const catalog = ref({ datasets: [], tags: {}, outcomes: [] })
const runs = computed(() => listing.value.runs)
const run = computed(() => runs.value.find(r => r.id === (['detail','resume'].includes(page.value) ? parts.value[1] : selected.value)) || runs.value[0])
const error = ref('')
const drawer = ref(false)
const loaded = ref(false)
const busy = ref(false)
const datasetName = id => catalog.value.datasets.find(d => d.id === id)?.title || (id === 'demo' ? '演示集' : id === 'experiment' ? '对照组明细' : id)
const active = computed(() => page.value === 'detail' ? 'runs' : page.value)
let generation = 0
async function refresh(reloadCatalog = false) {
  const seq = ++generation
  try {
    const data = await api(prefix + '/runs')
    if (seq !== generation) return
    const reviewChanged = !!listing.value.review !== !!data.review
    listing.value = data
    if (reloadCatalog || reviewChanged || !catalog.value.datasets.length) {
      const next = await api(prefix + '/datasets')
      if (seq !== generation) return
      catalog.value = next
    }
    if (reviewChanged && data.review) drawer.value = false
    if (!runs.value.some(r => r.id === selected.value)) selected.value = runs.value[0]?.id || ''
    error.value = ''
    loaded.value = true
  } catch (e) {
    if (seq === generation) error.value = e.message
  }
}
async function loadDemo() {
  busy.value = true
  try {
    const {candidate} = await api(prefix + '/demo', {})
    selected.value = candidate
    await refresh()
    location.hash = 'home'
  } catch (e) { error.value = e.message } finally { busy.value = false }
}
async function launched(id) {
  selected.value = id
  await refresh()
  location.hash = 'detail/' + id
}
async function unlocked(pair) {
  await refresh(true)
  location.hash = pair ? ['compare',pair.before,pair.after].join('/') : 'home'
}
function navigate() {
  hash.value = location.hash
  drawer.value = false
  window.scrollTo(0, 0)
  document.getElementById('main')?.focus({preventScroll:true})
  document.title = (titles[page.value] || '评测工作台') + ' · ZhkuAgent'
}
let timer
onMounted(() => {
  navigate()
  refresh(true)
  window.addEventListener('hashchange', navigate)
  timer = setInterval(() => {
    if (!document.hidden && (runs.value.some(r => r.status === 'RUNNING') || listing.value.review)) refresh()
  }, 2000)
})
onUnmounted(() => { clearInterval(timer); window.removeEventListener('hashchange', navigate) })
</script>

<template>
  <div v-if="listing.review" class="blind-shell">
    <div v-if="error" class="alert problem" role="alert">{{error}}</div>
    <BlindReview :review="listing.review" :tags="catalog.tags" :outcomes="catalog.outcomes" @refresh="refresh()" @locked="unlocked" @cancelled="unlocked()" />
  </div>
  <div v-else class="shell" @keydown.esc="drawer = false">
    <button v-if="drawer" class="scrim" aria-label="关闭菜单" @click="drawer = false"></button>
    <aside :class="{visible:drawer}">
      <a class="brand" href="#home" @click="drawer=false">
        <span><Layers/></span>ZhkuAgent
      </a>
      <p class="section-label">评测工作台</p>
      <nav>
        <a v-for="[key,title,icon] in navigation" :key="key" :href="'#'+key" :aria-current="active === key ? 'page' : null" @click="drawer=false">
          <component :is="icon"/>{{title}}
        </a>
      </nav>
      <div class="foot">
        <button v-if="runs.length && !runs.some(r => r.mode==='demo')" class="text-btn" :disabled="busy" @click="loadDemo"><FlaskConical/>加载示例</button>
        <div class="row"><Monitor/>本机工作区</div>
        <small>校园规则查证 Agent</small>
      </div>
    </aside>
    <main id="main" tabindex="-1" :inert="drawer">
      <header class="toolbar">
        <div class="row">
          <button class="menu" aria-label="打开菜单" @click="drawer=true"><PanelLeft/></button>
          <span class="muted">评测工作台</span><ChevronRight/>{{titles[page]}}
        </div>
        <button class="refresh" @click="refresh(true)" aria-label="刷新数据" title="刷新数据"><RefreshCw/></button>
      </header>
      <div class="content stack">
        <div v-if="error" class="alert problem toolbar" role="alert">{{error}}<button @click="refresh(true)">重试</button></div>
        <div class="toolbar">
          <h1>{{titles[page]}}</h1>
          <a v-if="!['launch','resume'].includes(page)" class="btn primary" href="#launch"><Plus/>新建评测</a>
        </div>
        <p v-if="!loaded && !error" role="status" class="muted">正在读取本机数据…</p>
        <template v-if="loaded">
          <Launch v-if="['launch','resume'].includes(page)" :key="hash" :datasets="catalog.datasets" :dataset-id="parts[1]" :resume="page==='resume' ? run : null" @launched="launched"/>
          <template v-else-if="!runs.length">
            <section class="welcome panel">
              <div class="intro">
                <div class="badge good"><Database/>离线优先</div>
                <h2>开始第一次评测</h2>
                <p>从本机数据集运行评测，逐题检查回答和引用。也可以加载两组模拟结果，体验版本对比与双侧盲评。</p>
                <div class="row">
                  <button class="btn primary" :disabled="busy" @click="loadDemo"><FlaskConical/>{{busy?'加载中…':'加载示例'}}</button>
                  <a href="#launch" class="btn">选择数据集<ChevronRight/></a>
                </div>
                <small class="muted">示例不调用模型，模拟分数仅用于体验。</small>
              </div>
              <div class="motif" aria-hidden="true">
                <svg viewBox="0 0 350 235" fill="none" stroke="currentColor" stroke-width="1.6">
                  <path d="M48 118H92C122 118 99 56 140 56H294M48 118H294M48 118H92C122 118 99 180 140 180H294" stroke-dasharray="5 5"/>
                  <g v-for="y in [56,118,180]" :key="y" :transform="'translate(142 '+(y-20)+')'">
                    <rect width="110" height="40" rx="9" fill="white"/><path d="M13 15H93M13 25H70" stroke-opacity=".5"/>
                    <circle cx="150" cy="20" r="14" fill="#e4f3eb"/><path d="m144 20 4 4 8-9" stroke-linecap="round" stroke-linejoin="round"/>
                  </g>
                  <rect x="20" y="96" width="44" height="44" rx="11" fill="currentColor"/>
                  <path d="M42 105Q42 118 55 118Q42 118 42 131Q42 118 29 118Q42 118 42 105" fill="white" stroke="white"/>
                </svg>
              </div>
            </section>
            <div class="toolbar"><h2>可用数据集</h2><span class="muted small">题目数量仅代表数据规模</span></div>
            <section class="datasets">
              <a v-for="d in catalog.datasets" :key="d.id" :href="'#launch/'+d.id" class="panel">
                <div class="toolbar"><h3>{{d.title}}</h3><span class="badge">{{d.count}} 题</span></div>
                <p class="muted">{{d.description}}</p>
              </a>
            </section>
          </template>
          <Comparison v-else-if="page==='compare'" :key="hash" :runs="runs" :baseline="parts[1] || listing.baseline" :candidate="parts[2]" @started="refresh()"/>
          <Failures v-else-if="page==='failures'" :runs="runs" :tags="catalog.tags" @saved="refresh(true)"/>
          <RunDetail v-else-if="page==='detail'" :key="hash" :run="run" :case-id="parts[2]" :baseline="listing.baseline" :tags="catalog.tags" @refresh="refresh()"/>
          <template v-else>
            <template v-if="page==='home'">
              <div class="toolbar">
                <div class="row">
                  <select aria-label="当前运行" v-model="selected">
                    <option v-for="r in runs" :key="r.id" :value="r.id">{{r.name}} · {{date(r.createdAt)}}</option>
                  </select>
                  <span v-if="run.mode==='demo'" class="badge warn"><FlaskConical/>模拟示例</span>
                  <span class="muted small">{{datasetName(run.dataset)}}</span>
                </div>
                <a class="text-btn" :href="'#detail/'+run.id">查看运行详情<ChevronRight/></a>
              </div>
              <Summary :run="run" :tags="catalog.tags"/>
              <HistoryTrend :run="run" :runs="runs"/>
            </template>
            <section class="panel">
              <div class="toolbar"><h2>{{page==='home'?'最近运行':'全部运行'}}</h2>
                <a v-if="page==='home'" class="text-btn" href="#runs">查看全部<ChevronRight/></a>
                <span v-else class="muted small">共 {{runs.length}} 次</span>
              </div>
              <div class="table-wrap" tabindex="0">
                <table>
                  <thead><tr><th>运行名称</th><th>数据集</th><th>状态</th><th>进度</th><th>全样本通过率</th><th>开始时间</th><th>操作</th></tr></thead>
                  <tbody>
                    <tr v-for="r in (page==='home'?runs.slice(0,5):runs)" :key="r.id">
                      <td><a :href="'#detail/'+r.id" class="text-btn">{{r.name}}</a> <span class="badge good" v-if="listing.baseline===r.id">基线</span>
                        <div class="muted small">{{modes[r.mode]}} · {{r.version}}</div></td>
                      <td>{{datasetName(r.dataset)}}</td><td><span :class="['badge',tone(r.status)]">{{statuses[r.status]}}</span></td>
                      <td>{{r.completed}} / {{r.total}}</td><td>{{percent(r.summary?.passAll)}}</td><td>{{date(r.createdAt)}}</td>
                      <td><a class="text-btn" :href="'#detail/'+r.id">详情</a> <a class="text-btn" v-if="comparable(r)" :href="'#compare/'+(listing.baseline||'')+'/'+r.id">对比</a></td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </section>
          </template>
        </template>
      </div>
    </main>
  </div>
</template>
