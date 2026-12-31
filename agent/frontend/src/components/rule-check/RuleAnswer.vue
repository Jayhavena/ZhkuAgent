<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { AlertCircle, AlertTriangle, Check, CheckCircle2, Copy, Flag, RotateCw, Square, ThumbsUp } from '@lucide/vue'
import RuleClarification from './RuleClarification.vue'
import AnswerText from './AnswerText.vue'
import { answerBlocks } from './answer-blocks.js'
import RuleEvidence from './RuleEvidence.vue'
import UiBadge from '../ui/UiBadge.vue'
import UiButton from '../ui/UiButton.vue'
import UiNotice from '../ui/UiNotice.vue'
import { showToast } from '../../state/toast.js'

const props = defineProps([
  'detailed',
  'state',
  'result',
  'active',
  'identityBusy',
  'terminal',
  'answerKind',
  'answerStatus',
  'answerTitle',
  'hasProcessingFailure',
  'issueLabels',
  'waitingForClarification',
  'nextCondition',
  'choice',
  'leadClaim',
  'remainingClaims',
  'claimCitations',
  'evidenceIndex',
  'evidenceRows',
  'selectedEvidenceId',
  'roleLabels'
])
defineEmits(['cancel', 'recover', 'abandon', 'refresh', 'newQuestion', 'update:choice', 'clarify', 'showOriginal', 'submitFeedback'])

const elapsedSeconds = ref(0)
// 客户端延迟 200ms 显示等待条防止快响应闪烁；SSR 渲染保持立即可见以契合服务端断言。
const showProgress = ref(typeof window === 'undefined')
let waitTimer
let progressDelayTimer
function clearProgressDelay() {
  if (progressDelayTimer !== undefined) clearTimeout(progressDelayTimer)
  progressDelayTimer = undefined
}
function resetWait() {
  if (waitTimer !== undefined) clearInterval(waitTimer)
  waitTimer = undefined
  elapsedSeconds.value = 0
}

const hoverPreview = ref(null)
let hoverTimer
function clearHoverPreview() {
  if (hoverTimer !== undefined) clearTimeout(hoverTimer)
  hoverTimer = undefined
  hoverPreview.value = null
}
function scheduleHoverPreview(evidenceId, event) {
  if (typeof window === 'undefined' || !window.matchMedia?.('(hover: hover)').matches) return
  const target = event?.currentTarget
  if (!target) return
  clearHoverPreview()
  const row = (props.evidenceRows || []).find(item => item.evidence.id === evidenceId)
  if (!row) return
  hoverTimer = setTimeout(() => {
    const rect = target.getBoundingClientRect()
    const cardWidth = Math.min(320, window.innerWidth - 24)
    const left = Math.min(Math.max(12, rect.left - 8), window.innerWidth - cardWidth - 12)
    // 默认向下弹出避免遮挡当前正在阅读的结论句，仅底部剩余空间不足时上翻。
    const spaceBelow = window.innerHeight - rect.bottom
    const showAbove = spaceBelow < 170 && rect.top > 180
    const top = showAbove ? Math.max(12, rect.top - 10) : Math.min(window.innerHeight - 12, rect.bottom + 10)
    hoverPreview.value = {
      index: row.index,
      revision: row.evidence.revision,
      quote: row.evidence.quote,
      left,
      top,
      showAbove,
    }
  }, 220)
}

const copiedAnswer = ref(false)
let copyTimer
function resetCopy() {
  if (copyTimer !== undefined) clearTimeout(copyTimer)
  copyTimer = undefined
  copiedAnswer.value = false
}

async function copyConclusion() {
  const lines = (props.result?.items || [])
    .flatMap(item => item.claims.map(claim => claim.text.trim()))
    .filter(Boolean)
  if (!lines.length) return
  try {
    await navigator.clipboard.writeText(lines.join('\n\n'))
    copiedAnswer.value = true
    showToast('已复制结论')
    if (copyTimer !== undefined) clearTimeout(copyTimer)
    copyTimer = setTimeout(() => { copiedAnswer.value = false }, 1800)
  } catch {
    copiedAnswer.value = false
  }
}

