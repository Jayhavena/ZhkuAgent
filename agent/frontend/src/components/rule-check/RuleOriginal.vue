<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ExternalLink, RotateCw, X } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import UiDisclosure from '../ui/UiDisclosure.vue'
import UiNotice from '../ui/UiNotice.vue'

const props = defineProps(['state', 'originalParts', 'originalLink'])
const emit = defineEmits(['close', 'retryOriginal'])

const panelEl = ref(null)
const hasLongMeta = computed(() => {
  const original = props.state?.original
  if (!original) return false
  return (original.title?.length || 0) > 40
    || (original.sourceLocator?.length || 0) > 28
    || (original.sectionTitle?.length || 0) > 32
})

// 移动端或长前文场景下，自动把高亮片段滚入面板可见区域，避免首屏被长元信息或前文占满。
async function revealHighlight() {
  if (typeof window === 'undefined') return
  await nextTick()
  const panel = panelEl.value
  const mark = panel?.querySelector('[data-testid="original-mark"]')
  if (!panel || !mark) return
  const header = panel.querySelector('.original-header')
  const panelRect = panel.getBoundingClientRect()
  const markRect = mark.getBoundingClientRect()
  const topBound = (header ? header.getBoundingClientRect().bottom : panelRect.top) + 12
  const bottomBound = panelRect.bottom - 16
  if (markRect.top >= topBound && markRect.bottom <= bottomBound) return
  const delta = markRect.top - topBound
  panel.scrollTop = Math.max(0, panel.scrollTop + delta)
}

watch(() => props.state?.original, value => {
  if (value) revealHighlight()
}, { immediate: true, flush: 'post' })

function onKeydown(event) {
  if (event.key === 'Escape') emit('close')
}
onMounted(() => { document.addEventListener('keydown', onKeydown) })
onUnmounted(() => { document.removeEventListener('keydown', onKeydown) })
</script>

<template>
  <div class="original-layer">
    <div class="original-backdrop" aria-hidden="true" @click="$emit('close')"></div>
    <aside ref="panelEl" class="original-panel" aria-label="原文核对" aria-live="polite" data-testid="original-panel">
      <header class="original-header">
        <h2>来源核对 · 原文</h2>
        <UiButton variant="secondary" size="sm" class="original-close" data-testid="close-original" @click="$emit('close')">
          <X :size="14" aria-hidden="true" />关闭
        </UiButton>
      </header>
      <div class="original-body">
        <p v-if="state.originalBusy" class="inline-status-notice original-status" role="status">
          <span class="breath-dot" aria-hidden="true"></span>
          <span>正在核对当前原文…</span>
        </p>
        <template v-else-if="state.original">
          <h3 class="original-title" :title="state.original.title || undefined">{{ state.original.title || '来源标题未记录' }}</h3>
          <!-- 定位信息只用服务端返回的字段：条款定位、章节标题、记录页码；
               后端没有段落索引时不编造“第 N 段”，页码未记录时如实说明。 -->
          <dl class="original-meta-list">
            <div class="original-meta-item">
              <dt>规则版本</dt>
              <dd>{{ state.original.revision }}</dd>
            </div>
            <div class="original-meta-item original-meta-item--locator">
              <dt>条款定位</dt>
              <dd :title="state.original.sourceLocator || undefined">{{ state.original.sourceLocator || '条款定位尚未记录' }}</dd>
            </div>
            <div class="original-meta-item original-meta-item--page">
              <dt>记录页码</dt>
              <dd data-testid="original-page">{{ state.original.pageNumberKind === 'RECORDED_SOURCE_PAGE'
                ? '第 ' + state.original.recordedPageNumber + ' 页'
                : '原件页码未记录' }}</dd>
            </div>
            <div v-if="state.original.sectionTitle" class="original-meta-item original-meta-item--section">
              <dt>条款标题</dt>
              <dd :title="state.original.sectionTitle">{{ state.original.sectionTitle }}</dd>
            </div>
          </dl>
          <UiDisclosure v-if="hasLongMeta" class="original-meta-full" data-testid="original-meta-full">
            <template #summary>
              <span class="original-notes-summary">展开完整定位信息</span>
            </template>
            <dl class="original-meta-full-list">
              <dt>文档标题</dt><dd>{{ state.original.title || '来源标题未记录' }}</dd>
              <dt>条款定位</dt><dd>{{ state.original.sourceLocator || '条款定位尚未记录' }}</dd>
              <template v-if="state.original.sectionTitle"><dt>条款标题</dt><dd>{{ state.original.sectionTitle }}</dd></template>
            </dl>
          </UiDisclosure>
          <blockquote class="original-text" data-testid="original-text">{{ originalParts.before }}<mark data-testid="original-mark">{{ originalParts.quote }}</mark>{{ originalParts.after }}</blockquote>
          <div v-if="originalLink" class="original-actions">
            <UiButton
              as="a"
              variant="secondary"
              size="sm"
              class="original-link"
              :href="originalLink"
              target="_blank"
              rel="noopener noreferrer"
              referrerpolicy="no-referrer"
              data-testid="original-link"
            >
              <ExternalLink :size="14" aria-hidden="true" />打开原件
            </UiButton>
          </div>
          <UiDisclosure v-if="state.original.unknownItems.length" class="original-notes" data-testid="original-notes">
            <template #summary>
              <span class="original-notes-summary">来源核对说明（{{ state.original.unknownItems.length }}）</span>
            </template>
            <ul class="original-unknown" data-testid="original-unknown">
              <li v-for="(unknown, index) in state.original.unknownItems" :key="index">{{ unknown }}</li>
            </ul>
          </UiDisclosure>
        </template>
        <UiNotice v-else-if="state.evidenceUnavailable" variant="warn" role="alert" class="original-unavailable">
          原文资格或版本已变化。请重新查证后再查看依据。
        </UiNotice>
        <UiNotice v-else-if="state.originalError" variant="danger" role="alert" class="original-retry flex-wrap items-center" data-testid="original-error">
          <!-- 原文取回失败只影响原文本身：重试针对原文，不引导用户重新查询任务。 -->
          <span class="original-unavailable">{{ state.originalError }}</span>
          <template #action>
            <UiButton variant="secondary" size="sm" data-testid="retry-original" :disabled="state.originalBusy" @click="$emit('retryOriginal')">
              <RotateCw :size="14" aria-hidden="true" />重试原文
            </UiButton>
          </template>
        </UiNotice>
        <UiNotice v-else variant="info" role="status" class="original-placeholder">
          原文正在加载，或暂时无法读取。可以稍后重试查证。
        </UiNotice>
      </div>
    </aside>
  </div>
</template>
