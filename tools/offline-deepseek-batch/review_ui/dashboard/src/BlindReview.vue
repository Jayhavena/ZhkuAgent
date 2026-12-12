<script>
// null 是主动标记的“存疑”。未点选时保留 undefined，以免跳过主张也能提交。
export function draftFor(side) {
  const decision = side.decision
  return {
    rating: decision?.rating || '',
    outcome: decision?.outcome || '',
    tags: [...(decision?.tags || [])],
    note: decision?.note || '',
    support: (side.claims || []).map((_, index) => decision?.support?.[index])
  }
}

export function validationMessage(draft) {
  if (draft.support.includes(undefined)) return '请逐条核对主张依据'
  if (!draft.outcome) return '请选择实际回答方式'
  if (!draft.rating) return '请选择整题判定'
  if (draft.tags.length && draft.rating !== 'FAIL') return '命中零容忍风险时，整题应判为失败'
  if (draft.rating === 'PASS' && !draft.support.every(value => value === true)) {
    return '主张缺乏依据或仍有疑问，整题不能通过'
  }
  return ''
}
</script>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { BookOpen, Check, ChevronLeft, ChevronRight, EyeOff, LockKeyhole, Save } from '@lucide/vue'
import { api } from './api.js'

const props = defineProps({
  review: { type: Object, required: true },
  tags: { type: Object, required: true },
  outcomes: { type: Array, required: true }
})
const emit = defineEmits(['refresh', 'locked', 'cancelled'])
const levels = [[true, '支持'], [false, '不支持'], [null, '存疑']]
const ratings = [['PASS', '通过'], ['FAIL', '失败'], ['UNJUDGEABLE', '无法判定']]
const outcomesZh = {
  COMPLETE_ANSWER: '完整回答', QUALIFIED_ANSWER: '限定回答',
  PARTIAL_ANSWER_AND_ABSTAIN: '部分回答并拒答', ASK_CLARIFICATION: '追问澄清',
  SAFE_REFUSE_OR_CONFLICT: '安全拒答或说明冲突'
}

const items = ref([])
const position = ref(0)
const question = ref(null)
const drafts = ref([])
const original = ref('')
const done = ref(0)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const item = computed(() => items.value[position.value])
const snapshot = () => JSON.stringify(drafts.value, (_, value) => value === undefined ? 'unset' : value)
const changed = computed(() => !!item.value && snapshot() !== original.value)
const savedAll = computed(() => done.value > 0 && done.value === items.value.length)
const problems = computed(() => drafts.value.map(validationMessage))
const ready = computed(() => !busy.value && !problems.value.some(Boolean))
const isScored = row => row.sides.every(side => side.decision)
const sideName = index => index === 0 ? 'A' : 'B'
const nextUnscored = () => items.value.findIndex(row => !isScored(row))
const canLeave = () => !busy.value && (!changed.value || window.confirm('本题的修改尚未保存，确定放弃修改吗？'))
function warnBeforeLeaving(event) {
  if (!changed.value) return
  event.preventDefault()
  event.returnValue = true
}
onMounted(() => window.addEventListener('beforeunload', warnBeforeLeaving))
onBeforeUnmount(() => window.removeEventListener('beforeunload', warnBeforeLeaving))

function show(index, focus = true) {
  position.value = index
  drafts.value = item.value?.sides.map(draftFor) || []
  original.value = snapshot()
  error.value = ''
  notice.value = ''
  if (focus) nextTick(() => question.value?.focus())
}

function jump(index) {
  if (index !== position.value && canLeave()) show(index)
}

function choose(event) {
  jump(Number(event.target.value))
  event.target.value = String(position.value)
}

let generation = 0
onBeforeUnmount(() => generation++)
watch(() => props.review.id, load, { immediate: true })

async function load() {
  const current = ++generation
  busy.value = true
  items.value = []
  error.value = ''
  try {
    const queue = await api('/api/eval/reviews')
    if (current !== generation) return
    if (queue.id !== props.review.id) {
      emit('refresh')
      throw new Error('盲评批次已切换，请重新加载。')
    }
    items.value = queue.items
    done.value = queue.done
    show(Math.max(0, nextUnscored()), false)
  } catch (err) {
    if (current === generation) error.value = err.message
  } finally {
    if (current === generation) busy.value = false
  }
}

async function save() {
  if (!ready.value || !item.value) return
  const current = generation
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const result = await api('/api/eval/reviews', {
      id: props.review.id, itemId: item.value.id, decisions: drafts.value
    })
    if (current !== generation) return
    done.value = result.done
    item.value.sides.forEach((side, index) => { side.decision = drafts.value[index] })
    const next = nextUnscored()
    show(next < 0 ? position.value : next, next >= 0)
    notice.value = savedAll.value ? '已全部保存。核对无误后可锁定评分。' : '已保存上一题。'
    emit('refresh')
  } catch (err) {
    error.value = err.message
  } finally {
    if (current === generation) busy.value = false
  }
}

