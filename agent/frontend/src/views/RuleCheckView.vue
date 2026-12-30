<script setup>
import { ref, computed, watch, nextTick, inject, onMounted, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import QuestionOptions from '../components/rule-check/QuestionOptions.vue'
import TaskContext from '../components/rule-check/TaskContext.vue'
import { useStudentContext } from '../state/use-student-context.js'
import RuleHeader from '../components/rule-check/RuleHeader.vue'
import RuleLogin from '../components/rule-check/RuleLogin.vue'
import RuleWelcome from '../components/rule-check/RuleWelcome.vue'
import RuleComposer from '../components/rule-check/RuleComposer.vue'
import RuleAnswer from '../components/rule-check/RuleAnswer.vue'
import RuleOriginal from '../components/rule-check/RuleOriginal.vue'
import UiPopover from '../components/ui/UiPopover.vue'
import UiBadge from '../components/ui/UiBadge.vue'
import UiButton from '../components/ui/UiButton.vue'
import UiNotice from '../components/ui/UiNotice.vue'
import { ruleTaskClient } from '../api/rule-task.js'
import { ruleCheckSession } from '../state/rule-check-session.js'
import { createRuleTaskWorkflow } from '../state/rule-task-workflow.js'
import { ruleCheckConditionLabel } from '../state/rule-check-labels.js'

const route = useRoute()
const router = useRouter()
const SESSION_QUERY_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const runtime = inject('rule-task-runtime', null)
// 受控试点 v2 已封锁 /tasks/runtime 调试接口，前端不再在加载或登录后探测宿主执行模式。
const simulated = computed(() => runtime?.simulated ?? import.meta.env.VITE_DEMO_MODE === 'simulated')
const httpFixture = runtime?.httpFixture ?? import.meta.env.VITE_DEMO_MODE === 'http-fixture'
const session = runtime?.session || ruleCheckSession
const api = runtime?.client || ruleTaskClient
// 持久会话模式仅由入口类型决定，与历史列表是否加载成功解耦；模拟/fixture/注入测试运行时保持非持久兼容。
const persistentSessions = !simulated.value && !httpFixture
  && (runtime ? Boolean(runtime.persistentSessions) : typeof api.listSessions === 'function')
const flow = runtime?.workflow || createRuleTaskWorkflow({ client: api, session, persistentSessions })
const state = flow.state

const username = ref('')
const password = ref('')
const rememberMe = ref(true)
const question = ref('')
const choice = ref('')
const loginError = ref('')
const loginBusy = ref(false)
const authChecking = ref(!runtime)
// 原文请求凭据随任务一起撤回，面板也随之关闭，避免恢复任务时留下空壳。
const originalOpen = computed(() => !!state.originalToken)
let alive = true

const student = computed(() => session.state.actor?.role === 'USER')
const persistentSessionsActive = computed(() => student.value && persistentSessions
  && !session.state.identityBusy && !authChecking.value)
const contextOwner = computed(() => student.value && !runtime && !simulated.value && !httpFixture
  && !session.state.identityBusy && !authChecking.value ? session.state.actor.userId : null)
const {
  memory, skills, choices, skill, taskContext, canFollowUp, followUp, optionsForQuestion, resetOptions,
  suggestion, saving, saveMessage, saveSuggestion
} = useStudentContext(api, contextOwner, state)
const result = computed(() => state.evidenceUnavailable ? null : state.snapshot?.result)
const nextCondition = computed(() => result.value?.items.flatMap(item => item.clarification)[0])
const active = computed(() => !!state.ticket && !state.historyReadOnly && (!state.snapshot || state.snapshot.taskStatus === 'ACTIVE'))
const hasConversation = computed(() => !!state.question || !!state.ticket || !!state.pending || state.historyReadOnly)
const waitingForClarification = computed(() => !state.historyReadOnly && state.snapshot?.taskStatus === 'WAITING_USER')
const hasClarificationForm = computed(() => waitingForClarification.value && !!nextCondition.value)
const terminal = computed(() => ['RESOLVED', 'STOPPED', 'FAILED'].includes(state.snapshot?.taskStatus) || (state.historyReadOnly && (state.evidenceUnavailable || state.historyClarificationExpired)))
const composerDisabled = computed(() => authChecking.value || session.state.identityBusy || state.busy || !!state.pending || active.value || waitingForClarification.value)
const sessionItems = computed(() => state.sessionItems || [])
const historyEvidenceInvalid = computed(() => state.historyReadOnly && state.historyEvidenceState === 'INVALIDATED')
const historyEvidenceUnavailable = computed(() => state.historyReadOnly && state.historyEvidenceState === 'UNAVAILABLE')

const hasProcessingFailure = computed(() => !!result.value?.items.some(item => item.issues.some(issue => issue.kind === 'PROCESSING_FAILURE')))
const answerKind = computed(() => {
  if (state.snapshot?.taskStatus === 'WAITING_USER') return 'clarification'
  if (state.snapshot?.taskStatus === 'STOPPED') return 'stopped'
  if (state.snapshot?.taskStatus === 'FAILED' || hasProcessingFailure.value) return 'failure'
  if (result.value?.coverage === 'COMPLETE') return 'complete'
  if (result.value?.coverage === 'PARTIAL') return 'partial'
  return 'unknown'
})
// 主张编号仅在子问题内唯一，不能因跨题重号而漏掉条件或依据。
// 只在同一子问题的连续主张间省去重复条件，不将不同范围合成整篇回答的前提。
const claimRows = computed(() => (result.value?.items || []).flatMap(item => {
  let previous = ''
  return item.claims.map(claim => {
    const entries = Object.entries(claim.when || {})
    const key = JSON.stringify(entries.sort(([a], [b]) => a.localeCompare(b)))
    const condition = entries.length && previous !== key ? conditionSummary(claim.when) : ''
    previous = key
    return { item, claim, condition }
  })
}))
// 结论优先：有已发布 claim 时，标题直接用第一条 claim 的原文，而不是“查证结果”这类状态词。
// 标题只是把已发布内容提前展示，不生成新结论；没有 claim 时仍回到描述状态的中性标题。
const leadClaim = computed(() => claimRows.value[0])
const usesConclusionTitle = computed(() =>
  !!leadClaim.value && (answerKind.value === 'complete' || answerKind.value === 'partial'))
const answerTitle = computed(() => usesConclusionTitle.value
  ? leadClaim.value.claim.text
  : ({
      clarification: '需要确认一个条件',
      stopped: '本次查证已停止',
      failure: '这次查证没有完成',
      complete: '查证结果',
      partial: '目前只能确认部分内容',
      unknown: '暂时无法确认'
    })[answerKind.value])
const remainingClaims = computed(() => usesConclusionTitle.value ? claimRows.value.slice(1) : claimRows.value)
const evidenceFor = (subquestionId, targetId, role) => result.value
  ? result.value.evidenceRelations
      .filter(relation => relation.subquestionId === subquestionId && relation.targetId === targetId && relation.role === role)
      .map(relation => result.value.evidence.find(evidence => evidence.id === relation.evidenceId))
      .filter(Boolean)
  : []
// 行内引用只取 CLAIM 用途的已发布证据；其他用途（澄清/冲突/范围）不是“支持该结论”的依据。
const claimCitations = (item, claim) => evidenceFor(item.id, claim.id, 'CLAIM')
const answerStatus = computed(() => ({
  clarification: '需要补充',
  stopped: '已停止',
  failure: '处理未完成',
  complete: '已找到依据',
  partial: '部分确认',
  unknown: '尚无法确认'
})[answerKind.value])

const identityMessage = computed(() => session.state.reason === 'LOGOUT_UNCONFIRMED' ? '退出尚未确认，请重试退出。'
  : session.state.reason === 'LOGIN_UNCONFIRMED' ? '登录结果尚未确认，请先核对登录状态。'
  : session.state.reason === 'IDENTITY_CHANGED_ELSEWHERE' ? '登录状态已在其他窗口变更，请重新登录。'
  : session.state.reason === 'AUTH_EXPIRED' ? '登录已失效，请重新登录。' : '')

const originalParts = computed(() => {
  const original = state.original
  if (!original) return { before: '', quote: '', after: '' }
  const value = original.contextText
  const start = original.quoteStartInclusive - original.contextStartInclusive
  const end = original.quoteEndExclusive - original.contextStartInclusive
  if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || start < 0 || end <= start || end > value.length) {
    return { before: value, quote: '', after: '' }
  }
  return { before: value.slice(0, start), quote: value.slice(start, end), after: value.slice(end) }
})

