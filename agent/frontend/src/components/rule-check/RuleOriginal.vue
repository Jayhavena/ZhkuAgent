<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { Check, ChevronLeft, ChevronRight, Copy, ExternalLink, RotateCw, X } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import UiDisclosure from '../ui/UiDisclosure.vue'
import UiNotice from '../ui/UiNotice.vue'
import { showToast } from '../../state/toast.js'

const props = defineProps(['state', 'originalParts', 'originalLink', 'row', 'rows', 'roleLabels'])
const emit = defineEmits(['close', 'retryOriginal', 'showOriginal'])

const sourceHost = computed(() => props.originalLink ? new URL(props.originalLink).hostname : '')
const currentRowIndex = computed(() => (props.rows || []).findIndex(entry => entry === props.row))
const prevRow = computed(() => currentRowIndex.value > 0 ? props.rows[currentRowIndex.value - 1] : null)
const nextRow = computed(() => currentRowIndex.value >= 0 && currentRowIndex.value < (props.rows?.length || 0) - 1 ? props.rows[currentRowIndex.value + 1] : null)
const copyStatus = ref('')
let copyResetTimer
function clearCopyTimer() {
  if (copyResetTimer !== undefined) clearTimeout(copyResetTimer)
  copyResetTimer = undefined
}
watch(() => props.originalLink, () => { clearCopyTimer(); copyStatus.value = '' })
async function copySource() {
  // 仅复制原文接口允许的外部地址，不能把带凭据的原文请求地址带出页面。
  const link = props.originalLink
  if (!link) return
  clearCopyTimer()
  try {
    await navigator.clipboard.writeText(link)
    if (link === props.originalLink) {
      copyStatus.value = '已复制原件地址'
      showToast('已复制原件地址')
      copyResetTimer = setTimeout(() => { copyStatus.value = '' }, 1800)
    }
  } catch {
    if (link === props.originalLink) copyStatus.value = '复制失败，请长按或右键复制链接'
  }
}

const panelEl = ref(null)
const narrow = ref(false)
const wholeContext = computed(() => !props.originalParts.before && !props.originalParts.after)
// 同一来源可以有多个不同跨度。只展示与本次凭据对应的原始文本，不通过查找近似句子补定位。
const mismatch = computed(() => {
  const e = props.row?.evidence
  const o = props.state.original
  return !!o && (!e || e.sourceId !== o.sourceId || e.chunkId !== o.chunkId || e.revision !== o.revision ||
    e.startInclusive !== o.quoteStartInclusive || e.endExclusive !== o.quoteEndExclusive ||
    props.originalParts.quote !== e.quote)
})
const hasLongMeta = computed(() => {
  const original = props.state?.original
  if (!original) return false
  return (original.title?.length || 0) > 40
    || (original.sourceLocator?.length || 0) > 28
    || (original.sectionTitle?.length || 0) > 32
})

// 移动端底抽屉顶部抓手区支持真实触摸下滑关闭，与正文滚动隔离。
let dragStartY = 0
let dragDeltaY = 0
let draggingSheet = false
function onSheetTouchStart(event) {
  if (!narrow.value || !event.touches?.length || event.target.closest('button')) return
  dragStartY = event.touches[0].clientY
  dragDeltaY = 0
  draggingSheet = true
}
function onSheetTouchMove(event) {
  if (!draggingSheet || !event.touches?.length) return
  const dy = event.touches[0].clientY - dragStartY
  if (dy <= 0) return
  dragDeltaY = dy
  const reduced = typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches
  if (!reduced && panelEl.value) {
    panelEl.value.style.transition = 'none'
    panelEl.value.style.transform = `translateY(${dy}px)`
  }
}
function onSheetTouchEnd() {
  if (!draggingSheet) return
  draggingSheet = false
  if (panelEl.value) {
    panelEl.value.style.transition = ''
    panelEl.value.style.transform = ''
  }
  if (dragDeltaY > 68) emit('close')
  dragDeltaY = 0
}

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

let media
function syncPanel() {
  narrow.value = media.matches
  nextTick(() => {
    const panel = panelEl.value
    if (!panel) return
    if (narrow.value && !panel.open) panel.showModal()
    panel.querySelector('.original-close')?.focus({ preventScroll: true })
    revealHighlight()
  })
}
function onKeydown(event) {
  if (narrow.value || event.defaultPrevented) return
  // 若当前有打开的浮层菜单（如账号/技能 Popover），让 Esc 优先关闭浮层而不误关右侧原文栏。
  if (event.key === 'Escape') {
    if (document.querySelector('[data-radix-popper-content-wrapper], .ui-popover[data-state="open"]')) return
    emit('close')
    return
  }
  if ((event.key === 'ArrowLeft' || event.key === 'ArrowRight') && panelEl.value?.contains(document.activeElement)) {
    const tag = document.activeElement?.tagName
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return
    const target = event.key === 'ArrowLeft' ? prevRow.value : nextRow.value
    if (target) {
      event.preventDefault()
      emit('showOriginal', { id: target.evidence.id })
    }
  }
}
onMounted(() => {
  media = window.matchMedia('(max-width: 1023px)')
  syncPanel()
  media.addEventListener('change', syncPanel)
  document.addEventListener('keydown', onKeydown)
})
onUnmounted(() => {
  clearCopyTimer()
  media?.removeEventListener('change', syncPanel)
  document.removeEventListener('keydown', onKeydown)
})
</script>

