<script setup>
import { computed, ref, watch, onMounted, onUnmounted, nextTick } from 'vue'
import { Info, PanelLeft, SquarePen, Ellipsis, X, ChevronDown, LogOut, User, UserRoundCog } from '@lucide/vue'
import BrandMark from '../ui/BrandMark.vue'
import UiBadge from '../ui/UiBadge.vue'
import UiButton from '../ui/UiButton.vue'
import UiPopover from '../ui/UiPopover.vue'

// 顶栏只转发操作，身份与查证状态继续由页面管理。
const props = defineProps(['chat', 'actor', 'identityBusy', 'canAskNew', 'newQuestionDisabled', 'recentTasks', 'activeTaskId', 'recentDisabled'])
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
const drawerClosing = ref(false)
let drawerCloseTimer
const drawer = ref(null)
const opener = ref(null)
let media
function clearDrawerCloseTimer() {
  if (drawerCloseTimer !== undefined) clearTimeout(drawerCloseTimer)
  drawerCloseTimer = undefined
}
function syncWidth() {
  openMenu.value = null
  clearDrawerCloseTimer()
  drawerClosing.value = false
  if (drawer.value?.open) drawer.value.close()
  wide.value = media.matches
  expanded.value = props.chat && wide.value
}
onMounted(() => {
  media = window.matchMedia('(min-width: 1100px)')
  if (props.chat) syncWidth()
  media.addEventListener('change', syncWidth)
})
onUnmounted(() => {
  clearDrawerCloseTimer()
  media?.removeEventListener('change', syncWidth)
})
watch(() => props.chat, chat => {
  if (chat && media) syncWidth()
  else expanded.value = false
})
function dismissBackdrop(event) {
  if (!wide.value && event.clientX > drawer.value.getBoundingClientRect().right) drawer.value.close()
}
function toggleSidebar() {
  openMenu.value = null
  if (wide.value) {
    expanded.value = !expanded.value
    nextTick(() => {
      if (expanded.value) drawer.value?.querySelector('button')?.focus()
      else opener.value?.focus()
    })
  } else if (drawer.value?.open) {
    drawer.value.close()
  } else {
    clearDrawerCloseTimer()
    drawerClosing.value = false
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
const roleLabel = computed(() => props.actor?.role === 'USER' ? '学生查证身份' : '维护者身份')

watch(() => props.actor?.userId, () => { openMenu.value = null })
// 菜单和原生抽屉不能同时消费 Escape。先关菜单并将焦点交回账号入口。
function onSidebarEscape(event) {
  if (openMenu.value !== 'identity') return
  event.preventDefault()
  event.stopPropagation()
  setMenu('identity', false)
  nextTick(() => drawer.value?.querySelector('.account-trigger')?.focus())
}
function finishDrawerClose() {
  if (expanded.value) return
  clearDrawerCloseTimer()
  drawerClosing.value = false
}
function closeDrawer() {
  if (wide.value) return
  setMenu('identity', false)
  expanded.value = false
  drawerClosing.value = true
  clearDrawerCloseTimer()
  drawerCloseTimer = setTimeout(finishDrawerClose, 260)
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
        aria-controls="chat-sidebar" :aria-expanded="expanded" :aria-haspopup="!wide ? 'dialog' : undefined" @click="toggleSidebar">
        <PanelLeft :size="20" aria-hidden="true" />
      </button>
      <component :is="wide ? 'aside' : 'dialog'" id="chat-sidebar" ref="drawer"
        v-show="!wide || expanded" class="chat-sidebar" aria-label="查证导航"
        @keydown.esc.capture="onSidebarEscape" @close="closeDrawer" @transitionend.self="finishDrawerClose" @click.self="dismissBackdrop">
        <div class="sidebar-top">
          <span class="sidebar-brand-group">
            <BrandMark size="sm" />
            <span>ZhkuAgent</span>
          </span>
          <button class="chat-icon" type="button" aria-label="收起侧栏" @click="toggleSidebar">
            <component :is="wide ? PanelLeft : X" :size="20" aria-hidden="true" />
          </button>
        </div>
        <button class="chat-link sidebar-new-question" type="button" :disabled="newQuestionDisabled" @click="startNew">
          <SquarePen :size="17" aria-hidden="true" />新提问
        </button>
        <section v-if="expanded || drawerClosing" class="sidebar-history" aria-labelledby="history-heading">
          <div class="sidebar-history-head">
            <h2 id="history-heading">最近查证</h2>
            <UiPopover v-if="recentEntries.length" inline align="start" side="bottom" width="216px" class="history-info-popover" aria-label="记录留存说明">
              <template #trigger>
                <button type="button" class="history-info-btn" aria-label="记录留存说明" title="记录留存说明">
                  <Info :size="13" aria-hidden="true" />
                </button>
              </template>
              本次登录仅在此标签页暂存最近 5 条，约 15 分钟。重新登录后需重新提问。
            </UiPopover>
          </div>
          <p v-if="!recentEntries.length">暂无查证记录</p>
          <button v-for="entry in recentEntries" :key="entry.taskId" class="chat-link"
            :class="{ 'chat-link--active': entry.taskId === activeTaskId }"
            :aria-current="entry.taskId === activeTaskId ? 'true' : undefined"
            type="button" :disabled="recentDisabled" :title="entry.preview" @click="resume(entry.taskId)">
            <span>{{ entry.preview || '查证记录 · ' + time.format(entry.recordedAt) }}</span>
          </button>
          <p v-if="recentEntries.length" class="sidebar-history-caption">仅本页暂存最近 5 条</p>
        </section>
        <div v-if="actor" class="sidebar-account">
          <UiPopover inline align="start" side="top" width="226px" class="account-actions" aria-label="账号操作"
            :open="openMenu === 'identity'" @update:open="setMenu('identity', $event)">
            <template #trigger>
              <button type="button" class="chat-link account-trigger" data-testid="identity-button"
                :disabled="identityBusy" :aria-label="'账号信息：' + roleLabel">
                <User :size="18" aria-hidden="true" /><span>{{ actor.username || '我的账号' }}</span>
                <Ellipsis :size="17" aria-hidden="true" />
              </button>
            </template>
            <RouterLink v-if="!identityBusy" to="/account" class="chat-link" @click="setMenu('identity', false)">
              <UserRoundCog :size="17" aria-hidden="true" />账号设置与密码
            </RouterLink>
            <div class="account-actions-danger">
              <button type="button" class="chat-link account-logout-link" data-testid="logout" :disabled="identityBusy" @click="logout">
                <LogOut :size="17" aria-hidden="true" />退出登录
              </button>
            </div>
          </UiPopover>
        </div>
      </component>
    </template>
    <RouterLink to="/rules" class="brand" aria-label="ZhkuAgent 校园规则查证助手首页">
      <BrandMark size="sm" />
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
