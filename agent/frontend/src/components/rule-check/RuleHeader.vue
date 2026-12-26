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
import { computed, ref, watch, onMounted, onUnmounted, nextTick } from 'vue'
import { BookOpen, PanelLeft, SquarePen, X, ChevronDown, History, LogOut, Plus, User, UserRoundCog } from '@lucide/vue'
import UiBadge from '../ui/UiBadge.vue'
import UiButton from '../ui/UiButton.vue'
import UiPopover from '../ui/UiPopover.vue'

// 顶栏只转发操作，身份与查证状态继续由页面管理。
const props = defineProps(['chat', 'actor', 'identityBusy', 'canAskNew', 'newQuestionDisabled', 'recentTasks', 'recentDisabled'])
const emit = defineEmits(['logout', 'new-question', 'resume'])

// 切换时，迟到的关闭事件只能关闭它自己的浮层，避免收起刚打开的面板。
const openMenu = ref(null)
function setMenu(menu, expanded) {
  if (expanded) openMenu.value = menu
  else if (openMenu.value === menu) openMenu.value = null
}

const recentEntries = computed(() => (props.recentTasks || []).slice(0, 5))
const time = new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const wide = ref(false)
const expanded = ref(false)
const drawer = ref(null)
const opener = ref(null)
let media
function syncWidth() {
  if (drawer.value?.open) drawer.value.close()
  wide.value = media.matches
  expanded.value = props.chat && wide.value
}
onMounted(() => {
  media = window.matchMedia('(min-width: 1100px)')
  if (props.chat) syncWidth()
  media.addEventListener('change', syncWidth)
})
onUnmounted(() => media?.removeEventListener('change', syncWidth))
watch(() => props.chat, chat => {
  if (chat && media) syncWidth()
  else expanded.value = false
})
function dismissBackdrop(event) {
  if (!wide.value && event.clientX > drawer.value.getBoundingClientRect().right) drawer.value.close()
}
function toggleSidebar() {
  if (wide.value) {
    expanded.value = !expanded.value
    nextTick(() => {
      if (expanded.value) drawer.value?.querySelector('button')?.focus()
      else opener.value?.focus()
    })
  } else if (drawer.value?.open) {
    drawer.value.close()
  } else {
    drawer.value?.showModal()
    expanded.value = true
  }
}
function startNew() {
  if (!wide.value) drawer.value?.close()
  if (props.canAskNew) emit('new-question')
  else nextTick(() => document.getElementById('question-home')?.focus())
}
function resume(taskId) {
  if (!wide.value) drawer.value?.close()
  setMenu('recent', false)
  emit('resume', taskId)
}
const roleLabel = computed(() => props.actor?.role === 'USER' ? '学生查证身份' : '维护者身份')

watch(() => props.actor?.userId, () => { openMenu.value = null })
watch(() => recentEntries.value.length, count => { if (!count) setMenu('recent', false) })
function logout() {
  setMenu('identity', false)
  emit('logout')
}
</script>