const originalLink = computed(() => {
  const value = state.original?.safeSourceUrl
  if (!value) return null
  try {
    const url = new URL(value)
    return url.protocol === 'https:' && !url.username && !url.password && (!url.port || url.port === '443') ? value : null
  } catch {
    return null
  }
})

const issueLabels = {
  DATA_GAP: '资料缺口',
  CLARIFICATION: '需要补充条件',
  PROCESSING_FAILURE: '处理未完成',
  SCOPE_LIMIT: '适用范围待确认',
  CONFLICT: '依据存在冲突',
  REPLAY_MISS: '回放未覆盖'
}
const sampleQuestions = computed(() => simulated.value
  ? ['我这门选修课没过，能不能重修？']
  : [
      '公共选修课有什么学分要求？',
      '期末生病来不及考，缓考怎么申请？',
      '缺课超过三分之一会被取消考试资格吗？',
      '挂科重修或受过处分，会影响拿学位证吗？'
    ])

const restoredTask = computed(() => state.question === '已恢复的查证任务')
const displayQuestion = computed(() => {
  if (!restoredTask.value) return state.question || '校园规则问题'
  const entry = state.ticket?.taskId
    ? (state.recent || []).find(item => item.taskId === state.ticket.taskId)
    : null
  return entry?.preview || '已恢复的查证任务'
})

