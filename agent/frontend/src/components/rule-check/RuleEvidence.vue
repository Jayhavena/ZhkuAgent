<script setup>
import { nextTick, ref, watch } from 'vue'
import { ArrowUpRight, BookOpen } from '@lucide/vue'
import UiBadge from '../ui/UiBadge.vue'
import UiButton from '../ui/UiButton.vue'
import UiDisclosure from '../ui/UiDisclosure.vue'

const props = defineProps(['detailed', 'selectedId', 'rows', 'originalBusy', 'roleLabels', 'focusToken'])
defineEmits(['showOriginal'])

// 用户点击行内引用时展开「依据与原文」并平滑定位到对应依据；
// UiDisclosure 通过 expose({ element }) 暴露原生 details 元素，确保同步展开并保留 E02 的 .open 断言。
// 只改变本地展示状态，不自动发起原文请求（原文读取必须由用户显式点击触发）。
const panel = ref(null)
watch(() => props.focusToken, async () => {
  const details = panel.value?.element
  if (!details) return
  details.open = true
  await nextTick()
  const reduced = typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches
  details.querySelector('.evidence-panel--selected')?.scrollIntoView({
    behavior: reduced ? 'auto' : 'smooth',
    block: 'nearest'
  })
})
</script>

<template>
  <!-- 依据与原文区只展示服务端已发布字段：版本、用途、逐字摘录与可折叠的工程校验详情。 -->
  <UiDisclosure v-if="rows.length" ref="panel" :open="detailed" class="fold" data-testid="fold-evidence">
    <template #summary>
      <span class="fold-heading">
        <BookOpen :size="15" class="shrink-0 text-accent" aria-hidden="true" />
        <span class="fold-title">依据与原文（{{ rows.length }} 条）</span>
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
            @click="$emit('showOriginal', row.evidence.originalToken)"
          >在原文中定位<ArrowUpRight :size="14" aria-hidden="true" /></UiButton>
        </div>
        <blockquote class="quote" data-testid="evidence-quote">{{ row.evidence.quote }}</blockquote>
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
