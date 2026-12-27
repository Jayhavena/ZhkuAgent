export const prefix = '/api/eval'
export const modes = { imported_cli:'CLI 导入', imported_feedback:'点踩导入', offline: '离线', online: '在线', demo: '模拟示例' }
export const statuses = {
  RUNNING: '运行中', STOPPED: '已停止', HALTED: '已熔断', FAILED: '运行失败', COMPLETE: '已完成', REVIEWING: '待评审',
  REVIEW_REQUIRED: '需复审', JUDGE_ERROR: '裁判异常', PASS: '通过', FAIL: '失败', ERROR: '执行错误', UNJUDGEABLE: '无法判断', NOT_EVALUABLE: '不可评测', PENDING: '待判定',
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
export const funnelStepNames = {
  RETRIEVAL_MISS: '① 首检漏召回',
  RERANK_OR_CUTOFF_DROP: '② 重排/截尾误裁',
  SKILL_OR_TOOL_ERROR: '③ 漏补查/错选工具',
  CONDITION_OR_CLARIFICATION: '④ 条件与澄清失误',
  GENERATION_OR_VERIFICATION: '⑤ 生成总结失真'
}
const funnelColors = ['#d0604e', '#e2a34b', '#74588a', '#4f7da8', '#14796d']
export function funnelChartOption(funnel) {
  const steps = [...(funnel?.steps || [])].reverse()
  const colors = [...funnelColors].reverse()
  return {
    grid: { top: 10, bottom: 26, left: 12, right: 28, containLabel: true },
    xAxis: { type: 'value', minInterval: 1, splitLine: { lineStyle: { color: '#e8eee9', type: 'dashed' } } },
    yAxis: { type: 'category', data: steps.map(s => funnelStepNames[s.id] || s.label), axisTick: { show: false }, axisLine: { show: false } },
    series: [{
      name: '失败题数',
      type: 'bar',
      barMaxWidth: 22,
      data: steps.map((s, i) => ({ value: s.count, itemStyle: { color: colors[i] || '#14796d', borderRadius: [0, 4, 4, 0] } })),
      label: { show: true, position: 'right', color: '#1a2b2a', formatter: p => p.value > 0 ? p.value + ' 题' : '' }
    }]
  }
}
export function filterRows(rows, query, verdict, topic, funnelStep = '') {
  const needle = query.trim().toLowerCase()
  return rows.filter(r => (!topic || r.topic === topic) && (!verdict || r.verdict === verdict)
    && (!funnelStep || r.funnelStep === funnelStep)
    && [r.caseId, r.question, r.answer, r.cause, r.funnelStep, funnelStepNames[r.funnelStep], ...(r.tags || [])].some(x => (x || '').toLowerCase().includes(needle)))
}

export const rateCounts = s => [
  `${s.pass}/${s.totalCount} · 失败 ${s.fail} · 无法判断 ${s.unknown}`,
  `${s.pass}/${s.judgedCount} · 待评 ${s.pendingCount} · 异常 ${s.errorCount}`
]
export const budgetBody = (maxCalls, seconds, tokens) =>
  ({maxCalls, seconds, maxTokens:tokens==='' ? null : tokens})

export const genSubNames = {
  VERIFIER_OVER_OR_SAFETY_REJECTION: '核验拦截/安全降级',
  MISSING_EXCEPTION_OR_PROVISO: '漏例外/但书',
  VERSION_OR_COHORT_MISMATCH: '年级/版本错配',
  UNSUPPORTED_SELF_KNOWLEDGE: '无依据自知识/越权',
  CITATION_ENTAILMENT_FAILURE: '引文语义不支撑',
  CONTEXT_NOISE_SENSITIVITY: '噪声切片干扰',
  OUTCOME_LABEL_MISMATCH: '仅终态字面差异',
  OTHER_GENERATION: '其他生成失真'
}

export const ciText = ci => (ci && Number.isFinite(ci.low) && Number.isFinite(ci.high))
  ? `95% CI [${percent(ci.low)}, ${percent(ci.high)}]`
  : ''

export function paretoPoints(stats) {
  const pts = Object.entries(stats || {}).map(([name, s]) => {
    const quality = s?.total ? (s.passed / s.total) : null
    const cost = Number.isFinite(s?.meanTokens) ? s.meanTokens : null
    const latency = Number.isFinite(s?.p95Ms) ? s.p95Ms : null
    return { name, quality, cost, latency }
  })
  return pts.map((p, i) => {
    const dominatedBy = []
    if (p.quality !== null && p.cost !== null) {
      pts.forEach((o, j) => {
        if (i === j || o.quality === null || o.cost === null) return
        if (o.quality >= p.quality && o.cost <= p.cost && (o.quality > p.quality || o.cost < p.cost)) {
          dominatedBy.push(o.name)
        }
      })
    }
    return { ...p, isParetoOptimal: p.quality !== null && p.cost !== null ? dominatedBy.length === 0 : null, dominatedBy }
  })
}

export function paretoChartOption(points) {
  const valid = (points || []).filter(p => p.quality !== null && p.cost !== null)
  const frontier = valid.filter(p => p.isParetoOptimal).sort((a, b) => a.cost - b.cost)
  return {
    grid: { top: 20, bottom: 38, left: 46, right: 26, containLabel: true },
    xAxis: { type: 'value', name: '平均 Token', nameLocation: 'middle', nameGap: 24, splitLine: { lineStyle: { color: '#e8eee9', type: 'dashed' } } },
    yAxis: { type: 'value', name: '通过率', min: 0, max: 1, axisLabel: { formatter: v => Math.round(v * 100) + '%' }, splitLine: { lineStyle: { color: '#e8eee9', type: 'dashed' } } },
    series: [
      {
        name: 'Pareto 最优',
        type: 'line',
        symbolSize: 14,
        itemStyle: { color: '#14796d' },
        lineStyle: { color: '#14796d', width: 2, type: 'dashed' },
        label: { show: true, position: 'top', formatter: p => p.data.name, color: '#14796d', fontWeight: 600 },
        data: frontier.map(p => ({ name: p.name, value: [Math.round(p.cost), +p.quality.toFixed(4)] }))
      },
      {
        name: '被支配',
        type: 'scatter',
        symbolSize: 11,
        itemStyle: { color: '#d0604e' },
        label: { show: true, position: 'bottom', formatter: p => p.data.name, color: '#6b7772' },
        data: valid.filter(p => !p.isParetoOptimal).map(p => ({ name: p.name, value: [Math.round(p.cost), +p.quality.toFixed(4)] }))
      }
    ]
  }
}
