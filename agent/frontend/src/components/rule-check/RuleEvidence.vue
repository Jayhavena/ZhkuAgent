<script setup>
import { ArrowUpRight, BookOpen } from '@lucide/vue'
import UiBadge from '../ui/UiBadge.vue'
import UiButton from '../ui/UiButton.vue'
import UiDisclosure from '../ui/UiDisclosure.vue'

defineProps(['detailed', 'selectedId', 'rows', 'originalBusy', 'roleLabels', 'reading'])
defineEmits(['showOriginal'])
</script>

<template>
  <!-- 依据与原文区只展示服务端已发布字段：版本、用途、逐字摘录与可折叠的工程校验详情。 -->
  <UiDisclosure v-if="rows.length" :open="detailed" class="fold" data-testid="fold-evidence">
    <template #summary>
      <span class="fold-heading">
        <BookOpen :size="15" class="shrink-0 text-accent" aria-hidden="true" />
        <span class="fold-title">查看原文 · {{ rows.length }}</span>
      </span>
    </template>
    <div class="fold-body">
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
            variant="secondary"
            size="sm"
            class="evidence-locate"
            data-testid="open-original"
            :disabled="originalBusy"
            @click="$emit('showOriginal', { id: row.evidence.id, trigger: $event.currentTarget })"
          >在原文中定位<ArrowUpRight :size="14" aria-hidden="true" /></UiButton>
        </div>
        <blockquote v-if="!reading" class="quote" data-testid="evidence-quote">{{ row.evidence.quote }}</blockquote>
        <UiDisclosure class="evidence-audit" data-testid="evidence-audit">
          <template #summary>
            <span class="evidence-audit-summary">校验详情</span>
          </template>
          <dl class="evidence-meta">
            <dt>原文位置</dt><dd>第 {{ row.evidence.startInclusive }}–{{ row.evidence.endExclusive }} 字符</dd>
            <dt>校验摘要</dt><dd class="evidence-checksum">{{ row.evidence.checksum.slice(0, 12) }}…</dd>
          </dl>
          <p class="evidence-audit-note">摘录由服务端按字符跨度校验后发布。</p>
        </UiDisclosure>
      </article>
    </div>
  </UiDisclosure>
</template>
