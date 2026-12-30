<script setup>
import { computed, ref, watch, onMounted, onUnmounted, nextTick } from 'vue'
import { BookOpen, PanelLeft, SquarePen, Ellipsis, X, Check, Pencil, Trash2, ChevronDown, LogOut, User, UserRoundCog } from '@lucide/vue'
import UiBadge from '../ui/UiBadge.vue'
import UiButton from '../ui/UiButton.vue'
import UiPopover from '../ui/UiPopover.vue'

// 顶栏只转发操作，身份与查证状态继续由页面管理。
const props = defineProps([
  'chat', 'actor', 'identityBusy', 'canAskNew', 'newQuestionDisabled',
  'recentTasks', 'recentDisabled',
  'sessions', 'sessionsEnabled', 'sessionsBusy', 'sessionsHasMore', 'sessionsError', 'activeSessionId'
])
const emit = defineEmits([
  'logout', 'new-question', 'resume',
  'open-session', 'load-more-sessions', 'rename-session', 'delete-session'
])

// 切换时，迟到的关闭事件只能关闭它自己的浮层，避免收起刚打开的面板。
const openMenu = ref(null)
const renamingId = ref(null)
const renameDraft = ref('')
const confirmingDeleteId = ref(null)
const renameInput = ref(null)

function setMenu(menu, expanded) {
  if (expanded) {
    openMenu.value = menu
    if (!menu?.startsWith('session:')) confirmingDeleteId.value = null
  } else if (openMenu.value === menu) {
    openMenu.value = null
    confirmingDeleteId.value = null
  }
}

const recentEntries = computed(() => (props.recentTasks || []).slice(0, 5))
const sessionEntries = computed(() => props.sessions || [])
const time = new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const wide = ref(false)
const expanded = ref(false)
const drawer = ref(null)
const opener = ref(null)
let media
function syncWidth() {
  openMenu.value = null
  confirmingDeleteId.value = null
  renamingId.value = null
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
  openMenu.value = null
  confirmingDeleteId.value = null
  renamingId.value = null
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
  emit('resume', taskId)
}
function openSession(sessionId) {
  if (renamingId.value === sessionId) return
  setMenu(`session:${sessionId}`, false)
  if (!wide.value) drawer.value?.close()
  emit('open-session', sessionId)
}
function beginRename(entry) {
  setMenu(`session:${entry.sessionId}`, false)
  renamingId.value = entry.sessionId
  renameDraft.value = entry.title
  nextTick(() => {
    const el = Array.isArray(renameInput.value) ? renameInput.value[0] : renameInput.value
    el?.focus()
    el?.select()
  })
}
function cancelRename() {
  renamingId.value = null
  renameDraft.value = ''
}
function commitRename(sessionId) {
  const value = renameDraft.value.trim()
  if (!value) {
    cancelRename()
    return
  }
  renamingId.value = null
  renameDraft.value = ''
  emit('rename-session', { sessionId, title: value })
}
function requestDelete(sessionId) {
  if (confirmingDeleteId.value !== sessionId) {
    confirmingDeleteId.value = sessionId
    return
  }
  setMenu(`session:${sessionId}`, false)
  confirmingDeleteId.value = null
  emit('delete-session', sessionId)
}
const roleLabel = computed(() => props.actor?.role === 'USER' ? '学生查证身份' : '维护者身份')

