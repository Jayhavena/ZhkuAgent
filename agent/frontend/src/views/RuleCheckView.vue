<script setup>
import { ref, computed, watch, nextTick, inject, onMounted, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import { Info, LogIn, LogOut, RefreshCw } from '@lucide/vue'
import QuestionOptions from '../components/rule-check/QuestionOptions.vue'
import TaskContext from '../components/rule-check/TaskContext.vue'
import { useStudentContext } from '../state/use-student-context.js'
import RuleHeader from '../components/rule-check/RuleHeader.vue'
import RuleWelcome from '../components/rule-check/RuleWelcome.vue'
import RuleComposer from '../components/rule-check/RuleComposer.vue'
import RuleAnswer from '../components/rule-check/RuleAnswer.vue'
import RuleOriginal from '../components/rule-check/RuleOriginal.vue'
import UiPopover from '../components/ui/UiPopover.vue'
import UiBadge from '../components/ui/UiBadge.vue'
import UiButton from '../components/ui/UiButton.vue'
import UiNotice from '../components/ui/UiNotice.vue'
import UiToastRegion from '../components/ui/UiToastRegion.vue'
import { ruleTaskClient } from '../api/rule-task.js'
import { ruleCheckSession } from '../state/rule-check-session.js'
import { createRuleTaskWorkflow } from '../state/rule-task-workflow.js'
import { ruleCheckConditionLabel } from '../state/rule-check-labels.js'
import '../styles/rule-check.css'

const router = useRouter()
const runtime = inject('rule-task-runtime', null)
// 受控试点 v2 已封锁 /tasks/runtime 调试接口，前端不再在加载或登录后探测宿主执行模式。
const simulated = computed(() => runtime?.simulated ?? import.meta.env.VITE_DEMO_MODE === 'simulated')
const httpFixture = runtime?.httpFixture ?? import.meta.env.VITE_DEMO_MODE === 'http-fixture'
const session = runtime?.session || ruleCheckSession
const api = runtime?.client || ruleTaskClient
const flow = runtime?.workflow || createRuleTaskWorkflow({ client: api, session })
const state = flow.state

const question = ref('')
const pendingExample = ref('')
const choice = ref('')
const loginError = ref('')
const authChecking = ref(!runtime)
// 原文请求凭据随任务一起撤回，面板也随之关闭，避免恢复任务时留下空壳。
const originalOpen = computed(() => !!state.originalToken)
let alive = true

const student = computed(() => session.state.actor?.role === 'USER')
const contextOwner = computed(() => student.value && !runtime && !simulated.value && !httpFixture
  && !session.state.identityBusy && !authChecking.value ? session.state.actor.userId : null)
const {
  memory, skills, choices, skill, taskContext, canFollowUp, followUp, optionsForQuestion, resetOptions,
  suggestion, saving, saveMessage, saveSuggestion
} = useStudentContext(api, contextOwner, state)
const result = computed(() => state.evidenceUnavailable ? null : state.snapshot?.result)
const nextCondition = computed(() => result.value?.items.flatMap(item => item.clarification)[0])
const active = computed(() => !!state.ticket && (!state.snapshot || state.snapshot.taskStatus === 'ACTIVE'))
const hasConversation = computed(() => !!state.question || !!state.ticket || !!state.pending)
const waitingForClarification = computed(() => state.snapshot?.taskStatus === 'WAITING_USER')
const hasClarificationForm = computed(() => waitingForClarification.value && !!nextCondition.value)
const terminal = computed(() => ['RESOLVED', 'STOPPED', 'FAILED'].includes(state.snapshot?.taskStatus))
const composerDisabled = computed(() => authChecking.value || session.state.identityBusy || state.busy || !!state.pending || active.value || waitingForClarification.value)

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
const questionExpanded = ref(false)
const originalLeaving = ref(false)
const isLongQuestion = computed(() => displayQuestion.value.length > 110 || displayQuestion.value.includes('\n'))
watch(displayQuestion, () => { questionExpanded.value = false })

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
  pendingExample.value = ''
  choice.value = ''
  loginError.value = ''
}, { flush: 'sync' })
watch(question, () => {
  if (pendingExample.value) pendingExample.value = ''
})