onMounted(() => {
  watch(
    () => props.state.cancelRequested ? 'canceling' : (props.state.busy || props.active) ? 'waiting' : 'idle',
    phase => {
      clearProgressDelay()
      if (phase === 'idle') {
        showProgress.value = false
        return resetWait()
      }
      if (phase === 'canceling') {
        showProgress.value = true
        return resetWait()
      }
      progressDelayTimer = setTimeout(() => { showProgress.value = true }, 200)
      // 手机切到后台时定时器可能被限频，按实际经过时间更新。
      const started = Date.now()
      waitTimer = setInterval(() => {
        elapsedSeconds.value = Math.max(0, Math.floor((Date.now() - started) / 1000))
      }, 1000)
    },
    { immediate: true }
  )
})
onBeforeUnmount(() => {
  clearProgressDelay()
  clearHoverPreview()
  resetWait()
  resetCopy()
})

// 反馈只收集固定枚举：不提供自由文本，避免前端把后端不接受的字段带进请求。
const feedbackReasons = [
  { value: 'WRONG_CONCLUSION', label: '结论有误' },
  { value: 'MISSING_CLAUSE', label: '遗漏条款' },
  { value: 'CITATION_MISMATCH', label: '引用不符' },
  { value: 'OUTDATED_RULE', label: '规则过时' },
  { value: 'TABLE_NUMBER_ERROR', label: '表格数值有误' },
  { value: 'OTHER', label: '其他' }
]
const showReasonPicker = ref(false)
const selectedReason = ref('')
// 换任务、结果更新或提交完成后收起原因选择并复位复制与悬停预览状态。
watch(
  [() => props.result, () => props.state?.ticket?.taskId, () => props.state?.feedbackStatus],
  () => { showReasonPicker.value = false; selectedReason.value = ''; resetCopy(); clearHoverPreview() }
)

// 说明性缺口与技术失败必须保持视觉区分：前者用淡琥珀提示，后者用危险态收尾，
// 避免把“处理未完成”误读成“资料不足”。
const gapKinds = new Set(['DATA_GAP', 'SCOPE_LIMIT', 'CONFLICT', 'CLARIFICATION'])
const issueTone = kind => gapKinds.has(kind) ? 'gap' : kind === 'PROCESSING_FAILURE' ? 'failure' : 'neutral'

const statusBadgeVariant = computed(() => ({
  complete: 'ok',
  partial: 'warn',
  clarification: 'warn',
  unknown: 'warn',
  stopped: 'neutral',
  failure: 'danger'
})[props.answerKind] || 'neutral')

const statusBadgeIcon = computed(() => ({
  complete: CheckCircle2,
  partial: AlertTriangle,
  clarification: AlertTriangle,
  unknown: AlertTriangle,
  stopped: Square,
  failure: AlertCircle
})[props.answerKind] || AlertTriangle)

const hasClaims = computed(() => !!props.result?.items.some(item => item.claims.length))
const hasClarificationForm = computed(() => props.waitingForClarification && !!props.nextCondition)
// 只将单项的普通首句提升为标题。多项按发布顺序组织，不能把后面已确认的结论移到缺证项之前。
const quietStatus = computed(() => props.answerKind === 'complete' && props.leadClaim &&
  props.result.publishedVersion === props.state.snapshot.version && props.state.snapshot.execution.mode === 'ONLINE')
const titleLead = computed(() => props.leadClaim && props.result.items.length === 1 &&
  answerBlocks(props.answerTitle)[0].kind === 'plain' ? props.leadClaim : null)
const leadCitations = computed(() => titleLead.value
  ? props.claimCitations(titleLead.value.item, titleLead.value.claim) : [])