watch(() => props.actor?.userId, () => {
  openMenu.value = null
  renamingId.value = null
  confirmingDeleteId.value = null
})
// 菜单和原生抽屉不能同时消费 Escape。先关菜单或重命名框，再交回焦点。
function onSidebarEscape(event) {
  if (renamingId.value) {
    event.preventDefault()
    event.stopPropagation()
    cancelRename()
    return
  }
  if (!openMenu.value) return
  const wasIdentity = openMenu.value === 'identity'
  event.preventDefault()
  event.stopPropagation()
  setMenu(openMenu.value, false)
  if (wasIdentity) nextTick(() => drawer.value?.querySelector('.account-trigger')?.focus())
}
function closeDrawer() {
  if (wide.value) return
  setMenu(openMenu.value, false)
  renamingId.value = null
  expanded.value = false
}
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
        @keydown.esc.capture="onSidebarEscape" @close="closeDrawer" @click.self="dismissBackdrop">
        <div class="sidebar-top">
          <BookOpen :size="23" aria-hidden="true" />
          <button class="chat-icon" type="button" aria-label="收起侧栏" @click="toggleSidebar">
            <component :is="wide ? PanelLeft : X" :size="20" aria-hidden="true" />
          </button>
        </div>
        <button class="chat-link" type="button" :disabled="newQuestionDisabled" @click="startNew">
          <SquarePen :size="18" aria-hidden="true" />新提问
        </button>
        <section v-if="expanded" class="sidebar-history" aria-labelledby="history-heading">
          <h2 id="history-heading">{{ sessionsEnabled ? '历史会话' : '最近查证' }}</h2>
          <p v-if="sessionsError" class="sidebar-history-error" role="alert">{{ sessionsError }}</p>
          <template v-if="sessionsEnabled">
            <p v-if="!sessionEntries.length && !sessionsBusy && !sessionsError">暂无查证记录</p>
            <ul v-if="sessionEntries.length" class="session-list" data-testid="session-list">
              <li v-for="entry in sessionEntries" :key="entry.sessionId" class="session-row"
                :class="{ 'session-row--active': entry.sessionId === activeSessionId }"
                :data-session-id="entry.sessionId">
                <form v-if="renamingId === entry.sessionId" class="session-rename-form"
                  @submit.prevent="commitRename(entry.sessionId)">
                  <input ref="renameInput" v-model="renameDraft" class="session-rename-input" type="text"
                    maxlength="120" aria-label="会话名称" data-testid="session-rename-input"
                    @keydown.esc.prevent.stop="cancelRename" />
                  <button class="session-mini-btn" type="submit" aria-label="保存名称" data-testid="session-rename-save">
                    <Check :size="15" aria-hidden="true" />
                  </button>
                  <button class="session-mini-btn" type="button" aria-label="取消重命名" @click="cancelRename">
                    <X :size="15" aria-hidden="true" />
                  </button>
                </form>
                <template v-else>
                  <button class="chat-link session-row-main" type="button"
                    :disabled="recentDisabled" :title="entry.title"
                    :aria-current="entry.sessionId === activeSessionId ? 'true' : undefined"
                    @click="openSession(entry.sessionId)">
                    <span>{{ entry.title }}</span>
                  </button>
                  <UiPopover inline align="end" side="bottom" width="160px" class="session-menu"
                    :aria-label="'会话操作：' + entry.title"
                    :open="openMenu === 'session:' + entry.sessionId"
                    @update:open="setMenu('session:' + entry.sessionId, $event)">
                    <template #trigger>
                      <button type="button" class="session-more-btn"
                        :aria-label="'更多操作：' + entry.title"
                        :data-testid="'session-menu-' + entry.sessionId">
                        <Ellipsis :size="16" aria-hidden="true" />
                      </button>
                    </template>
                    <button type="button" class="chat-link session-menu-item"
                      data-testid="session-action-rename"
                      @click="beginRename(entry)">
                      <Pencil :size="15" aria-hidden="true" />重命名
                    </button>
                    <button type="button" class="chat-link session-menu-item"
                      :class="{ 'session-menu-item--danger': confirmingDeleteId === entry.sessionId }"
                      data-testid="session-action-delete"
                      @click="requestDelete(entry.sessionId)">
                      <Trash2 :size="15" aria-hidden="true" />{{ confirmingDeleteId === entry.sessionId ? '确认删除' : '删除' }}
                    </button>
                  </UiPopover>
                </template>
              </li>
            </ul>
            <button v-if="sessionsHasMore" class="chat-link session-load-more" type="button"
              :disabled="sessionsBusy" data-testid="session-load-more"
              @click="emit('load-more-sessions')">
              {{ sessionsBusy ? '正在加载…' : '加载更多' }}
            </button>
            <p v-if="sessionEntries.length" class="sidebar-history-note">会话保存在当前账号下，跨设备登录可继续查看；旧结论打开时会重新核验依据。</p>
          </template>
          <template v-else>
            <p v-if="!recentEntries.length">暂无查证记录</p>
            <button v-for="entry in recentEntries" :key="entry.taskId" class="chat-link" type="button"
              :disabled="recentDisabled" :title="entry.preview" @click="resume(entry.taskId)">
              <span>{{ entry.preview || '查证记录 · ' + time.format(entry.recordedAt) }}</span>
            </button>
            <p v-if="recentEntries.length">本次登录仅在此标签页暂存最近 5 条，约 15 分钟。重新登录后需重新提问。</p>
          </template>
        </section>
        <div v-if="actor" class="sidebar-account">
          <UiPopover inline align="start" side="top" width="226px" class="account-actions" aria-label="账号操作"
            :open="openMenu === 'identity'" @update:open="setMenu('identity', $event)">
            <template #trigger>
              <button type="button" class="chat-link account-trigger" data-testid="identity-button"
                :disabled="identityBusy" :aria-label="'账号信息：' + roleLabel">
                <User :size="18" aria-hidden="true" />我的账号
                <Ellipsis :size="17" aria-hidden="true" />
              </button>
            </template>
            <RouterLink v-if="!identityBusy" to="/account" class="chat-link" @click="setMenu('identity', false)">
              <UserRoundCog :size="17" aria-hidden="true" />账号设置与密码
            </RouterLink>
            <button type="button" class="chat-link" data-testid="logout" :disabled="identityBusy" @click="logout">
              <LogOut :size="17" aria-hidden="true" />退出登录
            </button>
          </UiPopover>
        </div>
      </component>
    </template>
    <RouterLink to="/rules" class="brand" aria-label="ZhkuAgent 校园规则查证助手首页">
      <span class="brand-mark" aria-hidden="true">Z</span>
      <span class="brand-copy"><strong>ZhkuAgent</strong><small>校园规则查证</small></span>
    </RouterLink>
    <div class="header-actions">
      <slot />
      <UiButton v-if="canAskNew && !(wide && expanded)" class="header-button new-question-button" size="icon" variant="ghost"
        data-testid="new-question" aria-label="新提问" title="新提问" :disabled="newQuestionDisabled" @click="startNew">
        <SquarePen :size="19" aria-hidden="true" />
      </UiButton>
      <div v-if="actor && !chat" class="identity-menu">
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
