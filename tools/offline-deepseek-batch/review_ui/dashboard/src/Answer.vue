<script setup>
import { statuses, tone, outcomes, ms, count, metricNames, percent } from './model'
defineProps({row:Object})
</script>
<template>
  <div class="stack answer">
    <div class="row"><span :class="['badge',tone(row.verdict)]">{{statuses[row.verdict]}}</span>
      <b>{{outcomes[row.decision?.outcome||row.outcome]||row.outcome}}</b>
      <small v-if="row.feedback">点踩反馈 · {{row.feedback.reason}}</small>
      <small class="muted">{{ms(row.metrics?.latencyMs)}} · {{count(row.metrics?.tokens)}} Tokens</small>
    </div>
    <div v-if="row.feedback" class="small muted">
      Trace ID　{{row.feedback.traceId}}<br/>运行编号　{{row.feedback.runId}}
      <p v-if="!row.runTrace?.run_steps?.length">缺少本轮步骤记录，无法还原执行顺序。</p>
    </div>
    <div v-if="row.reasons?.length || row.cause" class="alert">
      <strong v-if="row.cause">排查线索 · {{row.cause}}</strong>
      <p v-if="row.diagnosis">{{row.diagnosis.basis}}</p>
      <p v-for="reason in row.reasons" :key="reason">{{reason}}</p>
    </div>
    <p class="body">{{row.answer || '暂无回答'}}</p>
    <p v-if="row.decision?.note" class="muted">评语 · {{row.decision.note}}</p>
    <section v-if="row.citations?.length">
      <h3>引用原文</h3>
      <details v-for="c in row.citations" :key="c.id" open>
        <summary :class="row.feedback?'muted':c.valid?'good':'bad'">{{c.id}} · {{c.locator || c.key}} · {{row.feedback?'导入待核':c.valid?'已核验':'核验失败'}}</summary>
        <blockquote>{{c.quote}}</blockquote>
      </details>
    </section>
    <section v-if="row.trace?.length"><h3>执行链路</h3>
      <div v-for="(step,i) in row.trace" :key="i" class="step">
        <div class="toolbar"><b>{{step.stage}}</b><small class="muted">{{ms(step.ms)}}</small></div>
        <p>{{step.detail}}</p>
        <small class="num muted">{{step.keys?.join(' → ')}}</small>
      </div>
    </section>
    <details v-if="row.diagnostics"><summary>分层诊断</summary><div v-for="(label,key) in metricNames" class="toolbar" :key="key">{{label}}<b>{{percent(row.diagnostics[key])}}</b></div></details>
  </div>
</template>
<style scoped>
.answer{overflow-wrap:anywhere}.step{position:relative;margin:10px 6px 0;border-left:1px solid var(--line);padding:0 0 6px 20px;font-size:13px}.step:before{position:absolute;left:-5px;top:6px;width:9px;height:9px;background:var(--teal);border-radius:50%;content:''}blockquote,.body{white-space:pre-wrap;line-height:1.9}blockquote{margin:8px 0;padding:9px 14px;background:var(--wash);border-left:3px solid var(--teal)}summary{margin-top:9px}
</style>