// 按用途关系汇总证据条目，并保留 1-based 序号供行内引用与「依据与原文」对齐。
const roleLabels = { CLAIM: '支持本条结论', CLARIFICATION: '用于澄清条件', SCOPE: '限定适用范围', CONFLICT: '与其他依据冲突' }
const evidenceRows = computed(() => {
  if (!result.value) return []
  const roles = new Map()
  for (const relation of result.value.evidenceRelations) {
    if (!roles.has(relation.evidenceId)) roles.set(relation.evidenceId, new Set())
    roles.get(relation.evidenceId).add(relation.role)
  }
  return result.value.evidence.map((evidence, index) => ({
    evidence,
    index: index + 1,
    roles: [...(roles.get(evidence.id) || [])]
  }))
})
const evidenceIndex = evidenceId => evidenceRows.value.find(row => row.evidence.id === evidenceId)?.index || 1
const selectedRow = computed(() => evidenceRows.value.find(row => row.evidence.originalToken === state.originalToken))

function conditionName(key) {
  if (key === 'courseType') return '课程类型'
  if (key === 'cohort') return '入学年级'
  if (key === 'educationLevel') return '培养层次'
  if (key === 'grade') return '年级'
  if (key === 'semester') return '学期'
  return '适用条件'
}
function conditionSummary(conditions) {
  if (Object.keys(conditions).length === 1 && ['PUBLIC', 'PROFESSIONAL'].includes(conditions.courseType)) {
    return '适用于' + ruleCheckConditionLabel('courseType', conditions.courseType) + '。'
  }
  return Object.entries(conditions || {})
    .map(([key, value]) => conditionName(key) + '：' + ruleCheckConditionLabel(key, value))
    .join('；')
}

watch(() => state.snapshot, () => {
  choice.value = ''
})
watch(() => session.state.epoch, () => {
  question.value = ''
  username.value = ''
  password.value = ''
  choice.value = ''
  loginError.value = ''
}, { flush: 'sync' })

function syncSessionQuery(sessionId) {
  if (runtime || !router) return
  const current = typeof route?.query?.session === 'string' ? route.query.session : null
  const target = sessionId || null
  if (current === target) return
  const nextQuery = { ...(route?.query || {}) }
  if (target) nextQuery.session = target
  else delete nextQuery.session
  router.replace({ query: nextQuery }).catch(() => {})
}
watch(() => state.activeSessionId, sessionId => {
  if (persistentSessionsActive.value || !sessionId) syncSessionQuery(sessionId)
})

