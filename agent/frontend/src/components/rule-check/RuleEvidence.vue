<script setup>
import { nextTick, ref, watch } from 'vue'
const props = defineProps(['selected', 'rows', 'originalBusy', 'roleLabels', 'focusToken'])
defineEmits(['showOriginal'])

// 用户点击行内引用时展开「依据与原文」并平滑定位到对应依据；
// 只改变本地展示状态，不自动发起原文请求（原文读取必须由用户显式点击触发）。
const panel = ref(null)
watch(() => props.focusToken, async () => {
  if (!panel.value) return
  panel.value.open = true
  await nextTick()
  const reduced = typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches
  panel.value.querySelector('.evidence-panel--selected')?.scrollIntoView({
    behavior: reduced ? 'auto' : 'smooth',
    block: 'nearest'
  })
})
</script>

<template>
  <!-- 依据与原文区只展示服务端已发布字段：版本、用途、逐字摘录与可折叠的工程校验详情。 -->
  <details v-if="rows.length" ref="panel" class="fold" data-testid="fold-evidence">
    <summary class="fold-summary">
      <span class="fold-heading">
        <span class="fold-title">依据与原文（{{ rows.length }} 条）</span>
      </span>
      <span class="chevron" aria-hidden="true">⌄</span>
    </summary>
    <div class="fold-body">
      <article
        v-for="row in rows"
        :key="row.evidence.id"
        class="evidence-panel"
        :class="{ 'evidence-panel--selected': selected && selected.evidence.id === row.evidence.id }"
      >
        <div class="evidence-head">
          <p class="evidence-heading">
            <span class="evidence-index">依据 {{ row.index }}</span>
            <span class="evidence-sep" aria-hidden="true">·</span>
            <span class="evidence-revision" data-testid="evidence-revision">{{ row.evidence.revision }}</span>
            <span class="evidence-role">{{ row.roles.map(role => roleLabels[role] || role).join(' · ') || '已发布依据' }}</span>
          </p>
          <button
            class="outline-button evidence-locate"
            type="button"
            data-testid="open-original"
            :disabled="originalBusy"
            @click="$emit('showOriginal', row.evidence.originalToken)"
          >在原文中定位 ↗</button>
        </div>
        <blockquote class="quote" data-testid="evidence-quote">{{ row.evidence.quote }}</blockquote>
        <details class="evidence-audit" data-testid="evidence-audit">
          <summary class="evidence-audit-summary">校验详情</summary>
          <dl class="evidence-meta">
            <dt>原文位置</dt><dd>第 {{ row.evidence.startInclusive }}–{{ row.evidence.endExclusive }} 字符</dd>
            <dt>校验摘要</dt><dd class="evidence-checksum">{{ row.evidence.checksum.slice(0, 12) }}…</dd>
          </dl>
          <p class="evidence-audit-note">摘录由服务端按字符跨度校验后发布。</p>
        </details>
      </article>
    </div>
  </details>
</template>
