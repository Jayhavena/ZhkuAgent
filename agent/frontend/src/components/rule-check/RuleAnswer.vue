<script setup>
import { computed } from 'vue'
import RuleClarification from './RuleClarification.vue'
import RuleEvidence from './RuleEvidence.vue'

const props = defineProps([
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
  'distinctConditions',
  'evidenceRows',
  'selectedEvidenceId',
  'roleLabels',
  'evidenceFocusToken'
])
defineEmits(['cancel', 'recover', 'abandon', 'refresh', 'newQuestion', 'update:choice', 'clarify', 'showOriginal', 'focusEvidence'])

// 说明性缺口与技术失败必须保持视觉区分：前者用淡琥珀提示，后者用危险态收尾，
// 避免把“处理未完成”误读成“资料不足”。
const gapKinds = new Set(['DATA_GAP', 'SCOPE_LIMIT', 'CONFLICT', 'CLARIFICATION'])
const issueTone = kind => gapKinds.has(kind) ? 'gap' : kind === 'PROCESSING_FAILURE' ? 'failure' : 'neutral'

const hasClaims = computed(() => !!props.result?.items.some(item => item.claims.length))
const hasClarificationForm = computed(() => props.waitingForClarification && !!props.nextCondition)
const leadCitations = computed(() => props.leadClaim
  ? props.claimCitations(props.leadClaim.item, props.leadClaim.claim)
  : [])
// 只有可操作表单实际显示时才省去重复澄清说明，恢复的旧结果仍需交代当轮限制。
const allIssues = computed(() =>
  (props.result?.items || []).flatMap(item =>
    item.issues
      .filter(issue => !hasClarificationForm.value || issue.kind !== 'CLARIFICATION')
      .map(issue => ({ ...issue, key: item.id + ':' + issue.id }))
  )
)
const issuesSectionTone = computed(() => {
  if (!allIssues.value.length) return 'gap'
  return allIssues.value.every(issue => issue.kind === 'PROCESSING_FAILURE') ? 'failure' : 'gap'
})
const hasRecoveryNotice = computed(() =>
  !props.state.evidenceUnavailable && (
    !!props.state.error ||
    !!props.state.pending ||
    (!!props.state.abandonedRequest && !props.state.ticket) ||
    (!!props.state.ticket && !props.state.polling && !props.state.busy && !props.state.snapshot)
  )
)
</script>