async function hydrateAfterAuth() {
  if (!alive) return
  if (persistentSessionsActive.value && router) {
    await flow.loadSessions()
    if (!alive) return
    const requested = typeof route?.query?.session === 'string' && SESSION_QUERY_RE.test(route.query.session)
      ? route.query.session : null
    if (requested) {
      await flow.openSession(requested)
      if (alive && !state.activeSessionId) syncSessionQuery(null)
      return
    }
  }
  await flow.restoreLatest()
}

onMounted(async () => {
  if (runtime || session.state.identityBusy) {
    authChecking.value = false
    return
  }
  await checkLogin()
  if (alive) await hydrateAfterAuth()
})
onUnmounted(() => {
  alive = false
  password.value = ''
  flow.dispose()
})

async function login() {
  if (loginBusy.value || session.state.identityBusy || session.state.reason === 'LOGIN_UNCONFIRMED') return
  loginBusy.value = true
  loginError.value = ''
  const pending = api.login(username.value.trim(), password.value, rememberMe.value)
  const epoch = session.state.epoch
  session.state.reason = 'LOGIN_UNCONFIRMED'
  try {
    await pending
    if (session.state.epoch === epoch) session.state.reason = ''
    if (alive) await hydrateAfterAuth()
  } catch (error) {
    if (error.code !== 'STALE_RESPONSE') {
      const unknown = error.code === 'NETWORK_UNAVAILABLE' || error.code === 'BAD_RESPONSE'
      if (!unknown && session.state.epoch === epoch) session.state.reason = ''
      if (alive && !unknown) loginError.value = error.status === 401
        ? '登录未成功，请检查账号和密码。'
        : '登录暂不可用，请稍后再试。'
    }
  } finally {
    password.value = ''
    if (alive) loginBusy.value = false
  }
}
async function checkLogin() {
  if (session.state.identityBusy) return
  authChecking.value = true
  loginError.value = ''
  try {
    await api.me()
    if (alive) session.state.reason = ''
  } catch (error) {
    if (alive && error.code !== 'STALE_RESPONSE' && error.status !== 401) {
      loginError.value = '暂时无法核对登录状态，请稍后重试。'
    }
  } finally {
    if (alive) authChecking.value = false
  }
}
async function logout() {
  loginError.value = ''
  if (flow.newSession) flow.newSession()
  else flow.reset()
  syncSessionQuery(null)
  try {
    await api.logout()
  } catch (error) {
    if (alive && error.code !== 'STALE_RESPONSE') loginError.value = '退出尚未确认，请重试退出。'
  }
}
async function submitQuestion() {
  if (composerDisabled.value) return
  const value = question.value.trim()
  if (!value) return
  const pending = flow.start(value, optionsForQuestion())
  resetOptions()
  question.value = ''
  await pending
}
function useExample(value) {
  if (composerDisabled.value) return
  if (question.value.trim() && question.value !== value && !window.confirm('用示例替换正在编辑的问题？')) return
  question.value = value
  nextTick(() => appEl.value?.querySelector('#question-home')?.focus())
}
function newQuestion(prefill) {
  if (active.value || state.pending || state.busy) return
  if (flow.newSession) flow.newSession()
  else flow.reset()
  syncSessionQuery(null)
  resetOptions()
  // 依据变化后的重查保留原问题：预填输入框由用户确认提交，仍走 start() 生成新 clientRequestId。
  question.value = typeof prefill === 'string' ? prefill : ''
  choice.value = ''
  nextTick(() => appEl.value?.querySelector('#question-home')?.focus())
}
async function openSession(sessionId) {
  if (!flow.openSession) return
  await flow.openSession(sessionId)
  if (alive) syncSessionQuery(state.activeSessionId)
}
async function renameSession({ sessionId, title }) {
  if (flow.renameSession) await flow.renameSession(sessionId, title)
}
async function deleteSession(sessionId) {
  if (!flow.deleteSession) return
  await flow.deleteSession(sessionId)
  if (alive && !state.activeSessionId) syncSessionQuery(null)
}
async function loadMoreSessions() {
  if (flow.loadSessions) await flow.loadSessions({ append: true })
}
async function retryHistoryCheck() {
  if (state.activeSessionId && flow.openSession) await flow.openSession(state.activeSessionId)
}
async function retryOriginal() {
  if (state.originalToken) await flow.openOriginal(state.originalToken)
}
// 只在用户点按时从当前快照取凭据。关闭或被撤回时，不把旧任务的焦点带到新任务。
let returnPoint
function showOriginal({ id, trigger }) {
  const row = evidenceRows.value.find(item => item.evidence.id === id)
  if (!row) return
  if (trigger) {
    const scroll = appEl.value.querySelector('.conversation-scroll')
    returnPoint = { trigger, scroll, top: scroll.scrollTop }
  }
  flow.openOriginal(row.evidence.originalToken)
}
watch(originalOpen, async open => {
  if (open) {
    await nextTick()
    returnPoint?.trigger.scrollIntoView({ block: 'nearest' })
    return
  }
  const point = returnPoint
  returnPoint = null
  await nextTick()
  if (state.evidenceUnavailable) {
    appEl.value?.querySelector('.notice-banner button')?.focus()
  } else if (point?.trigger.isConnected) {
    point.scroll.scrollTop = point.top
    point.trigger.focus({ preventScroll: true })
    if (point.trigger.getBoundingClientRect().top < point.scroll.getBoundingClientRect().top ||
        point.trigger.getBoundingClientRect().bottom > point.scroll.getBoundingClientRect().bottom) {
      point.trigger.scrollIntoView({ block: 'nearest' })
    }
  }
})

