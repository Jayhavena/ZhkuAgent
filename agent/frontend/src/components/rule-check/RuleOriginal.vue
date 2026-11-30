<script setup>
import { onMounted, onUnmounted } from 'vue'
defineProps(['state', 'originalParts', 'originalLink'])
const emit = defineEmits(['close', 'retryOriginal'])

function onKeydown(event) {
  if (event.key === 'Escape') emit('close')
}
onMounted(() => { document.addEventListener('keydown', onKeydown) })
onUnmounted(() => { document.removeEventListener('keydown', onKeydown) })
</script>

<template>
  <div class="original-layer">
    <div class="original-backdrop" aria-hidden="true" @click="$emit('close')"></div>
    <aside class="original-panel" aria-label="原文核对" aria-live="polite" data-testid="original-panel">
      <header class="original-header">
        <h2>来源核对 · 原文</h2>
        <button class="outline-button original-close" type="button" data-testid="close-original" @click="$emit('close')">关闭</button>
      </header>
      <div class="original-body">
        <p v-if="state.originalBusy" class="inline-status-notice original-status" role="status">
          <span class="breath-dot" aria-hidden="true"></span>
          <span>正在核对当前原文…</span>
        </p>
        <template v-else-if="state.original">
          <h3 class="original-title">{{ state.original.title || '来源标题未记录' }}</h3>
          <!-- 定位信息只用服务端返回的字段：条款定位、章节标题、记录页码；
               后端没有段落索引时不编造“第 N 段”，页码未记录时如实说明。 -->
          <dl class="original-meta-list">
            <div class="original-meta-item">
              <dt>规则版本</dt>
              <dd>{{ state.original.revision }}</dd>
            </div>
            <div class="original-meta-item">
              <dt>条款定位</dt>
              <dd>{{ state.original.sourceLocator || '条款定位尚未记录' }}</dd>
            </div>
            <div v-if="state.original.sectionTitle" class="original-meta-item">
              <dt>条款标题</dt>
              <dd>{{ state.original.sectionTitle }}</dd>
            </div>
            <div class="original-meta-item">
              <dt>记录页码</dt>
              <dd data-testid="original-page">{{ state.original.pageNumberKind === 'RECORDED_SOURCE_PAGE'
                ? '第 ' + state.original.recordedPageNumber + ' 页'
                : '原件页码未记录' }}</dd>
            </div>
          </dl>
          <blockquote class="original-text" data-testid="original-text">{{ originalParts.before }}<mark data-testid="original-mark">{{ originalParts.quote }}</mark>{{ originalParts.after }}</blockquote>
          <div v-if="originalLink" class="original-actions">
            <a class="outline-button original-link" :href="originalLink" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer" data-testid="original-link">打开原件</a>
          </div>
          <details v-if="state.original.unknownItems.length" class="original-notes" data-testid="original-notes">
            <summary class="original-notes-summary">来源核对说明（{{ state.original.unknownItems.length }}）</summary>
            <ul class="original-unknown" data-testid="original-unknown">
              <li v-for="(unknown, index) in state.original.unknownItems" :key="index">{{ unknown }}</li>
            </ul>
          </details>
        </template>
        <p v-else-if="state.evidenceUnavailable" class="inline-status-notice inline-status-notice--warn original-unavailable" role="alert">原文资格或版本已变化。请重新查证后再查看依据。</p>
        <div v-else-if="state.originalError" class="inline-status-notice inline-status-notice--danger original-retry" data-testid="original-error" role="alert">
          <!-- 原文取回失败只影响原文本身：重试针对原文，不引导用户重新查询任务。 -->
          <p class="original-unavailable">{{ state.originalError }}</p>
          <button class="outline-button" type="button" data-testid="retry-original" :disabled="state.originalBusy" @click="$emit('retryOriginal')">重试原文</button>
        </div>
        <p v-else class="inline-status-notice original-placeholder">原文正在加载，或暂时无法读取。可以稍后重试查证。</p>
      </div>
    </aside>
  </div>
</template>