// 统一登录入口到 /login：未登录、会话失效或跨标签页退出时自动回到独立登录页，避免维护两套登录表单。
const loginRoute = computed(() => {
  const query = { return: '/rules' }
  if (['IDENTITY_CHANGED_ELSEWHERE', 'AUTH_EXPIRED'].includes(session.state.reason)) {
    query.reason = session.state.reason
  }
  return { path: '/login', query }
})
watch(
  () => [session.state.actor, authChecking.value, session.state.identityBusy, session.state.reason, loginError.value],
  ([actor, checking, transitioning, reason, error]) => {
    if (!alive || runtime || actor || checking || transitioning || reason === 'LOGOUT_UNCONFIRMED' || error) return
    router?.replace(loginRoute.value)
  }
)

onMounted(async () => {
  if (runtime || session.state.identityBusy) {
    authChecking.value = false
    return
  }
  await checkLogin()
  if (alive && session.state.actor) await flow.restoreLatest()
})
onUnmounted(() => {
  alive = false
  flow.dispose()
})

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
  flow.reset()
  try {
    await api.logout()
    if (alive && !runtime) await router?.replace('/login')
  } catch (error) {
    if (alive && error.code !== 'STALE_RESPONSE') loginError.value = '退出尚未确认，请重试退出。'
  }
}
async function submitQuestion() {
  if (composerDisabled.value) return
  const value = question.value.trim()
  if (!value) return
  const epoch = session.state.epoch
  pendingExample.value = ''
  const options = optionsForQuestion()
  await flow.start(value, options)
  if (!alive || session.state.epoch !== epoch) return
  // 受理成功（拿到 ticket）或进入受理未知态（pending）才清空输入框；明确被拒（如 429 频控）时保留原题供原地重试。
  if (state.ticket || state.pending) {
    resetOptions()
    question.value = ''
  }
}
function useExample(value) {
  if (composerDisabled.value) return
  if (question.value.trim() && question.value !== value) {
    pendingExample.value = value
    return
  }
  pendingExample.value = ''
  question.value = value
  nextTick(() => appEl.value?.querySelector('#question-home')?.focus())
}
function confirmExample() {
  if (!pendingExample.value || composerDisabled.value) return
  const nextValue = pendingExample.value
  pendingExample.value = ''
  question.value = nextValue
  nextTick(() => appEl.value?.querySelector('#question-home')?.focus())
}
function cancelExample() {
  pendingExample.value = ''
  nextTick(() => appEl.value?.querySelector('#question-home')?.focus())
}
function newQuestion(prefill) {
  if (active.value || state.pending || state.busy) return
  flow.reset()
  resetOptions()
  pendingExample.value = ''
  // 依据变化后的重查保留原问题：预填输入框由用户确认提交，仍走 start() 生成新 clientRequestId。
  question.value = typeof prefill === 'string' ? prefill : ''
  choice.value = ''
  nextTick(() => appEl.value?.querySelector('#question-home')?.focus())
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
    <UiToastRegion />
    <RuleHeader :chat="student" :actor="session.state.actor" :identity-busy="session.state.identityBusy" :can-ask-new="hasConversation && student" :new-question-disabled="authChecking || state.busy || !!state.pending || active" :recent-tasks="student ? state.recent : []" :active-task-id="state.ticket?.taskId || null" :recent-disabled="state.busy || !!state.pending || active || session.state.identityBusy" @resume="flow.resume" @logout="logout" @new-question="newQuestion" />

    <UiNotice v-if="student && state.error && !hasConversation" as="p" class="shell-notice" variant="danger" role="alert">{{ state.error }}</UiNotice>

    <UiNotice v-if="httpFixture" as="p" class="shell-notice" variant="info" role="status" data-testid="http-fixture-notice">
      本机 HTTP FIXTURE 验收：身份、规则和答案均为合成测试数据，模型调用为零；不代表真实在线问答能力。
    </UiNotice>
    <UiNotice v-if="simulated" as="p" class="shell-notice" variant="info" role="status">
      工程模拟：仅支持下方固定问题，不调用在线模型。示例：我这门选修课没过，能不能重修？可补充公共选修课或专业选修课；仅验证历史资料的查证流程。
    </UiNotice>

    <section v-if="!session.state.actor" class="login-view" aria-labelledby="login-title" data-testid="login-redirect-card">
      <div class="login-card">
        <h1 id="login-title">登录规则查证</h1>
        <p class="field-hint auth-subtitle">使用学生账号登录后即可查证校园规章并核对原文依据。</p>
        <UiNotice v-if="authChecking" class="mt-3">正在核对登录状态…</UiNotice>
        <UiNotice v-else-if="loginError || identityMessage" class="mt-3" variant="warn" role="status" aria-live="polite">{{ loginError || identityMessage }}</UiNotice>
        <div class="auth-redirect-actions">
          <RouterLink v-slot="{ href, navigate }" :to="loginRoute" custom>
            <UiButton as="a" class="login-submit" :href="href" @click="navigate">
              <LogIn :size="16" aria-hidden="true" />前往登录
            </UiButton>
          </RouterLink>
          <UiButton v-if="session.state.reason === 'LOGOUT_UNCONFIRMED'" class="recovery-button" size="sm" variant="secondary" :disabled="session.state.identityBusy" @click="logout">
            <LogOut :size="15" aria-hidden="true" />重试退出
          </UiButton>
          <UiButton v-if="loginError && session.state.reason !== 'LOGOUT_UNCONFIRMED'" class="recovery-button" size="sm" variant="secondary" :disabled="authChecking || session.state.identityBusy" @click="checkLogin">
            <RefreshCw :size="15" aria-hidden="true" />重试核对
          </UiButton>
        </div>
      </div>
    </section>

    <UiNotice v-else-if="!student" class="access-notice" variant="warn" role="status">
      当前账号不是学生查证身份，请退出后使用学生查证身份登录。
    </UiNotice>

    <RuleWelcome v-else-if="!hasConversation" v-model:question="question" :composer-disabled="composerDisabled" :busy="state.busy" :sample-questions="sampleQuestions" :pending-example="pendingExample" @submit="submitQuestion" @example="useExample" @confirm-example="confirmExample" @cancel-example="cancelExample">
      <QuestionOptions v-model:choices="choices" v-model:skill="skill" :memory="memory" :skills="skills" :disabled="composerDisabled" />
    </RuleWelcome>

    <section v-else class="conversation-layout" :class="{ 'conversation-layout--with-original': originalOpen || originalLeaving }" aria-label="规则查证对话">
      <div class="conversation-main">
        <!-- 只有查证报告流进入滚动区，底部输入区留在滚动区之外，避免长回答顶走输入框。 -->
        <div class="conversation-scroll">
          <header class="question-bar" aria-label="本次提问">
            <div class="question-bar-head">
              <span class="question-bar-label">查证问题</span>
              <p class="question-bar-text" :class="{ 'question-bar-text--clamped': isLongQuestion && !questionExpanded }" data-testid="question-heading" :title="displayQuestion">{{ displayQuestion }}</p>
              <UiBadge v-if="restoredTask && displayQuestion !== '已恢复的查证任务'" variant="neutral" class="question-bar-tag">已恢复</UiBadge>
            </div>
            <button v-if="isLongQuestion" type="button" class="question-bar-expand" data-testid="toggle-question-expand" @click="questionExpanded = !questionExpanded">
              {{ questionExpanded ? '收起' : '展开完整问题' }}
            </button>
          </header>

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
              <div v-if="suggestion || saveMessage" class="flex items-center flex-wrap gap-2 text-[13px] text-ink-secondary" data-testid="memory-suggestion">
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

        <RuleComposer
          v-if="!hasClarificationForm"
          v-model:question="question"
          :busy="state.busy"
          :can-stop="active && !!state.ticket && !state.pending"
          :cancel-requested="state.cancelRequested"
          :follow-up="canFollowUp && followUp"
          :disabled="composerDisabled"
          :waiting-for-clarification="waitingForClarification"
          :evidence-unavailable="state.evidenceUnavailable"
          :terminal="terminal"
          @submit="submitQuestion"
          @cancel="flow.cancel"
        >
          <QuestionOptions v-model:follow-up="followUp" :can-follow-up="canFollowUp" v-model:choices="choices" v-model:skill="skill" :memory="memory" :skills="skills" :disabled="composerDisabled" />
        </RuleComposer>
      </div>

      <Transition name="original-panel" @before-leave="originalLeaving = true" @after-leave="originalLeaving = false" @leave-cancelled="originalLeaving = false">
        <RuleOriginal v-if="originalOpen" :state="state"
          :row="selectedRow" :rows="evidenceRows" :role-labels="roleLabels" @show-original="showOriginal"
          :original-parts="originalParts" :original-link="originalLink" @close="flow.closeOriginal" @retry-original="retryOriginal" />
      </Transition>
    </section>

    <footer class="app-footer">
      <UiPopover aria-label="使用说明">
        <template #trigger>
          <button type="button" class="usage-note"><Info :size="13" aria-hidden="true" />仅供参考，以学校正式认定为准</button>
        </template>
        ZhkuAgent 是校园规则查证辅助工具，不替代学校部门的正式认定或办理。
      </UiPopover>
    </footer>
  </main>
</template>