const appEl = ref(null)
// 移动端消息区可能比整块澄清面板矮：进入澄清时把面板（含“确认并继续”）滚进可见范围。
// 只在操作区确实被裁掉时才动滚动位置，避免覆盖用户自己的滚动，也不改变 DOM 顺序与业务状态。
async function revealClarification() {
  if (typeof window === 'undefined') return
  await nextTick()
  const scroller = appEl.value?.querySelector('.conversation-scroll')
  const panel = appEl.value?.querySelector('.clarification-form')
  if (!scroller || !panel) return
  const box = scroller.getBoundingClientRect()
  const rect = panel.getBoundingClientRect()
  // 滚动边缘有渐隐，确认操作需要进入完全可见的区域。
  const scrollStyle = window.getComputedStyle(scroller)
  const visibleTop = box.top + (parseFloat(scrollStyle.scrollPaddingTop) || 0)
  const visibleBottom = box.bottom - (parseFloat(scrollStyle.scrollPaddingBottom) || 0)
  if (rect.top >= visibleTop && rect.bottom <= visibleBottom) return
  // 只补足“操作区被裁掉”的那一段：滚太多会让问题标题和状态行一起离开视野。
  const needed = rect.bottom - visibleBottom
  const maxScroll = rect.top - visibleTop
  scroller.scrollTop += Math.max(0, Math.min(needed, maxScroll))
}
watch(
  hasClarificationForm,
  active => { if (active) revealClarification() },
  { immediate: true, flush: 'post' }
)
</script>

