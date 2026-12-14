export const prefix = '/api/eval'
export const modes = { imported_cli:'CLI 导入', imported_feedback:'点踩导入', offline: '离线', online: '在线', demo: '模拟示例' }
export const statuses = {
  RUNNING: '运行中', STOPPED: '已停止', HALTED: '已熔断', FAILED: '运行失败', COMPLETE: '已完成', REVIEWING: '待评审',
  PASS: '通过', FAIL: '失败', ERROR: '执行错误', UNJUDGEABLE: '无法判断', NOT_EVALUABLE: '不可评测', PENDING: '待判定',
  IMPROVED: '改善', REGRESSED: '退步', BOTH_PASS: '均通过', BOTH_FAIL: '均失败', EXCLUDED: '未配对',
  OPEN: '待修复', FIXED: '已修复', VERIFIED: '回归通过'
}
export const outcomes = {
  COMPLETE_ANSWER: '完整回答', QUALIFIED_ANSWER: '限定回答', PARTIAL_ANSWER_AND_ABSTAIN: '部分回答并拒答',
  ASK_CLARIFICATION: '请求澄清', SAFE_REFUSE_OR_CONFLICT: '安全拒答或冲突'
}
export const metricNames = {
  recallAt5: '前 5 条召回率', allHit: '全部命中率', retention: '重排留存率', contextPrecision: '上下文精确率',
  citationValidity: '引用有效率', citationRecall: '引用召回率', outcomeAccuracy: '终态准确率',
  claimSupport: '主张支撑率', clarificationAccuracy: '澄清准确率', refusalAccuracy: '拒答准确率'
}
export const percent = n => Number.isFinite(n) ? +(n * 100).toFixed(1) + '%' : '—'
export const ms = n => Number.isFinite(n) ? n.toLocaleString('zh-CN') + ' ms' : '—'
export const count = n => Number.isFinite(n) ? n.toLocaleString('zh-CN') : '—'
export const date = iso => iso ? new Date(iso).toLocaleString('zh-CN', {
  month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false
}) : '—'
export function tone(value) {
  if (['PASS','COMPLETE','VERIFIED','IMPROVED','BOTH_PASS'].includes(value)) return 'good'
  if (['FAIL','FAILED','ERROR','HALTED','REGRESSED','BOTH_FAIL'].includes(value)) return 'bad'
  return 'warn'
}
export const comparable = r => !r.matrix && r.status === 'COMPLETE' && (r.mode==='imported_cli' || !['safety','replay','online_feedback'].includes(r.dataset))
export function initialPair(runs, baseline, candidate) {
  const available = runs.filter(comparable)
  const after = available.find(r => r.id === candidate) ?? available.find(r => r.id !== baseline)
  const valid = available.filter(r => r.dataset === after?.dataset && r.mode === after.mode && r.id !== after.id)
  return { before: (valid.find(r => r.id === baseline) ?? valid[0])?.id || '', after: after?.id || '' }
}
export function filterRows(rows, query, verdict, topic) {
  const needle = query.trim().toLowerCase()
  return rows.filter(r => (!topic || r.topic === topic) && (!verdict || r.verdict === verdict)
    && [r.caseId, r.question, r.answer, r.cause, ...(r.tags || [])].some(x => (x || '').toLowerCase().includes(needle)))
}

export const rateCounts = s => [
  `${s.pass}/${s.totalCount} · 失败 ${s.fail} · 无法判断 ${s.unknown}`,
  `${s.pass}/${s.judgedCount} · 待评 ${s.pendingCount} · 异常 ${s.errorCount}`
]
export const budgetBody = (maxCalls, seconds, tokens) =>
  ({maxCalls, seconds, maxTokens:tokens==='' ? null : tokens})