const groups = computed(() => {
  const rows = props.leadClaim && !titleLead.value
    ? [props.leadClaim, ...props.remainingClaims] : props.remainingClaims
  return (props.result?.items || []).map(item => {
    const clarify = hasClarificationForm.value && item.clarification.length > 0
    const issues = item.issues.filter(issue => !clarify || issue.kind !== 'CLARIFICATION')
    return {
      item, clarify, issues,
      // 非结论依据也保留所属小问与用途，不能作为“支持结论”的行内角标。
      sources: props.result.evidenceRelations.filter(rel => rel.subquestionId === item.id && rel.role !== 'CLAIM'),
      tone: issues.every(issue => issue.kind === 'PROCESSING_FAILURE') ? 'failure' : 'gap',
      claims: rows.filter(row => row.item.id === item.id)
    }
  })
})
const hasRecoveryNotice = computed(() =>
  !props.state.evidenceUnavailable && (
    !!props.state.error ||
    !!props.state.pending ||
    (!!props.state.abandonedRequest && !props.state.ticket) ||
    (!!props.state.ticket && !props.state.polling && !props.state.busy && !props.state.snapshot)
  )
)
const isSoftRateLimitError = computed(() => /频繁|稍后/.test(props.state.error || ''))
</script>

<template>
  <section class="assistant-turn" aria-label="查证结果" aria-live="polite">
    <div v-if="(state.busy || active) && showProgress" class="progress-bar" role="status">
      <p class="progress-message">
        <span class="breath-dot" aria-hidden="true"></span>
        <span>{{ state.cancelRequested ? '已收到停止请求，正在确认本轮状态…' : '正在查证相关规则…' }}</span>
        <span v-if="!state.cancelRequested && elapsedSeconds >= 1" class="progress-elapsed" aria-live="off">已等待 {{ elapsedSeconds }} 秒</span>
      </p>
      <UiButton
        v-if="active && state.ticket && !state.pending"
        variant="secondary"
        size="sm"
        data-testid="cancel-task"
        :disabled="state.busy || state.cancelRequested || identityBusy"
        @click="$emit('cancel')"
      >
        <Square :size="13" aria-hidden="true" />
        {{ state.cancelRequested ? '正在停止…' : '停止本次查证' }}
      </UiButton>
      <p v-if="!state.cancelRequested && elapsedSeconds >= 4" class="progress-hint">仍在等待查证结果，请勿重复提交。</p>
    </div>

    <UiNotice v-if="state.evidenceUnavailable" variant="warn" role="alert" class="notice-banner flex-wrap items-center">
      <span class="notice-copy">
        <UiBadge variant="warn" class="notice-badge">依据已变化</UiBadge>
        <span class="notice-text"><strong>上一轮结果已暂停展示</strong>：原文依据的资格或版本发生变化，为避免继续展示可能失效的结论，请重新查证。</span>
      </span>
      <template #action>
        <UiButton
          variant="secondary"
          size="sm"
          :disabled="active || state.pending || state.busy"
          @click="$emit('newQuestion', state.lastQuestion)"
        >
          <RotateCw :size="14" aria-hidden="true" />
          {{ state.lastQuestion ? '用原问题重新查证' : '重新查证' }}
        </UiButton>
      </template>
    </UiNotice>

    <UiNotice
      v-if="hasRecoveryNotice"
      :variant="state.error && !isSoftRateLimitError ? 'danger' : 'warn'"
      :role="state.error ? 'alert' : 'status'"
      class="notice-banner flex-wrap items-center"
    >
      <span v-if="state.error" class="notice-text">{{ state.error }}</span>
      <template
        v-if="state.pending || (state.abandonedRequest && !state.ticket) || (state.ticket && !state.polling && !state.busy && (state.error || !state.snapshot))"
        #action
      >
        <span v-if="state.pending" class="notice-actions">
          <UiButton
            variant="secondary"
            size="sm"
            data-testid="recover-request"
            :disabled="state.busy || identityBusy"
            @click="$emit('recover')"
          >
            <RotateCw :size="14" aria-hidden="true" />查询原请求
          </UiButton>
          <!-- 受理结果未知不能自动重发；放弃等待是用户显式动作，原请求键保持可查询。 -->
          <UiButton
            variant="ghost"
            size="sm"
            data-testid="abandon-request"
            :disabled="state.busy || identityBusy"
            @click="$emit('abandon')"
          >不再等待本次结果</UiButton>
        </span>
        <UiButton
          v-else-if="state.abandonedRequest && !state.ticket"
          variant="secondary"
          size="sm"
          data-testid="recover-abandoned"
          :disabled="state.busy || identityBusy"
          @click="$emit('recover')"
        >
          <RotateCw :size="14" aria-hidden="true" />查询原请求
        </UiButton>
        <!-- 只有“查询结果不明”才需要手动恢复：正常终态、等待澄清时不展示，避免让人误以为任务仍在运行。 -->
        <UiButton
          v-else
          variant="secondary"
          size="sm"
          data-testid="refresh-task"
          :disabled="identityBusy"
          @click="$emit('refresh')"
        >
          <RotateCw :size="14" aria-hidden="true" />继续查询
        </UiButton>
      </template>
    </UiNotice>

    <template v-if="!state.evidenceUnavailable && result">
      <header class="answer-heading" :class="{ 'visually-hidden': quietStatus && !titleLead }">
        <div class="answer-status-row"
          :class="{ 'visually-hidden': quietStatus && titleLead }">
          <UiBadge
            :variant="statusBadgeVariant"
            class="answer-status gap-1.5 px-2.5 py-1 text-xs"
            :class="'answer-status--' + answerKind"
            data-testid="answer-status"
          >
            <component :is="statusBadgeIcon" :size="13" class="shrink-0" aria-hidden="true" />
            {{ answerStatus }}
          </UiBadge>
          <span v-if="result.publishedVersion < state.snapshot.version" class="meta-tag">以下为上一轮已确认内容，本轮补充仍在处理。</span>
          <span v-if="state.snapshot.execution.mode === 'ENGINEERING_REPLAY'" class="meta-tag">{{ state.snapshot.execution.answerSource === 'SEALED_REPLAY' ? '工程回放使用已封存的响应，不代表在线模型能力。' : '当前为零模型工程验证，不代表在线模型能力。' }}</span>
        </div>
        <!-- 无宽连接符与无空白拼接将角标紧贴句尾，避免单/双引用孤行掉落，且保持 answer-title 纯结论文本。 -->
        <h2 v-if="!leadClaim || titleLead" class="answer-title"><span data-testid="answer-title">{{ answerTitle }}</span><template v-for="(evidence, idx) in leadCitations" :key="evidence.id">{{ idx === 0 || leadCitations.length === 2 ? '\u2060' : ' ' }}<UiButton
            variant="ghost"
            size="sm"
            class="inline-ref"
            :class="{ 'inline-ref--active': selectedEvidenceId === evidence.id }"
            :aria-pressed="selectedEvidenceId === evidence.id"
            data-testid="inline-ref"
            :aria-label="'依据 ' + evidenceIndex(evidence.id) + '：核对原文'"
            @mouseenter="scheduleHoverPreview(evidence.id, $event)"
            @mouseleave="clearHoverPreview"
            @click="clearHoverPreview(); $emit('showOriginal', { id: evidence.id, trigger: $event.currentTarget })"
          >{{ evidenceIndex(evidence.id) }}</UiButton></template></h2>
        <p v-if="titleLead?.condition" class="claim-condition" data-testid="answer-conditions">
          <span data-testid="condition-tag">{{ titleLead.condition }}</span>
        </p>
      </header>

      <section v-for="(group, index) in groups" :key="group.item.id"
        class="answer-item" :class="{ 'single-answer': groups.length === 1 }">
        <h3 v-if="groups.length > 1" class="item-heading">
          第 {{ index + 1 }} 项<span v-if="group.item.coverage !== 'COMPLETE'"> · {{ group.item.coverage === 'PARTIAL' ? '部分确认' : '尚未确认' }}</span>
        </h3>
        <RuleClarification
          v-if="group.clarify"
          :choice="choice"
          :next-condition="nextCondition"
          :busy="state.busy"
          :pending="state.pending"
          @update:choice="$emit('update:choice', $event)"
          @clarify="$emit('clarify', $event)"
          @new-question="$emit('newQuestion')"
        />

        <section
          v-if="group.item.claims.length"
          class="claims-section"
          :class="{ 'claims-section--lead-only': !group.claims.length }"
          aria-label="能确认的内容"
        >
          <h3 class="visually-hidden">能确认的内容</h3>
          <div v-for="{ item, claim, condition } in group.claims" :key="item.id + ':' + claim.id" class="claim">
            <div class="claim-text" :data-testid="claim === leadClaim?.claim ? 'answer-title' : 'claim-text'"><AnswerText :text="claim.text"><template v-for="(evidence, idx) in claimCitations(item, claim)" :key="evidence.id">{{ idx === 0 || claimCitations(item, claim).length === 2 ? '\u2060' : ' ' }}<!-- 行内引用只锚定 CLAIM 用途的已发布证据，编号与「依据与原文」序号一致。 --><UiButton
                variant="ghost"
                size="sm"
                class="inline-ref"
                :class="{ 'inline-ref--active': selectedEvidenceId === evidence.id }"
                :aria-pressed="selectedEvidenceId === evidence.id"
                data-testid="inline-ref"
                :aria-label="'依据 ' + evidenceIndex(evidence.id) + '：核对原文'"
                @mouseenter="scheduleHoverPreview(evidence.id, $event)"
                @mouseleave="clearHoverPreview"
                @click="clearHoverPreview(); $emit('showOriginal', { id: evidence.id, trigger: $event.currentTarget })"
              >{{ evidenceIndex(evidence.id) }}</UiButton></template></AnswerText></div>
            <p v-if="condition" class="claim-condition" data-testid="answer-conditions">
              <span data-testid="condition-tag">{{ condition }}</span>
            </p>
          </div>
        </section>
        <p v-else-if="!hasClaims && result.items.length === 1" class="no-claim-message" data-testid="no-claim">目前没有足够依据给出确定结论。</p>

        <section
          v-if="group.issues.length"
          class="issues-section"
          :class="'issues-section--' + group.tone"
          aria-label="限制与提醒"
        >
          <h3 class="visually-hidden">{{ hasProcessingFailure ? '本次处理情况' : '需要注意' }}</h3>
          <div v-for="issue in group.issues" :key="issue.id" class="issue" :class="'issue--' + issueTone(issue.kind)">
            <UiBadge :variant="issue.kind === 'PROCESSING_FAILURE' ? 'danger' : 'warn'" class="issue-label gap-1">
              <component :is="issue.kind === 'PROCESSING_FAILURE' ? AlertCircle : AlertTriangle" :size="12" aria-hidden="true" />
              {{ issueLabels[issue.kind] }}
            </UiBadge>
            <div class="issue-message"><AnswerText :text="issue.message" /></div>
            <div class="issue-next-step">下一步：<AnswerText :text="issue.nextStep" /></div>
          </div>
        </section>

        <div v-if="groups.length > 1 && group.sources.length" class="item-sources">
          <UiButton v-for="source in group.sources" :key="source.role + ':' + source.targetId + ':' + source.evidenceId"
            size="sm" variant="ghost"
            @click="$emit('showOriginal', { id: source.evidenceId, trigger: $event.currentTarget })">
            {{ roleLabels[source.role] }} · 依据 {{ evidenceIndex(source.evidenceId) }}
          </UiButton>
        </div>
      </section>

      <slot name="memory" />

      <div v-if="evidenceRows.length || $slots.context || terminal" class="answer-tools">
        <!-- 只有查证过程、没有证据时也能查看详情，但不显示原文入口。 -->
        <RuleEvidence
          :detailed="detailed"
          v-if="evidenceRows.length || $slots.context"
          :selected-id="selectedEvidenceId"
          :rows="evidenceRows"
          :role-labels="roleLabels"
          :original-busy="state.originalBusy"
          :reading="!!state.originalToken"
          @show-original="$emit('showOriginal', $event)"
        >
          <slot name="context" />
        </RuleEvidence>

        <UiButton
          v-if="terminal && result && !state.evidenceUnavailable && hasClaims"
          variant="ghost"
          size="sm"
          class="copy-answer-btn"
          :class="{ 'copy-answer-btn--done': copiedAnswer }"
          data-testid="copy-answer"
          :aria-label="copiedAnswer ? '已复制结论' : '复制结论'"
          @click="copyConclusion"
        >
          <component :is="copiedAnswer ? Check : Copy" :size="14" aria-hidden="true" />
          <span>{{ copiedAnswer ? '已复制' : '复制结论' }}</span>
        </UiButton>

        <!-- 回答级反馈：只对终态结果展示，提交后收敛为单行确认，不重复滚动区主内容。 -->
        <section
          v-if="terminal && result && !state.evidenceUnavailable"
          class="answer-feedback"
          data-testid="answer-feedback"
          aria-label="回答反馈"
        >
          <p v-if="state.feedbackStatus === 'submitted'" class="feedback-confirmed" data-testid="feedback-submitted" role="status">
            已收到反馈（{{ state.feedbackRating === 'HELPFUL' ? '有帮助' : '已报错' }}），感谢协助校准。
          </p>
          <template v-else>
            <div class="feedback-row">
              <span class="feedback-label visually-hidden">这条查证结果有帮助吗？</span>
              <div class="feedback-actions">
                <UiButton
                  variant="ghost"
                  size="sm"
                  data-testid="feedback-helpful" title="有帮助"
                  :disabled="state.feedbackStatus === 'submitting'"
                  @click="$emit('submitFeedback', { rating: 'HELPFUL', reason: null })"
                >
                  <ThumbsUp :size="15" aria-hidden="true" /><span class="visually-hidden">有帮助</span>
                </UiButton>
                <UiButton
                  variant="ghost"
                  size="sm"
                  data-testid="feedback-inaccurate" title="报错"
                  :disabled="state.feedbackStatus === 'submitting'"
                  @click="showReasonPicker = !showReasonPicker"
                >
                  <Flag :size="15" aria-hidden="true" /><span class="visually-hidden">报错</span>
                </UiButton>
              </div>
            </div>
            <div v-if="showReasonPicker && state.feedbackStatus !== 'submitted'" class="feedback-reasons" data-testid="feedback-reasons">
              <UiButton
                v-for="item in feedbackReasons"
                :key="item.value"
                variant="ghost"
                size="sm"
                class="feedback-reason"
                :class="{ 'feedback-reason--selected': selectedReason === item.value }"
                :disabled="state.feedbackStatus === 'submitting'"
                @click="selectedReason = item.value"
              >{{ item.label }}</UiButton>
              <UiButton
                variant="secondary"
                size="sm"
                class="feedback-submit"
                data-testid="feedback-submit"
                :disabled="!selectedReason || state.feedbackStatus === 'submitting'"
                @click="$emit('submitFeedback', { rating: 'INACCURATE', reason: selectedReason })"
              >提交</UiButton>
            </div>
            <p v-if="state.feedbackError" class="feedback-error" role="status">{{ state.feedbackError }}</p>
          </template>
        </section>
      </div>
    </template>

    <Teleport to="body">
      <div
        v-if="hoverPreview"
        class="za-portal citation-preview-card"
        data-testid="citation-preview"
        aria-hidden="true"
        :style="{
          left: hoverPreview.left + 'px',
          top: hoverPreview.top + 'px',
          transform: hoverPreview.showAbove ? 'translateY(-100%)' : 'none',
        }"
      >
        <div class="citation-preview-head">
          <span class="citation-preview-index">依据 {{ hoverPreview.index }}</span>
          <span v-if="hoverPreview.revision">· {{ hoverPreview.revision }}</span>
        </div>
        <p class="citation-preview-quote">{{ hoverPreview.quote }}</p>
        <p class="citation-preview-hint">点击核对原文</p>
      </div>
    </Teleport>
  </section>
</template>