<template>
  <header class="app-header" :class="{ 'has-sidebar': chat && wide && expanded }" data-testid="app-header">
    <template v-if="chat">
      <button v-show="!wide || !expanded" ref="opener" class="chat-icon" type="button" aria-label="打开侧栏"
        aria-controls="chat-sidebar" :aria-expanded="expanded" @click="toggleSidebar">
        <PanelLeft :size="20" aria-hidden="true" />
      </button>
      <component :is="wide ? 'aside' : 'dialog'" id="chat-sidebar" ref="drawer"
        v-show="!wide || expanded" class="chat-sidebar" aria-label="查证导航"
        @close="!wide && (expanded = false)" @click.self="dismissBackdrop">
        <div class="sidebar-top">
          <BookOpen :size="23" aria-hidden="true" />
          <button class="chat-icon" type="button" aria-label="收起侧栏" @click="toggleSidebar">
            <component :is="wide ? PanelLeft : X" :size="20" aria-hidden="true" />
          </button>
        </div>
        <button class="chat-link" type="button" :disabled="newQuestionDisabled" @click="startNew">
          <SquarePen :size="18" aria-hidden="true" />新对话
        </button>
        <section v-if="expanded" class="sidebar-history" aria-labelledby="history-heading">
          <h2 id="history-heading">最近查证</h2>
          <p v-if="!recentEntries.length">暂无查证记录</p>
          <button v-for="entry in recentEntries" :key="entry.taskId" class="chat-link" type="button"
            :disabled="recentDisabled" :title="entry.preview" @click="resume(entry.taskId)">
            <span>{{ entry.preview || '查证记录 · ' + time.format(entry.recordedAt) }}</span>
          </button>
          <p>本标签页保留最近 5 条，约 15 分钟。</p>
        </section>
        <RouterLink to="/account" class="chat-link sidebar-account">
          <UserRoundCog :size="19" aria-hidden="true" />账号设置
        </RouterLink>
      </component>
    </template>
    <RouterLink to="/rules" class="brand" aria-label="ZhkuAgent 校园规则查证助手首页">
      <span class="brand-mark" aria-hidden="true">Z</span>
      <span class="brand-copy"><strong>ZhkuAgent</strong><small>校园规则查证</small></span>
    </RouterLink>
    <div class="header-actions">
      <slot />
      <div v-if="recentEntries.length" class="recent-menu" data-testid="recent-tasks">
        <UiPopover :open="openMenu === 'recent'" class="recent-popover" aria-label="最近查证" @update:open="setMenu('recent', $event)">
          <template #trigger>
            <UiButton class="header-button recent-trigger" size="sm" variant="secondary" data-testid="recent-trigger"
              :aria-expanded="openMenu === 'recent'" :disabled="recentDisabled">
              <History :size="15" aria-hidden="true" />最近查证 <span class="recent-count">{{ recentEntries.length }}</span>
            </UiButton>
          </template>
          <ul class="recent-list">
            <li v-for="entry in recentEntries" :key="entry.taskId">
              <UiButton size="sm" variant="ghost" class="recent-entry" :title="entry.preview" :disabled="recentDisabled" @click="resume(entry.taskId)">
                <History :size="14" aria-hidden="true" />
                {{ entry.preview ? formatRecentPreview(entry.preview) : '查证记录 · ' + time.format(entry.recordedAt) }}
              </UiButton>
            </li>
          </ul>
          <p class="recent-hint">仅恢复本标签页约 15 分钟内任务；退出或换账号清除，不跨设备。</p>
        </UiPopover>
      </div>
      <UiButton v-if="canAskNew" class="header-button new-question-button" size="sm" variant="secondary"
        data-testid="new-question" label="新提问" :disabled="newQuestionDisabled" @click="emit('new-question')">
        <!-- 禁用态保留原生按钮中的纯文本，沿用已有 SSR 钩子。 -->
        <template v-if="!newQuestionDisabled" #default><Plus :size="15" aria-hidden="true" /></template>
      </UiButton>
      <div v-if="actor" class="identity-menu">
        <UiPopover :open="openMenu === 'identity'" class="identity-popover" width="230px" aria-label="当前身份" @update:open="setMenu('identity', $event)">
          <template #trigger>
            <UiButton class="header-button identity-button" size="sm" variant="secondary" data-testid="identity-button"
              :disabled="identityBusy" :aria-label="'账号信息：' + roleLabel">
              <User :size="15" aria-hidden="true" />
              <ChevronDown :size="12" class="identity-chevron transition-transform duration-za ease-za" aria-hidden="true" />
            </UiButton>
          </template>
          <UiBadge variant="accent">当前身份</UiBadge>
          <p class="identity-role">{{ roleLabel }}</p>
          <p v-if="actor.username" class="identity-id">账号：{{ actor.username }}</p>
          <p class="identity-id">用户 ID：{{ actor.userId }}</p>
          <RouterLink v-slot="{ href, navigate }" to="/account" custom>
            <UiButton as="a" size="sm" variant="secondary" class="identity-action" :href="href" @click="event => { setMenu('identity', false); navigate(event) }"><UserRoundCog :size="15" aria-hidden="true" />账号信息与密码</UiButton>
          </RouterLink>
          <UiButton class="identity-action" size="sm" variant="danger" data-testid="logout" :disabled="identityBusy" @click="logout">
            <LogOut :size="15" aria-hidden="true" />退出登录
          </UiButton>
        </UiPopover>
      </div>
    </div>
  </header>
</template>
