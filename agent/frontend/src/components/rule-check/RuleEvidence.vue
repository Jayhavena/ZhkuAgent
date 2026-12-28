<script setup>
import { computed } from 'vue'
import { ArrowUpRight } from '@lucide/vue'
import UiBadge from '../ui/UiBadge.vue'
import UiButton from '../ui/UiButton.vue'

const props = defineProps(['detailed', 'selectedId', 'rows', 'originalBusy', 'roleLabels', 'reading'])
defineEmits(['showOriginal'])
// 只有 CLAIM 有行内编号。澄清、冲突、范围等依据需要在详情入口明确提示。
const hasOtherSources = computed(() => props.rows.some(row => !row.roles.includes('CLAIM')))
</script>

<template>
  <details class="check-details" :open="detailed" :data-testid="rows.length ? 'fold-evidence' : 'check-details'">
    <summary class="check-action">
      <span class="when-closed">{{ hasOtherSources ? '查证详情与原文' : '查证详情' }}</span>
      <span class="when-open">收起详情</span>
    </summary>
    <div class="fold-body">
      <slot />
      <article
        v-for="row in rows"
        :key="row.evidence.id"
        class="evidence-panel"
        :class="{ 'evidence-panel--selected': selectedId === row.evidence.id }"
      >
        <div class="evidence-head">
          <p class="evidence-heading">
            <span class="evidence-index">依据 {{ row.index }}</span>
            <UiBadge variant="neutral" class="evidence-revision font-mono" data-testid="evidence-revision">{{ row.evidence.revision }}</UiBadge>
            <UiBadge variant="neutral" class="evidence-role">{{ row.roles.map(role => roleLabels[role] || role).join(' · ') || '已发布依据' }}</UiBadge>
          </p>
          <UiButton
            variant="ghost"
            size="sm"
            class="evidence-locate check-action"
            data-testid="open-original"
            :aria-label="'在原文中定位依据 ' + row.index"
            :disabled="originalBusy"
            @click="$emit('showOriginal', { id: row.evidence.id, trigger: $event.currentTarget })"
          >在原文中定位<ArrowUpRight :size="14" aria-hidden="true" /></UiButton>
        </div>
        <blockquote v-if="!reading" class="quote" data-testid="evidence-quote">{{ row.evidence.quote }}</blockquote>
        <details class="evidence-audit" data-testid="evidence-audit">
          <summary class="check-action">
            <span class="when-closed">校验详情</span>
            <span class="when-open">收起校验详情</span>
          </summary>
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