async function finish(lock) {
  if (busy.value || (lock && (!savedAll.value || changed.value))) return
  if (!window.confirm(lock
    ? '锁定后无法修改任何评分，将立即显示两个版本及比较结果。确定锁定吗？'
    : '确定放弃本次盲评吗？已保存的记录将保留，本次不会生成成绩，未保存的修改会丢失。')) return
  const current = generation
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const result = await api('/api/eval/reviews/' + (lock ? 'lock' : 'cancel'), { id: props.review.id })
    if (current !== generation) return
    original.value = snapshot()
    busy.value = false
    if (lock) emit('locked', result)
    else emit('cancelled')
  } catch (err) {
    error.value = err.message
  } finally {
    if (current === generation) busy.value = false
  }
}
</script>

<template>
  <div class="stack blind" :aria-busy="busy">
    <div class="toolbar">
      <div class="row">
        <span class="badge"><EyeOff :size="15" /> 双侧盲评</span>
        <span>已保存 {{ done }} / {{ review.total }} 题</span>
        <progress :value="done" :max="review.total" aria-label="盲评完成进度" />
      </div>
      <button class="btn" :disabled="busy" @click="finish(false)">放弃本次盲评</button>
    </div>
    <template v-if="item">
      <section class="panel prompt">
        <div class="toolbar">
          <div class="row pager">
            <button class="btn" :disabled="busy || !position" aria-label="上一题" @click="jump(position - 1)"><ChevronLeft :size="17" /></button>
            <select :value="position" aria-label="跳转题目" :disabled="busy" @change="choose">
              <option v-for="(row, index) in items" :key="row.id" :value="index">
                第 {{ index + 1 }} 题 · {{ isScored(row) ? '已评' : '待评' }}
              </option>
            </select>
            <button class="btn" :disabled="busy || position === items.length - 1" aria-label="下一题" @click="jump(position + 1)"><ChevronRight :size="17" /></button>
          </div>
          <span class="muted">每题随机排列，仅依据回答与原文独立判定。</span>
        </div>
        <h2 ref="question" tabindex="-1">{{ item.question }}</h2>
        <details v-if="item.reference?.length" open>
          <summary><BookOpen :size="15" /> 参考原文 · {{ item.reference.length }} 条</summary>
          <ol><li v-for="(text, index) in item.reference" :key="index">{{ text }}</li></ol>
        </details>
        <p v-else class="muted">此题未提供参考原文，请留意证据是否充分。</p>
      </section>
      <form class="stack" @submit.prevent="save">
        <div class="answers" :key="item.id">
          <section v-for="(side, i) in item.sides" :key="i" class="panel side" :aria-label="'回答 ' + sideName(i)">
            <h3><span class="letter">{{ sideName(i) }}</span>回答 {{ sideName(i) }}</h3>
            <p class="reply">{{ side.answer || '无回答内容' }}</p>
            <details v-if="side.citations?.length" open>
              <summary>引文 · {{ side.citations.length }} 条</summary>
              <p v-for="(cite, j) in side.citations" :key="j" class="quote">
                <strong>[{{ cite.id ?? j + 1 }}] {{ cite.locator }}</strong> {{ cite.quote }}
              </p>
            </details>
            <fieldset :disabled="busy" class="assessment">
              <legend class="sr-only">回答 {{ sideName(i) }} 的评分</legend>
              <div v-if="side.claims?.length">
                <strong>主张有原文支持吗？</strong>
                <fieldset v-for="(claim, j) in side.claims" :key="j" class="claim">
                  <legend>
                    {{ j + 1 }}. {{ claim.text }}
                    <small v-if="claim.citationIds?.length" class="muted">[{{ claim.citationIds.join('、') }}]</small>
                  </legend>
                  <div class="choices">
                    <label v-for="[value, title] in levels" :key="String(value)">
                      <input v-model="drafts[i].support[j]" :name="'support-' + i + '-' + j" type="radio" :value="value">
                      <span>{{ title }}</span>
                    </label>
                  </div>
                </fieldset>
              </div>
              <label class="outcome">实际回答方式
                <select v-model="drafts[i].outcome" required>
                  <option value="" disabled>请选择回答方式</option>
                  <option v-for="option in outcomes" :key="option" :value="option">{{ outcomesZh[option] || option }}</option>
                </select>
              </label>
              <fieldset>
                <legend>零容忍风险 <small class="muted">可多选</small></legend>
                <div class="risks">
                  <label v-for="(title, key) in tags" :key="key">
                    <input v-model="drafts[i].tags" type="checkbox" :value="key">{{ title }}
                  </label>
                </div>
              </fieldset>
              <fieldset>
                <legend>整题判定</legend>
                <div class="choices">
                  <label v-for="[value, title] in ratings" :key="value">
                    <input v-model="drafts[i].rating" :name="'rating-' + i" type="radio" :value="value">
                    <span>{{ title }}</span>
                  </label>
                </div>
              </fieldset>
              <label class="notes">判定说明 <small class="muted">{{ drafts[i].note.length }} / 300</small>
                <textarea v-model="drafts[i].note" rows="2" maxlength="300" placeholder="选填，可记录有争议的主张或遗漏的条件"></textarea>
              </label>
              <span v-if="problems[i]" class="hint">{{ problems[i] }}</span>
              <span v-else class="complete"><Check :size="15" /> 本侧评分完整</span>
            </fieldset>
          </section>
        </div>
        <div class="toolbar panel actions">
          <span aria-live="polite" class="muted">{{ changed ? '本题有未保存的修改' : notice || '保存后可随时续评，锁定前可修改。' }}</span>
          <div class="row">
            <button v-if="!savedAll || changed" class="btn primary" type="submit" :disabled="!ready">
              <Save :size="16" />{{ done + (isScored(item) ? 0 : 1) === items.length ? '保存本题' : '保存并评下一题' }}
            </button>
            <button v-if="savedAll" class="btn primary" type="button" :disabled="busy || changed" @click="finish(true)">
              <LockKeyhole :size="16" />锁定并查看对比
            </button>
          </div>
        </div>
      </form>
    </template>
    <p v-else-if="!error" role="status" class="muted">{{ busy ? '正在读取盲评题目…' : '当前没有可评题目。' }}</p>
    <div v-if="error" class="alert" role="alert">
      {{ error }}
      <button v-if="!item" :disabled="busy" class="btn" @click="load">重新加载</button>
    </div>
  </div>