<template>
  <main ref="appEl" class="rule-app za-shell" :class="{ 'chat-page': student, 'rule-app--conversation': hasConversation && student }">
    <RuleHeader
      :chat="student"
      :actor="session.state.actor"
      :identity-busy="session.state.identityBusy"
      :can-ask-new="hasConversation && student"
      :new-question-disabled="authChecking || state.busy || !!state.pending || active"
      :recent-tasks="student ? state.recent : []"
      :recent-disabled="state.busy || !!state.pending || active || session.state.identityBusy"
      :sessions="student ? state.sessions : []"
      :sessions-enabled="student && state.sessionsEnabled"
      :sessions-busy="state.sessionsBusy"
      :sessions-has-more="!!state.sessionsNextCursor"
      :sessions-error="state.sessionsError"
      :active-session-id="state.activeSessionId"
      @resume="flow.resume"
      @open-session="openSession"
      @load-more-sessions="loadMoreSessions"
      @rename-session="renameSession"
      @delete-session="deleteSession"
      @logout="logout"
      @new-question="newQuestion"
    />

    <UiNotice v-if="student && state.error && !hasConversation" as="p" class="shell-notice" variant="danger" role="alert">{{ state.error }}</UiNotice>

    <UiNotice v-if="httpFixture" as="p" class="shell-notice" variant="info" role="status" data-testid="http-fixture-notice">
      本机 HTTP FIXTURE 验收：身份、规则和答案均为合成测试数据，模型调用为零；不代表真实在线问答能力。
    </UiNotice>
    <UiNotice v-if="simulated" as="p" class="shell-notice" variant="info" role="status">
      工程模拟：仅支持下方固定问题，不调用在线模型。示例：我这门选修课没过，能不能重修？可补充公共选修课或专业选修课；仅验证历史资料的查证流程。
    </UiNotice>

    <RuleLogin v-if="!session.state.actor" v-model:username="username" v-model:password="password" v-model:remember-me="rememberMe" :auth-checking="authChecking" :login-busy="loginBusy" :identity-busy="session.state.identityBusy" :reason="session.state.reason" :login-error="loginError" :identity-message="identityMessage" @login="login" @logout="logout" @check-login="checkLogin" />

    <UiNotice v-else-if="!student" class="access-notice" variant="warn" role="status">
      当前账号不是学生查证身份，请退出后使用学生查证身份登录。
    </UiNotice>

    <RuleWelcome v-else-if="!hasConversation" v-model:question="question" :composer-disabled="composerDisabled" :busy="state.busy" :sample-questions="sampleQuestions" @submit="submitQuestion" @example="useExample">
      <QuestionOptions v-model:choices="choices" v-model:skill="skill" :memory="memory" :skills="skills" :disabled="composerDisabled" />
    </RuleWelcome>

    <section v-else class="conversation-layout" :class="{ 'conversation-layout--with-original': originalOpen }" aria-label="规则查证对话">
      <div class="conversation-main">
        <!-- 只有查证报告流进入滚动区，底部输入区留在滚动区之外，避免长回答顶走输入框。 -->
        <div class="conversation-scroll">
          <div v-for="item in sessionItems" :key="item.taskId" class="history-item-archive" data-testid="history-archive-item">
            <header class="question-bar" aria-label="历史提问">
              <span class="question-bar-label">查证问题</span>
              <p class="question-bar-text">{{ item.question }}</p>
            </header>
            <div class="history-archive-answer">
              <template v-if="item.evidenceState === 'INVALIDATED' || item.evidenceState === 'UNAVAILABLE'">
                <UiNotice variant="warn" role="status">
                  {{ item.evidenceState === 'INVALIDATED'
                    ? '该条历史记录引用的资料已撤回、变更或版本更新，旧回答不再作为有效证据展示。'
                    : '暂时无法核验该条历史记录引用的依据，已暂停展示。' }}
                </UiNotice>
              </template>
              <template v-else-if="item.clarificationExpired">
                <p>该次待补充条件已过期或属于其他登录会话。</p>
              </template>
              <template v-else-if="item.snapshot?.result">
                <p v-for="claim in item.snapshot.result.items.flatMap(sub => sub.claims)" :key="claim.id">{{ claim.text }}</p>
                <p v-if="!item.snapshot.result.items.some(sub => sub.claims.length)">当时未得出可确认结论。</p>
              </template>
              <p v-else>当时未完成查证。</p>
              <div class="history-archive-meta">
                <span>历史记录</span>
                <span v-if="item.evidenceState === 'VALID'">已重新核验依据</span>
              </div>
            </div>
          </div>

          <header class="question-bar" aria-label="本次提问">
            <span class="question-bar-label">查证问题</span>
            <p class="question-bar-text" data-testid="question-heading" :title="displayQuestion">{{ displayQuestion }}</p>
            <UiBadge v-if="state.historyReadOnly" variant="neutral" class="question-bar-tag" data-testid="history-readonly-badge">历史记录</UiBadge>
            <UiBadge v-else-if="restoredTask && displayQuestion !== '已恢复的查证任务'" variant="neutral" class="question-bar-tag">已恢复</UiBadge>
          </header>

          <UiNotice v-if="state.historyReadOnly && !state.evidenceUnavailable && !state.historyClarificationExpired"
            variant="info" role="status" class="history-inline-notice" data-testid="history-archive-notice">
            <span>历史记录仅供阅读，不会作为多轮对话记忆。</span>
            <UiButton v-if="historyEvidenceUnavailable" variant="secondary" size="sm" @click="retryHistoryCheck">重试核验</UiButton>
          </UiNotice>

          <UiNotice v-if="state.historyClarificationExpired"
            variant="info" role="status" class="history-inline-notice" data-testid="history-clarification-expired">
            <span>该次待补充的澄清已超过有效期或属于其他登录会话{{ state.historyClarificationQuestion ? '（' + state.historyClarificationQuestion + '）' : '' }}，请重新发起查证。</span>
            <template #action>
              <UiButton variant="secondary" size="sm" @click="newQuestion(state.question)">用原问题重新查证</UiButton>
            </template>
          </UiNotice>

          <RuleAnswer
            :detailed="memory?.detail === 'DETAILED'" v-model:choice="choice" :state="state" :result="result"
            :active="active" :identity-busy="session.state.identityBusy"
            :answer-kind="answerKind" :answer-status="answerStatus" :answer-title="answerTitle"
            :lead-claim="usesConclusionTitle ? leadClaim : null" :remaining-claims="remainingClaims"
            :claim-citations="claimCitations" :evidence-index="evidenceIndex"
            :evidence-rows="evidenceRows" :selected-evidence-id="selectedRow?.evidence.id"
            :role-labels="roleLabels" :terminal="terminal" :has-processing-failure="hasProcessingFailure"
            :issue-labels="issueLabels" :waiting-for-clarification="waitingForClarification"
            :next-condition="nextCondition"
            @cancel="flow.cancel" @recover="flow.recover" @abandon="flow.abandonPending"
            @refresh="flow.refresh" @new-question="newQuestion" @clarify="flow.clarify"
            @show-original="showOriginal"
            @submit-feedback="({ rating, reason }) => flow.submitFeedback(rating, reason)"
          >
            <template v-if="taskContext" #context>
              <TaskContext :context="taskContext" :skills="skills" />
            </template>
            <template #memory>
              <div v-if="!state.historyReadOnly && (suggestion || saveMessage)" class="flex items-center flex-wrap gap-2 text-[13px] text-ink-secondary" data-testid="memory-suggestion">
                <template v-if="suggestion">
                  <span>将本题提到的「<strong>{{ suggestion }}</strong>」设为提问时的默认资料？</span>
                  <UiButton variant="secondary" size="sm" class="min-h-[40px]" :disabled="saving || state.busy" @click="saveSuggestion">
                    {{ saving ? '正在保存…' : '保存到账户' }}
                  </UiButton>
                </template>
                <p v-if="saveMessage" role="status">{{ saveMessage }}</p>
              </div>
            </template>
          </RuleAnswer>
        </div>

        <RuleComposer v-if="!hasClarificationForm" v-model:question="question" :busy="state.busy" :follow-up="canFollowUp && followUp" :disabled="composerDisabled" :waiting-for-clarification="waitingForClarification" :evidence-unavailable="state.evidenceUnavailable" :terminal="terminal" @submit="submitQuestion">
          <QuestionOptions v-model:follow-up="followUp" :can-follow-up="canFollowUp && !state.historyReadOnly" v-model:choices="choices" v-model:skill="skill" :memory="memory" :skills="skills" :disabled="composerDisabled" />
        </RuleComposer>
      </div>

      <RuleOriginal v-if="originalOpen" :state="state"
        :row="selectedRow" :rows="evidenceRows" :role-labels="roleLabels" @show-original="showOriginal"
        :original-parts="originalParts" :original-link="originalLink" @close="flow.closeOriginal" @retry-original="retryOriginal" />
    </section>

    <footer class="app-footer">
      <UiPopover aria-label="使用说明">
        <template #trigger>
          <button type="button" class="usage-note">仅供参考，以学校正式认定为准</button>
        </template>
        ZhkuAgent 是校园规则查证辅助工具，不替代学校部门的正式认定或办理。
      </UiPopover>
    </footer>
  </main>
</template>

<style src="../styles/rule-check.css"></style>
<style src="../styles/student-chat.css"></style>
