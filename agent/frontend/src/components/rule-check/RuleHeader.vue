<script>
const graphemeSegmenter = typeof Intl !== 'undefined' && typeof Intl.Segmenter === 'function'
  ? new Intl.Segmenter('zh-CN', { granularity: 'grapheme' })
  : null

// 只截断下拉菜单文案，恢复后仍能显示完整原题；按字素簇切分，避免拆断组合 emoji 或国旗序列。
export function formatRecentPreview(preview, limit = 16) {
  const graphemes = graphemeSegmenter
    ? Array.from(graphemeSegmenter.segment(preview), part => part.segment)
    : Array.from(preview)
  return graphemes.length > limit ? graphemes.slice(0, limit).join('') + '…' : preview
}
</script>

<script setup>
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'

// 顶部栏只做展示与事件转发：身份数据仍来自会话状态，退出仍走页面已有的 logout 流程。
const props = defineProps(['actor', 'identityBusy', 'canAskNew', 'newQuestionDisabled', 'recentTasks', 'recentDisabled'])
const emit = defineEmits(['logout', 'new-question', 'resume'])

const open = ref(false)
// 身份面板是页内浮层而非路由，因此自行处理外部点击与 Escape 关闭，避免遮挡后无法收起。
const menu = ref(null)
const recentMenu = ref(null)
const recentOpen = ref(false)
const recentEntries = computed(() => (props.recentTasks || []).slice(0, 5))
const time = new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const previewLabel = preview => formatRecentPreview(preview)
function resume(taskId) {
  recentOpen.value = false
  emit('resume', taskId)
}
const roleLabel = computed(() => props.actor?.role === 'USER' ? '学生查证身份' : '维护者身份')
const avatarText = computed(() => props.actor?.role === 'USER' ? '学' : '维')

function close() { open.value = false }
watch(() => props.actor?.userId, () => { close(); recentOpen.value = false })
watch(() => recentEntries.value.length, count => { if (!count) recentOpen.value = false })
function onPointerDown(event) {
  if (open.value && !menu.value?.contains(event.target)) close()
  if (recentOpen.value && !recentMenu.value?.contains(event.target)) recentOpen.value = false
}
function onKeydown(event) {
  if (event.key !== 'Escape') return
  if (recentOpen.value) {
    recentOpen.value = false
    recentMenu.value?.querySelector('button')?.focus()
  }
  if (open.value) {
    close()
    menu.value?.querySelector('button')?.focus()
  }
}
function logout() {
  close()
  emit('logout')
}

onMounted(() => {
  document.addEventListener('pointerdown', onPointerDown)
  document.addEventListener('keydown', onKeydown)
})
onUnmounted(() => {
  document.removeEventListener('pointerdown', onPointerDown)
  document.removeEventListener('keydown', onKeydown)
})
</script>

<template>
  <header class="app-header" data-testid="app-header">
    <RouterLink to="/rules" class="brand" aria-label="ZhkuAgent 校园规则查证助手首页">
      <span class="brand-mark" aria-hidden="true">Z</span>
      <span class="brand-copy"><strong>ZhkuAgent</strong><small>校园规则查证</small></span>
    </RouterLink>
    <div class="header-actions">
      <slot />
      <div v-if="recentEntries.length" ref="recentMenu" class="recent-menu" data-testid="recent-tasks">
        <button class="header-button recent-trigger" type="button" data-testid="recent-trigger" aria-controls="recent-popover" :aria-expanded="recentOpen" :disabled="recentDisabled" @click="recentOpen = !recentOpen; close()">
          最近查证 <span class="recent-count">{{ recentEntries.length }}</span>
        </button>
        <div v-if="recentOpen" id="recent-popover" class="recent-popover">
          <ul class="recent-list">
            <li v-for="entry in recentEntries" :key="entry.taskId">
              <button type="button" class="recent-entry" :title="entry.preview" :disabled="recentDisabled" @click="resume(entry.taskId)">
                {{ entry.preview ? previewLabel(entry.preview) : '查证记录 · ' + time.format(entry.recordedAt) }}
              </button>
            </li>
          </ul>
          <p class="recent-hint">仅恢复本标签页约 15 分钟内任务；退出或换账号清除，不跨设备。</p>
        </div>
      </div>
      <button v-if="canAskNew" class="header-button new-question-button" type="button" data-testid="new-question" :disabled="newQuestionDisabled" @click="$emit('new-question')">新提问</button>
      <div v-if="actor" ref="menu" class="identity-menu">
        <button class="header-button identity-button" type="button" data-testid="identity-button" :disabled="identityBusy" :aria-expanded="open ? 'true' : 'false'" aria-haspopup="dialog" :aria-label="'账号信息：' + roleLabel" @click="open = !open; recentOpen = false">
          <span aria-hidden="true">{{ avatarText }}</span>
        </button>
        <div v-if="open" class="identity-popover" role="dialog" aria-label="当前身份">
          <p class="identity-eyebrow">当前身份</p>
          <p class="identity-role">{{ roleLabel }}</p>
          <p v-if="actor.username" class="identity-id">账号：{{ actor.username }}</p>
          <p class="identity-id">用户 ID：{{ actor.userId }}</p>
          <RouterLink class="secondary-button identity-logout" to="/account" @click="close">账号信息与密码</RouterLink>
          <button class="secondary-button identity-logout" type="button" data-testid="logout" :disabled="identityBusy" @click="logout">退出登录</button>
        </div>
      </div>
    </div>
  </header>
</template>