<template>
  <div class="original-layer">
    <!-- 窄屏使用原生模态对话框隔离背景焦点，宽屏保留与回答并排核对。 -->
    <component :is="narrow ? 'dialog' : 'aside'" ref="panelEl" class="original-panel" aria-label="原文核对"
      data-testid="original-panel" @cancel.prevent="$emit('close')"
      @click.self="narrow && $event.clientY < panelEl.getBoundingClientRect().top && $emit('close')">
      <header class="original-header" @touchstart.passive="onSheetTouchStart" @touchmove.passive="onSheetTouchMove" @touchend="onSheetTouchEnd" @touchcancel="onSheetTouchEnd">
        <div class="original-header-title">
          <h2>原文依据</h2>
        </div>
        <div class="original-header-actions">
          <div v-if="rows?.length > 1 && currentRowIndex >= 0" class="original-pager" role="group" aria-label="切换上下条依据">
            <UiButton variant="ghost" size="icon-sm" aria-label="上一条依据" :disabled="!prevRow" @click="prevRow && $emit('showOriginal', { id: prevRow.evidence.id })">
              <ChevronLeft :size="15" aria-hidden="true" />
            </UiButton>
            <span class="original-pager-count" data-testid="original-pager">{{ currentRowIndex + 1 }} / {{ rows.length }}</span>
            <UiButton variant="ghost" size="icon-sm" aria-label="下一条依据" :disabled="!nextRow" @click="nextRow && $emit('showOriginal', { id: nextRow.evidence.id })">
              <ChevronRight :size="15" aria-hidden="true" />
            </UiButton>
          </div>
          <UiButton variant="ghost" size="icon" class="original-close" title="关闭原文" aria-label="关闭原文" data-testid="close-original" @click="$emit('close')">
            <X :size="18" aria-hidden="true" />
          </UiButton>
        </div>
      </header>
      <div class="original-body" aria-live="polite">
        <div v-if="rows?.length > 1" class="source-switch" role="group" aria-label="切换依据">
          <UiButton v-for="entry in rows" :key="entry.evidence.id" variant="ghost" size="icon"
            :aria-label="'依据 ' + entry.index" :aria-pressed="entry === row"
            @click="$emit('showOriginal', { id: entry.evidence.id })">{{ entry.index }}</UiButton>
        </div>
        <p v-if="state.originalBusy" class="inline-status-notice original-status" role="status">
          <span class="breath-dot" aria-hidden="true"></span>
          <span>正在核对当前原文…</span>
        </p>
        <template v-else-if="state.original && !mismatch">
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
          <p class="source-guide">{{ row.roles.map(role => roleLabels[role] || role).join(' · ') }}
            · {{ wholeContext ? '整段为返回的引文' : '高亮为本次引文' }}</p>
          <blockquote :class="{ 'whole-context': wholeContext }" class="original-text" data-testid="original-text">{{ originalParts.before }}<mark data-testid="original-mark">{{ originalParts.quote }}</mark>{{ originalParts.after }}</blockquote>
          <div v-if="originalLink" class="original-actions">
            <UiButton
              as="a"
              variant="ghost"
              size="sm"
              class="original-link"
              :href="originalLink"
              target="_blank"
              rel="noopener noreferrer"
              referrerpolicy="no-referrer"
              :title="state.original.title || undefined"
              data-testid="original-link"
            >
              <ExternalLink :size="14" aria-hidden="true" /><span class="original-link-copy"><span class="original-link-title">{{ state.original.title || '打开原件' }}</span><small v-if="sourceHost">{{ sourceHost }}</small></span>
            </UiButton>
            <UiButton variant="ghost" size="sm" class="copy-source" @click="copySource">
              <Check v-if="copyStatus === '已复制原件地址'" :size="14" aria-hidden="true" />
              <Copy v-else :size="14" aria-hidden="true" />{{ copyStatus === '已复制原件地址' ? '已复制' : '复制地址' }}
            </UiButton>
            <span v-if="copyStatus" role="status">{{ copyStatus }}</span>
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
        <UiNotice v-else-if="state.originalError || mismatch" variant="danger" role="alert" class="original-retry flex-wrap items-center" data-testid="original-error">
          <!-- 原文取回失败只影响原文本身：重试针对原文，不引导用户重新查询任务。 -->
          <span class="original-unavailable">{{ mismatch ? '返回的原文与引用不符，请重试。' : state.originalError }}</span>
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
    </component>
  </div>
</template>