<template>
  <section class="assistant-turn" aria-label="查证结果" aria-live="polite">
    <div v-if="state.busy || active" class="progress-bar" role="status">
      <p class="progress-message">
        <span class="breath-dot" aria-hidden="true"></span>
        <span>{{ state.cancelRequested ? '已收到停止请求，正在确认本轮状态…' : '正在查证相关规则…' }}</span>
      </p>
      <button
        v-if="active && state.ticket && !state.pending"
        class="outline-button"
        type="button"
        data-testid="cancel-task"
        :disabled="state.busy || state.cancelRequested || identityBusy"
        @click="$emit('cancel')"
      >{{ state.cancelRequested ? '正在停止…' : '停止本次查证' }}</button>
    </div>

    <div v-if="state.evidenceUnavailable" class="inline-status-notice inline-status-notice--warn notice-banner" role="alert">
      <div class="notice-copy">
        <span class="notice-badge">依据已变化</span>
        <p class="notice-text"><strong>上一轮结果已暂停展示</strong>：原文依据的资格或版本发生变化，为避免继续展示可能失效的结论，请重新查证。</p>
      </div>
      <div class="notice-actions">
        <button class="outline-button" type="button" :disabled="active || state.pending || state.busy" @click="$emit('newQuestion', state.lastQuestion)">{{ state.lastQuestion ? '用原问题重新查证' : '重新查证' }}</button>
      </div>
    </div>

    <div
      v-if="hasRecoveryNotice"
      class="inline-status-notice notice-banner"
      :class="state.error ? 'inline-status-notice--danger' : 'inline-status-notice--warn'"
    >
      <p v-if="state.error" class="notice-text" role="alert">{{ state.error }}</p>
      <div v-if="state.pending" class="notice-actions">
        <button class="outline-button" type="button" data-testid="recover-request" :disabled="state.busy || identityBusy" @click="$emit('recover')">查询原请求</button>
        <!-- 受理结果未知不能自动重发；放弃等待是用户显式动作，原请求键保持可查询。 -->
        <button class="text-button" type="button" data-testid="abandon-request" :disabled="state.busy || identityBusy" @click="$emit('abandon')">不再等待本次结果</button>
      </div>
      <div v-else-if="state.abandonedRequest && !state.ticket" class="notice-actions">
        <button class="outline-button" type="button" data-testid="recover-abandoned" :disabled="state.busy || identityBusy" @click="$emit('recover')">查询原请求</button>
      </div>
      <!-- 只有“查询结果不明”才需要手动恢复：正常终态、等待澄清时不展示，避免让人误以为任务仍在运行。 -->
      <div v-else-if="state.ticket && !state.polling && !state.busy && (state.error || !state.snapshot)" class="notice-actions">
        <button class="outline-button" type="button" data-testid="refresh-task" :disabled="identityBusy" @click="$emit('refresh')">继续查询</button>
      </div>
    </div>

    <template v-if="!state.evidenceUnavailable && result">
      <header class="answer-heading">
        <div class="answer-status-row">
          <p class="answer-status" :class="'answer-status--' + answerKind" data-testid="answer-status"><span class="status-dot" aria-hidden="true"></span>{{ answerStatus }}</p>
          <span v-if="result.publishedVersion < state.snapshot.version" class="meta-tag">以下为上一轮已确认内容，本轮补充仍在处理。</span>
          <span v-if="state.snapshot.execution.mode === 'ENGINEERING_REPLAY'" class="meta-tag">{{ state.snapshot.execution.answerSource === 'SEALED_REPLAY' ? '工程回放使用已封存的响应，不代表在线模型能力。' : '当前为零模型工程验证，不代表在线模型能力。' }}</span>
        </div>
        <!-- 无宽连接符与无空白拼接将角标紧贴句尾，避免单/双引用孤行掉落，且保持 answer-title 纯结论文本。 -->
        <h2 class="answer-title"><span data-testid="answer-title">{{ answerTitle }}</span><template v-for="(evidence, idx) in leadCitations" :key="evidence.id">{{ idx === 0 || leadCitations.length === 2 ? '\u2060' : ' ' }}<button
            class="inline-ref"
            type="button"
            data-testid="inline-ref"
            :aria-label="'依据 ' + evidenceIndex(evidence.id) + '：查看对应证据'"
            @click="$emit('focusEvidence', evidence.id)"
          >依据 {{ evidenceIndex(evidence.id) }}</button></template></h2>
      </header>

      <div v-if="distinctConditions.length" class="conditions-bar" data-testid="answer-conditions">
        <span class="conditions-label">适用条件</span>
        <ul class="conditions-list">
          <li v-for="(text, index) in distinctConditions" :key="index" class="condition-tag" data-testid="condition-tag">{{ text }}</li>
        </ul>
      </div>

      <!-- 需要澄清时先给选择控件：这是该状态唯一可执行的操作，放在说明之前避免用户以为无事可做。 -->
      <RuleClarification
        v-if="hasClarificationForm"
        :choice="choice"
        :next-condition="nextCondition"
        :busy="state.busy"
        :pending="state.pending"
        @update:choice="$emit('update:choice', $event)"
        @clarify="$emit('clarify', $event)"
        @new-question="$emit('newQuestion')"
      />

      <section
        v-if="hasClaims"
        class="claims-section"
        :class="{ 'claims-section--lead-only': !remainingClaims.length }"
        aria-label="能确认的内容"
      >
        <h3 class="visually-hidden">能确认的内容</h3>
        <div v-for="{ item, claim } in remainingClaims" :key="item.id + ':' + claim.id" class="claim">
          <p class="claim-text" data-testid="claim-text">{{ claim.text }}
            <!-- 行内引用只锚定 CLAIM 用途的已发布证据，编号与「依据与原文」序号一致。 -->
            <button
              v-for="evidence in claimCitations(item, claim)"
              :key="evidence.id"
              class="inline-ref"
              type="button"
              data-testid="inline-ref"
              :aria-label="'依据 ' + evidenceIndex(evidence.id) + '：查看对应证据'"
              @click="$emit('focusEvidence', evidence.id)"
            >依据 {{ evidenceIndex(evidence.id) }}</button>
          </p>
        </div>
      </section>
      <p v-else class="no-claim-message" data-testid="no-claim">目前没有足够依据给出确定结论。</p>

      <section
        v-if="allIssues.length"
        class="issues-section"
        :class="'issues-section--' + issuesSectionTone"
        aria-label="限制与提醒"
      >
        <h3 class="visually-hidden">{{ hasProcessingFailure ? '本次处理情况' : '需要注意' }}</h3>
        <div v-for="issue in allIssues" :key="issue.key" class="issue" :class="'issue--' + issueTone(issue.kind)">
          <span class="issue-label">{{ issueLabels[issue.kind] }}</span>
          <p class="issue-message">{{ issue.message }}</p>
          <p class="issue-next-step">下一步：{{ issue.nextStep }}</p>
        </div>
      </section>

      <!-- 零证据时不渲染任何空折叠面板；有依据时统一收拢至「依据与原文」。 -->
      <RuleEvidence
        v-if="evidenceRows.length"
        :selected-id="selectedEvidenceId"
        :rows="evidenceRows"
        :role-labels="roleLabels"
        :original-busy="state.originalBusy"
        :focus-token="evidenceFocusToken"
        @show-original="$emit('showOriginal', $event)"
      />
    </template>
  </section>
</template>