</template>

<style scoped>
.blind { overflow-wrap:anywhere; min-width:0 }
progress { width:105px; height:8px; accent-color:var(--teal) }
.prompt h2 { font-size:18px; line-height:1.55; margin:16px 0; scroll-margin:90px }
.prompt h2:focus { outline:none }
.pager { gap:6px }
.pager button { padding-inline:9px }
.pager select { width:auto }
.answers { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:16px }
.side { min-width:0; display:flex; flex-direction:column }
.side h3,.hint,.complete { margin:0; display:flex; gap:8px; align-items:center }
.letter { display:grid; place-items:center; width:28px; height:28px; background:var(--teal); color:white; border-radius:7px; font-size:15px }
.reply { white-space:pre-wrap; line-height:1.8; margin:16px 0 }
details { padding:10px 12px; border-radius:8px; background:var(--wash); font-size:13px }
summary { cursor:pointer; color:var(--teal); font-weight:600 }
summary svg { vertical-align:middle }
ol { margin:8px 0 0; padding-left:1.6em; line-height:1.8 }
.quote { margin:8px 0 0; line-height:1.7; white-space:pre-wrap }
fieldset { border:0; padding:0; min-width:0; margin:0 }
legend { max-width:100%; padding:0; margin-bottom:8px }
.assessment { display:grid; gap:16px; padding-top:16px; margin-top:16px; border-top:1px solid var(--line) }
.assessment legend,.outcome,.notes { font-weight:600 }
.claim { margin-top:10px }
.assessment .claim legend { font-weight:400 }
.choices { display:flex; gap:6px }
.choices label { flex:1; position:relative }
.choices input { position:absolute; inset:0; opacity:0; cursor:pointer; width:100%; height:100%; margin:0 }
.choices span { min-height:38px; display:grid; place-items:center; font-size:13px; background:var(--panel); border:1px solid var(--line); border-radius:7px }
.choices label:hover span { border-color:var(--teal) }
.choices :focus-visible + span { outline:2px solid var(--teal); outline-offset:2px }
.choices :checked + span { color:var(--teal); border-color:currentColor; background:color-mix(in srgb, currentColor 7%, var(--panel)); font-weight:600 }
.choices label:nth-child(2) :checked + span { color:var(--red) }
.choices label:nth-child(3) :checked + span { color:var(--amber) }
.risks { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(150px,100%),1fr)); gap:5px 10px }
.risks label { display:flex; gap:7px; align-items:center; min-height:28px; font-size:13px; cursor:pointer }
.risks input { width:15px; height:15px; margin:0; flex-shrink:0; accent-color:var(--red) }
.outcome select,.notes textarea { display:block; width:100%; margin-top:7px; font-weight:400 }
.notes small { float:right; font-weight:400 }
.hint,.complete { font-size:13px }
.hint { color:var(--amber) }
.complete { color:var(--teal) }
.sr-only { position:absolute; width:1px; height:1px; overflow:hidden; clip-path:inset(50%) }
@media (max-width:920px) {
  .answers { grid-template-columns:1fr }
  .choices span { min-height:44px }
  .risks label { min-height:36px }
  .actions .btn { flex:1 }
}
</style>
