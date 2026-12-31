<script setup>
import { computed, nextTick, ref, onMounted, onUnmounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { AlertCircle, ArrowLeft, Check, ChevronRight, Circle, Copy, KeyRound, LogIn, LogOut, RefreshCw, UserPlus } from '@lucide/vue'
import { ruleTaskClient as api } from '../api/rule-task.js'
import { ruleCheckSession as session } from '../state/rule-check-session.js'
import { safeRuleReturn } from '../router/rule-auth.js'
import { showToast } from '../state/toast.js'
import StudentMemory from '../components/rule-check/StudentMemory.vue'
import RuleHeader from '../components/rule-check/RuleHeader.vue'
import BrandMark from '../components/ui/BrandMark.vue'
import UiButton from '../components/ui/UiButton.vue'
import UiInput from '../components/ui/UiInput.vue'
import UiNotice from '../components/ui/UiNotice.vue'
import UiPasswordInput from '../components/ui/UiPasswordInput.vue'
import UiToastRegion from '../components/ui/UiToastRegion.vue'
import '../styles/rule-check.css'

const route = useRoute(), router = useRouter()
const mode = computed(() => route.meta.accountMode)
const username = ref(''), password = ref(''), confirmPassword = ref(''), currentPassword = ref(''), inviteCode = ref('')
const remember = ref(true), busy = ref(false), message = ref(''), loginUnconfirmed = ref(false)
const capsLockOn = ref(false)
const usernameTouched = ref(false), passwordTouched = ref(false), confirmTouched = ref(false), submitted = ref(false)
const passwordPanelOpen = ref(false)
const passwordInputRef = ref(null)
const currentPasswordInputRef = ref(null)
const identityHint = '暂时无法核对登录状态，请稍后重试。'
if (mode.value === 'login' && route.query.identityBusy === '1') message.value = identityHint
const account = ref(null)
const supportsMemory = !['simulated', 'http-fixture'].includes(import.meta.env.VITE_DEMO_MODE)
const DEFAULT_REGISTER_POLICY = { inviteCodeRequired: false, minPasswordLength: 16 }
const registerPolicy = ref({ ...DEFAULT_REGISTER_POLICY })
const ACCOUNT_USERNAME_RE = /^[a-z][a-z0-9-]{2,31}$/
const PRINTABLE_ASCII_RE = /^[\x20-\x7e]+$/
const trimmedUsername = computed(() => username.value.trim())

// Reward Early, Punish Late：满足规则立即给正向绿勾，未满足只在失焦或提交后才报警告。
const usernameState = computed(() => {
  if (!trimmedUsername.value) return submitted.value ? 'warn' : 'idle'
  if (ACCOUNT_USERNAME_RE.test(trimmedUsername.value)) return 'ok'
  return usernameTouched.value || submitted.value ? 'warn' : 'idle'
})
const passwordLengthOk = computed(() => password.value.length >= registerPolicy.value.minPasswordLength && password.value.length <= 64)
const passwordCharsOk = computed(() => password.value.length > 0 && PRINTABLE_ASCII_RE.test(password.value))
const showPasswordWarnings = computed(() => passwordTouched.value || submitted.value)
const confirmMatchState = computed(() => {
  if (!confirmPassword.value) return 'idle'
  if (password.value === confirmPassword.value) return 'ok'
  return confirmTouched.value || submitted.value ? 'warn' : 'idle'
})
const displayAccountName = computed(() => account.value?.loginName || session.state.actor?.username || '未提供')
const accountInitial = computed(() => {
  const raw = displayAccountName.value
  return raw && raw !== '未提供' ? raw.slice(0, 1).toUpperCase() : 'Z'
})

const showSessionResetHint = computed(() =>
  mode.value === 'login' && (!!route.query.return || !!route.query.changed || !!route.query.changeUnknown || !!route.query.reason || route.query.identityBusy === '1'))
const reasonNotice = computed(() => {
  // 登录提交产生更具体的错误提示时，不再同时叠出顶部的会话过期横幅，避免同一张卡里堆两条同类警告。
  if (mode.value !== 'login' || message.value) return ''
  const reason = route.query.reason || session.state.reason
  if (reason === 'IDENTITY_CHANGED_ELSEWHERE') return '登录状态已在其他窗口变更，请重新登录。'
  if (reason === 'AUTH_EXPIRED') return '登录已失效，请重新登录。'
  return ''
})

let alive = true
const copyStatus = ref(null)
let copyResetTimer
const showFullUserId = ref(false)
function clearCopyTimer() {
  if (copyResetTimer !== undefined) clearTimeout(copyResetTimer)
  copyResetTimer = undefined
}
async function copyUserId() {
  const id = session.state.actor?.userId
  if (!id) return
  const epoch = session.state.epoch
  clearCopyTimer()
  let copied
  try {
    await navigator.clipboard.writeText(id)
    copied = true
  } catch {
    copied = false
  }
  // 复制反馈属于发起操作的身份，避免跨账号显示旧操作结果，成功后 1.8s 自动复位。
  if (alive && session.state.epoch === epoch && mode.value === 'account') {
    copyStatus.value = copied
    if (copied) {
      showToast('已复制用户 ID')
      copyResetTimer = setTimeout(() => {
        if (alive && session.state.epoch === epoch) copyStatus.value = null
      }, 1800)
    }
  }
}

function resetValidation() {
  usernameTouched.value = false
  passwordTouched.value = false
  confirmTouched.value = false
  submitted.value = false
  capsLockOn.value = false
}

function clearSecrets(clearInvite = false) {
  password.value = ''; confirmPassword.value = ''; currentPassword.value = ''
  if (clearInvite) inviteCode.value = ''
}

function togglePasswordPanel() {
  passwordPanelOpen.value = !passwordPanelOpen.value
  if (passwordPanelOpen.value) {
    nextTick(() => currentPasswordInputRef.value?.focus())
  } else {
    clearSecrets()
    resetValidation()
    message.value = ''
  }
}

function applyPrefilledLoginName() {
  // 改密后通过 history.state 内存态带回用户名，不落 URL 与 Web Storage，且绝不预填密码。
  if (mode.value !== 'login' || typeof window === 'undefined') return
  const prefill = window.history.state?.loginName
  if (typeof prefill === 'string' && prefill && !username.value) {
    username.value = prefill
    nextTick(() => passwordInputRef.value?.focus())
  }
}

async function loadRegisterPolicy() {
  if (mode.value !== 'register' && mode.value !== 'account') return
  try {
    const policy = await api.fetchRegisterPolicy()
    if (alive) registerPolicy.value = policy
  } catch {
    // 策略接口异常时平滑回退默认提示，不阻断页面打开。
    if (alive) registerPolicy.value = { ...DEFAULT_REGISTER_POLICY }
  }
}
async function loadAccount() {
  account.value = null
  if (mode.value !== 'account' || !session.state.actor) return
  try { const value = await api.account(); if (alive && mode.value === 'account') account.value = value }
  catch (error) { if (alive && error.code !== 'STALE_RESPONSE') message.value = '无法读取账号信息，请稍后重试。' }
}
watch(mode, () => {
  clearSecrets(true); clearCopyTimer(); resetValidation()
  message.value = ''; copyStatus.value = null; showFullUserId.value = false; passwordPanelOpen.value = false
  loadAccount(); loadRegisterPolicy(); applyPrefilledLoginName()
})
// 跨窗口身份换代后立即移除账号详情；不能等到用户下次导航才清理。
watch(() => session.state.epoch, () => {
  clearCopyTimer(); resetValidation()
  account.value = null; copyStatus.value = null; showFullUserId.value = false; passwordPanelOpen.value = false; clearSecrets(true)
}, { flush: 'sync' })
watch(() => [session.state.actor, session.state.identityBusy], ([actor, transitioning]) => {
  if (alive && mode.value === 'account' && !actor && !transitioning && !busy.value) router.replace('/login')
  // 守卫恢复身份与组件挂载存在竞态：挂载时 actor 可能尚未就绪，loadAccount 会提前返回。
  // 身份后到时必须补拉一次，否则页面会一直显示“未提供”，让用户误以为账号信息丢失。
  else if (alive && mode.value === 'account' && actor && !account.value && !busy.value) loadAccount()
})
onMounted(() => { loadAccount(); loadRegisterPolicy(); applyPrefilledLoginName() })
onUnmounted(() => { alive = false; clearCopyTimer(); clearSecrets(true); account.value = null })

async function submit() {
  if (busy.value || session.state.identityBusy || mode.value === 'login' && loginUnconfirmed.value) return
  submitted.value = true
  const minLen = registerPolicy.value.minPasswordLength
  if (mode.value === 'register') {
    const trimmed = username.value.trim()
    if (!ACCOUNT_USERNAME_RE.test(trimmed)) {
      message.value = '账号须以小写字母开头，3–32 位，仅支持小写字母、数字和短横线（-）。'; return
    }
    if (password.value.length < minLen || password.value.length > 64 || !PRINTABLE_ASCII_RE.test(password.value)) {
      message.value = `密码须为 ${minLen}–64 位英文、数字或常见符号。`; return
    }
    if (password.value !== confirmPassword.value) { message.value = '两次输入的密码不一致。'; return }
    if (registerPolicy.value.inviteCodeRequired && !inviteCode.value.trim()) {
      message.value = '请填写邀请码，可联系维护同学获取。'; return
    }
  } else if (mode.value === 'account') {
    passwordPanelOpen.value = true
    if (password.value.length < minLen || password.value.length > 64 || !PRINTABLE_ASCII_RE.test(password.value)) {
      message.value = `新密码须为 ${minLen}–64 位英文、数字或常见符号。`; return
    }
    if (password.value !== confirmPassword.value) { message.value = '两次输入的密码不一致。'; return }
  }
  const loginNameBeforeChange = account.value?.loginName || session.state.actor?.username || ''
  busy.value = true; message.value = ''
  try {
    if (mode.value === 'login') {
      await api.login(username.value.trim(), password.value, remember.value)
      if (alive) await router.replace(safeRuleReturn(route.query.return))
    } else if (mode.value === 'register') {
      const registeredName = username.value.trim()
      await api.register(registeredName, password.value, confirmPassword.value,
        registerPolicy.value.inviteCodeRequired ? inviteCode.value.trim() : undefined)
      if (alive) {
        clearSecrets(true)
        await router.push({ path: '/login', query: { return: safeRuleReturn(route.query.return), registered: '1' }, state: { loginName: registeredName } })
      }
    } else {
      await api.changePassword(currentPassword.value, password.value, confirmPassword.value)
      if (alive) {
        await router.replace({
          path: '/login',
          query: { return: '/rules', changed: '1' },
          state: loginNameBeforeChange ? { loginName: loginNameBeforeChange } : undefined,
        })
      }
    }
  } catch (error) {
    if (alive && mode.value === 'account' && !session.state.actor) {
      await router.replace({ path: '/login', query: { return: '/rules', ...(error.code === 'NETWORK_UNAVAILABLE' || error.code === 'BAD_RESPONSE' ? { changeUnknown: '1' } : {}) } })
    } else if (alive && mode.value === 'login' && error.status === 503 && error.code === 'IDENTITY_UNAVAILABLE') {
      message.value = identityHint
    } else if (alive && error.code !== 'STALE_RESPONSE') {
      if (mode.value === 'login' && (error.code === 'NETWORK_UNAVAILABLE' || error.code === 'BAD_RESPONSE')) loginUnconfirmed.value = true
      message.value = error.code === 'NETWORK_UNAVAILABLE' || error.code === 'BAD_RESPONSE'
        ? '操作结果尚未确认，请先核对账号状态，勿重复提交。'
        : error.code === 'INVALID_INVITE_CODE' ? '邀请码无效，请联系维护同学获取。'
          : error.status === 429 || error.code === 'RATE_LIMIT' ? '操作过于频繁，请稍后再试。'
            : error.status === 401 ? '账号或密码不正确，或登录已失效。'
              : error.status === 409 ? '账号已存在或当前状态冲突。'
                : error.code === 'INVALID_INPUT' ? '账号或密码格式不符合要求，请按提示核对后重试。'
                  : '操作未成功，请检查输入或稍后重试。'
      if (mode.value === 'login' && error.status === 401) {
        nextTick(() => passwordInputRef.value?.focus())
      }
    }
  } finally { clearSecrets(); if (alive) busy.value = false }
}
async function checkLogin() {
  if (busy.value) return
  busy.value = true
  try { await api.me(); loginUnconfirmed.value = false; if (alive) await router.replace(safeRuleReturn(route.query.return)) }
  catch (error) {
    if (alive && error.status === 401) { loginUnconfirmed.value = false; message.value = '当前未登录，请重试。' }
    else if (alive) message.value = identityHint
  } finally { if (alive) busy.value = false }
}
async function logout() {
  if (busy.value) return
  busy.value = true; message.value = ''
  try { await api.logout(); if (alive) await router.replace('/login') }
  catch { if (alive) message.value = '退出尚未确认，请重试退出。' }
  finally { if (alive) busy.value = false }
}
</script>
<template>
  <main class="account-page za-account-shell">
    <UiToastRegion />
    <RuleHeader v-if="mode === 'account'">
      <RouterLink v-slot="{ href, navigate }" to="/rules" custom>
        <UiButton as="a" class="header-button" size="sm" variant="secondary" :href="href" @click="navigate">
          <ArrowLeft :size="15" aria-hidden="true" />返回规则查证
        </UiButton>
      </RouterLink>
    </RuleHeader>

    <!-- 账号设置模式：顶部紧凑身份锚点 + 分组列表（Inset Grouped List） -->
    <div v-if="mode === 'account'" class="account-card account-card--settings">
      <h1 class="settings-page-heading">账号设置</h1>

      <div class="account-identity">
        <div class="account-identity-row">
          <span class="account-avatar" aria-hidden="true">{{ accountInitial }}</span>
          <div class="account-identity-main">
            <dl class="account-profile">
              <dt>账号</dt>
              <dd class="account-name">{{ displayAccountName }}</dd>
              <dt>用户 ID</dt>
              <dd
                class="account-user-id"
                :class="showFullUserId ? 'account-user-id--full' : 'account-user-id--collapsed'"
                :title="session.state.actor?.userId || undefined"
              >{{ session.state.actor?.userId || '未提供' }}</dd>
            </dl>
            <div v-if="session.state.actor?.userId" class="account-uid-row">
              <button
                type="button"
                class="account-uid-toggle"
                :aria-expanded="showFullUserId"
                data-testid="toggle-user-id"
                @click="showFullUserId = !showFullUserId"
              >
                {{ showFullUserId ? '收起账号 ID' : '查看账号 ID' }}
              </button>
              <button
                v-if="showFullUserId"
                type="button"
                class="account-uid-toggle account-uid-copy"
                aria-label="复制用户 ID"
                data-testid="copy-user-id"
                @click="copyUserId"
              >
                <Check v-if="copyStatus === true" :size="13" aria-hidden="true" />
                <Copy v-else :size="13" aria-hidden="true" />
                <span>{{ copyStatus === true ? '已复制' : '复制 ID' }}</span>
              </button>
            </div>
          </div>
        </div>
        <p v-if="copyStatus !== null" class="account-copy-status" :class="copyStatus ? 'account-copy-status--ok' : 'account-copy-status--warn'" role="status">
          <Check v-if="copyStatus" :size="13" aria-hidden="true" />
          <AlertCircle v-else :size="13" aria-hidden="true" />
          <span>{{ copyStatus ? '用户 ID 已复制。' : '复制失败，可选中用户 ID 手动复制。' }}</span>
        </p>
      </div>

      <StudentMemory v-if="supportsMemory && account && session.state.actor?.role === 'USER'" :key="session.state.epoch" />

      <section class="settings-group" aria-labelledby="security-heading">
        <div class="settings-group-head">
          <h2 id="security-heading" class="settings-group-title">安全与登录</h2>
        </div>
        <div class="settings-list">
          <button
            type="button"
            class="settings-row-btn"
            :aria-expanded="passwordPanelOpen"
            data-testid="toggle-password-panel"
            @click="togglePasswordPanel"
          >
            <span class="settings-row-label">
              <span class="settings-row-title">修改密码</span>
              <span class="settings-row-desc block">修改后需用新密码重新登录</span>
            </span>
            <span class="settings-row-control">
              <ChevronRight :size="16" class="settings-chevron" :class="{ 'settings-chevron--open': passwordPanelOpen }" aria-hidden="true" />
            </span>
          </button>

          <div
            class="settings-pwd-collapse"
            :class="{ 'settings-pwd-collapse--open': passwordPanelOpen }"
            :inert="!passwordPanelOpen"
            :aria-hidden="!passwordPanelOpen ? 'true' : undefined"
          >
            <div class="settings-pwd-collapse-inner">
              <div class="settings-pwd-panel">
                <form @submit.prevent="submit">
                  <div class="auth-field">
                    <label for="current-password">当前密码</label>
                    <UiPasswordInput
                      id="current-password"
                      ref="currentPasswordInputRef"
                      v-model="currentPassword"
                      placeholder="输入当前密码"
                      autocomplete="current-password"
                      required
                      :disabled="busy"
                      @caps-lock="capsLockOn = $event"
                    />
                  </div>
                  <div class="auth-field">
                    <div class="auth-field-head">
                      <label for="account-password">新密码</label>
                      <span v-if="capsLockOn" class="auth-caps-hint">已开启大写锁定</span>
                      <span v-else class="auth-field-count">{{ password.length }} / {{ registerPolicy.minPasswordLength }}–64</span>
                    </div>
                    <UiPasswordInput
                      id="account-password"
                      ref="passwordInputRef"
                      v-model="password"
                      :placeholder="`输入 ${registerPolicy.minPasswordLength}–64 位新密码`"
                      autocomplete="new-password"
                      maxlength="64"
                      required
                      :disabled="busy"
                      @blur="passwordTouched = true"
                      @caps-lock="capsLockOn = $event"
                    />
                    <ul class="password-rules" aria-label="密码格式要求" data-testid="password-rules">
                      <li class="rule-check-item" :class="passwordLengthOk ? 'rule-check-item--ok' : showPasswordWarnings && password.length ? 'rule-check-item--warn' : 'rule-check-item--idle'">
                        <Check v-if="passwordLengthOk" :size="13" aria-hidden="true" />
                        <AlertCircle v-else-if="showPasswordWarnings && password.length" :size="13" aria-hidden="true" />
                        <Circle v-else :size="12" aria-hidden="true" />
                        <span>{{ registerPolicy.minPasswordLength }}–64 位</span>
                      </li>
                      <li class="rule-check-item" :class="passwordCharsOk ? 'rule-check-item--ok' : showPasswordWarnings && password.length ? 'rule-check-item--warn' : 'rule-check-item--idle'">
                        <Check v-if="passwordCharsOk" :size="13" aria-hidden="true" />
                        <AlertCircle v-else-if="showPasswordWarnings && password.length" :size="13" aria-hidden="true" />
                        <Circle v-else :size="12" aria-hidden="true" />
                        <span>仅英文、数字或常见符号</span>
                      </li>
                    </ul>
                    <p class="sr-only">密码须为 {{ registerPolicy.minPasswordLength }}–64 位英文、数字或常见符号。</p>
                  </div>
                  <div class="auth-field">
                    <label for="confirm-password">确认密码</label>
                    <UiPasswordInput
                      id="confirm-password"
                      v-model="confirmPassword"
                      placeholder="再次输入新密码"
                      autocomplete="new-password"
                      maxlength="64"
                      required
                      :disabled="busy"
                      @blur="confirmTouched = true"
                    />
                    <p v-if="confirmMatchState !== 'idle'" class="field-hint rule-check-item" :class="'rule-check-item--' + confirmMatchState" data-testid="confirm-rule">
                      <Check v-if="confirmMatchState === 'ok'" :size="13" aria-hidden="true" />
                      <AlertCircle v-else :size="13" aria-hidden="true" />
                      <span>{{ confirmMatchState === 'ok' ? '两次密码一致' : '两次输入的密码不一致' }}</span>
                    </p>
                  </div>
                  <UiNotice v-show="message" as="p" class="feedback" variant="warn" role="status" aria-live="polite">{{ message }}</UiNotice>
                  <div class="settings-pwd-actions">
                    <UiButton type="button" size="sm" variant="secondary" :disabled="busy" @click="togglePasswordPanel">取消</UiButton>
                    <UiButton type="submit" size="sm" :disabled="busy || session.state.identityBusy">
                      <KeyRound :size="15" aria-hidden="true" />{{ busy ? '正在处理…' : '修改密码' }}
                    </UiButton>
                  </div>
                </form>
              </div>
            </div>
          </div>

          <button
            type="button"
            class="settings-row-btn account-logout"
            data-testid="logout"
            :disabled="busy"
            @click="logout"
          >
            <span class="settings-row-label">
              <span class="settings-row-title settings-row-title--danger">
                {{ session.state.reason === 'LOGOUT_UNCONFIRMED' ? '重试退出' : '退出登录' }}
              </span>
              <span class="settings-row-desc block">仅退出当前设备</span>
            </span>
            <span class="settings-row-control">
              <LogOut :size="16" class="text-status-danger-fg" aria-hidden="true" />
            </span>
          </button>
        </div>
      </section>

      <UiNotice v-if="!passwordPanelOpen && message" as="p" class="feedback" variant="warn" role="status" aria-live="polite">{{ message }}</UiNotice>
    </div>

    <!-- 登录 / 注册模式：去卡片化 368px 居中极简表单 -->
    <div v-else class="account-card account-card--auth">
      <div class="auth-head">
        <BrandMark size="lg" class="auth-head-mark" />
        <h1>{{ mode === 'login' ? '登录规则查证' : '注册账号' }}</h1>
        <p v-if="mode === 'login'" class="field-hint auth-subtitle">
          {{ showSessionResetHint ? '重新登录后无法恢复上次的查证，请重新提问。' : '使用学生账号登录，查校园规章并核对原文依据。' }}
        </p>
        <p v-else class="field-hint auth-subtitle">创建学生账号后即可使用校园规章查证与原文核对。</p>
      </div>

      <UiNotice v-if="route.query.registered" variant="ok">注册成功，请登录。</UiNotice>
      <UiNotice v-if="route.query.changed" variant="ok">密码已修改，请重新登录。</UiNotice>
      <UiNotice v-if="route.query.changeUnknown" variant="warn">修改结果尚未确认，请尝试登录以核对，不要重复提交。</UiNotice>
      <UiNotice v-if="reasonNotice" variant="warn" role="status">{{ reasonNotice }}</UiNotice>

      <form @submit.prevent="submit">
        <div class="auth-field">
          <div class="auth-field-head">
            <label for="account-username">账号</label>
            <span v-if="mode === 'register'" class="auth-field-count">{{ trimmedUsername.length }} / 3–32</span>
          </div>
          <UiInput
            id="account-username"
            v-model="username"
            autocomplete="username"
            required
            :maxlength="mode === 'register' ? 32 : 100"
            :placeholder="mode === 'register' ? '例如：zhangsan-2025' : '输入账号'"
            :disabled="busy"
            @blur="usernameTouched = true"
          />
          <p v-if="mode === 'register'" class="field-hint rule-check-item" :class="'rule-check-item--' + usernameState" data-testid="username-rule">
            <Check v-if="usernameState === 'ok'" :size="13" aria-hidden="true" />
            <AlertCircle v-else-if="usernameState === 'warn'" :size="13" aria-hidden="true" />
            <Circle v-else :size="12" aria-hidden="true" />
            <span>账号须以小写字母开头、3–32 位（仅小写字母、数字和短横线 -）。</span>
          </p>
        </div>

        <div class="auth-field">
          <div class="auth-field-head">
            <label for="account-password">{{ mode === 'login' ? '密码' : '新密码' }}</label>
            <span v-if="capsLockOn" class="auth-caps-hint">已开启大写锁定</span>
            <span v-else-if="mode === 'register'" class="auth-field-count">{{ password.length }} / {{ registerPolicy.minPasswordLength }}–64</span>
          </div>
          <UiPasswordInput
            id="account-password"
            ref="passwordInputRef"
            v-model="password"
            :placeholder="mode === 'login' ? '输入密码' : `输入 ${registerPolicy.minPasswordLength}–64 位新密码`"
            :autocomplete="mode === 'login' ? 'current-password' : 'new-password'"
            maxlength="64"
            required
            :disabled="busy"
            @blur="passwordTouched = true"
            @caps-lock="capsLockOn = $event"
          />
          <ul v-if="mode === 'register'" class="password-rules" aria-label="密码格式要求" data-testid="password-rules">
            <li class="rule-check-item" :class="passwordLengthOk ? 'rule-check-item--ok' : showPasswordWarnings && password.length ? 'rule-check-item--warn' : 'rule-check-item--idle'">
              <Check v-if="passwordLengthOk" :size="13" aria-hidden="true" />
              <AlertCircle v-else-if="showPasswordWarnings && password.length" :size="13" aria-hidden="true" />
              <Circle v-else :size="12" aria-hidden="true" />
              <span>{{ registerPolicy.minPasswordLength }}–64 位</span>
            </li>
            <li class="rule-check-item" :class="passwordCharsOk ? 'rule-check-item--ok' : showPasswordWarnings && password.length ? 'rule-check-item--warn' : 'rule-check-item--idle'">
              <Check v-if="passwordCharsOk" :size="13" aria-hidden="true" />
              <AlertCircle v-else-if="showPasswordWarnings && password.length" :size="13" aria-hidden="true" />
              <Circle v-else :size="12" aria-hidden="true" />
              <span>仅英文、数字或常见符号</span>
            </li>
          </ul>
          <p v-if="mode === 'register'" class="sr-only">密码须为 {{ registerPolicy.minPasswordLength }}–64 位英文、数字或常见符号。</p>
        </div>

        <div v-if="mode === 'register'" class="auth-field">
          <label for="confirm-password">确认密码</label>
          <UiPasswordInput
            id="confirm-password"
            v-model="confirmPassword"
            placeholder="再次输入新密码"
            autocomplete="new-password"
            maxlength="64"
            required
            :disabled="busy"
            @blur="confirmTouched = true"
          />
          <p v-if="confirmMatchState !== 'idle'" class="field-hint rule-check-item" :class="'rule-check-item--' + confirmMatchState" data-testid="confirm-rule">
            <Check v-if="confirmMatchState === 'ok'" :size="13" aria-hidden="true" />
            <AlertCircle v-else :size="13" aria-hidden="true" />
            <span>{{ confirmMatchState === 'ok' ? '两次密码一致' : '两次输入的密码不一致' }}</span>
          </p>
        </div>

        <div v-if="mode === 'register' && registerPolicy.inviteCodeRequired" class="auth-field">
          <label for="register-invite-code">邀请码</label>
          <UiInput id="register-invite-code" v-model="inviteCode" autocomplete="off" required maxlength="128" placeholder="输入试点邀请码" :disabled="busy" />
          <p class="field-hint">试跑期间注册需填写邀请码，请联系维护同学获取。</p>
        </div>

        <label v-if="mode === 'login'" class="remember"><input v-model="remember" type="checkbox" :disabled="busy" /> 保持登录（30 天内免重复登录）</label>
        <UiNotice v-show="message" as="p" class="feedback" variant="warn" role="status" aria-live="polite">{{ message }}</UiNotice>
        <UiButton type="submit" :disabled="busy || session.state.identityBusy || (mode === 'login' && loginUnconfirmed)">
          <component :is="mode === 'login' ? LogIn : UserPlus" :size="16" aria-hidden="true" />
          {{ busy ? '正在处理…' : mode === 'login' ? '登录' : '注册' }}
        </UiButton>
      </form>

      <UiButton v-if="mode === 'login' && loginUnconfirmed" class="account-recovery" size="sm" variant="secondary" :disabled="busy" @click="checkLogin">
        <RefreshCw :size="15" aria-hidden="true" />核对登录状态
      </UiButton>

      <div v-if="mode === 'login'" class="auth-switch">
        <span>还没有账号？</span>
        <RouterLink v-slot="{ href, navigate }"
          :to="{ path: '/register', query: { return: safeRuleReturn(route.query.return) } }" custom>
          <UiButton as="a" size="sm" variant="link" :href="href" @click="navigate"><UserPlus :size="15" aria-hidden="true" />注册新账号</UiButton>
        </RouterLink>
      </div>
      <div v-if="mode === 'register'" class="auth-switch">
        <span>已有账号？</span>
        <RouterLink v-slot="{ href, navigate }"
          :to="{ path: '/login', query: { return: safeRuleReturn(route.query.return) } }" custom>
          <UiButton as="a" size="sm" variant="link" :href="href" @click="navigate"><LogIn :size="15" aria-hidden="true" />直接登录</UiButton>
        </RouterLink>
      </div>

      <div v-if="session.state.reason === 'LOGOUT_UNCONFIRMED'" class="account-danger mt-4">
        <UiButton class="account-logout w-full" size="sm" variant="danger" data-testid="logout" :disabled="busy" @click="logout">
          <LogOut :size="15" aria-hidden="true" />重试退出
        </UiButton>
      </div>
    </div>
  </main>
</template>
