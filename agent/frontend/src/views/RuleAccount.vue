<script setup>
import { computed, ref, onMounted, onUnmounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowLeft, Check, Copy, KeyRound, LogIn, LogOut, RefreshCw, UserPlus } from '@lucide/vue'
import { ruleTaskClient as api } from '../api/rule-task.js'
import { ruleCheckSession as session } from '../state/rule-check-session.js'
import { safeRuleReturn } from '../router/rule-auth.js'
import StudentMemory from '../components/rule-check/StudentMemory.vue'
import RuleHeader from '../components/rule-check/RuleHeader.vue'
import UiBadge from '../components/ui/UiBadge.vue'
import UiButton from '../components/ui/UiButton.vue'
import UiInput from '../components/ui/UiInput.vue'
import UiNotice from '../components/ui/UiNotice.vue'
import '../styles/rule-check.css'

const route = useRoute(), router = useRouter()
const mode = computed(() => route.meta.accountMode)
const username = ref(''), password = ref(''), confirmPassword = ref(''), currentPassword = ref(''), inviteCode = ref('')
const remember = ref(true), busy = ref(false), message = ref(''), loginUnconfirmed = ref(false)
const identityHint = '暂时无法核对登录状态，请稍后重试。'
if (mode.value === 'login' && route.query.identityBusy === '1') message.value = identityHint
const account = ref(null)
const supportsMemory = !['simulated', 'http-fixture'].includes(import.meta.env.VITE_DEMO_MODE)
const DEFAULT_REGISTER_POLICY = { inviteCodeRequired: false, minPasswordLength: 16 }
const registerPolicy = ref({ ...DEFAULT_REGISTER_POLICY })
const ACCOUNT_USERNAME_RE = /^[a-z][a-z0-9-]{2,31}$/
const PRINTABLE_ASCII_RE = /^[\x20-\x7e]+$/
let alive = true
const copyStatus = ref(null)
async function copyUserId() {
  const id = session.state.actor?.userId
  if (!id) return
  const epoch = session.state.epoch
  let copied
  try {
    await navigator.clipboard.writeText(id)
    copied = true
  } catch {
    copied = false
  }
  // 复制反馈属于发起操作的身份，避免跨账号显示旧操作结果。
  if (alive && session.state.epoch === epoch && mode.value === 'account') copyStatus.value = copied
}
function clearSecrets(clearInvite = false) {
  password.value = ''; confirmPassword.value = ''; currentPassword.value = ''
  if (clearInvite) inviteCode.value = ''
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
watch(mode, () => { clearSecrets(true); message.value = ''; copyStatus.value = null; loadAccount(); loadRegisterPolicy() })
// 跨窗口身份换代后立即移除账号详情；不能等到用户下次导航才清理。
watch(() => session.state.epoch, () => { account.value = null; copyStatus.value = null; clearSecrets(true) }, { flush: 'sync' })
watch(() => [session.state.actor, session.state.identityBusy], ([actor, transitioning]) => {
  if (alive && mode.value === 'account' && !actor && !transitioning && !busy.value) router.replace('/login')
  // 守卫恢复身份与组件挂载存在竞态：挂载时 actor 可能尚未就绪，loadAccount 会提前返回。
  // 身份后到时必须补拉一次，否则页面会一直显示“未提供”，让用户误以为账号信息丢失。
  else if (alive && mode.value === 'account' && actor && !account.value && !busy.value) loadAccount()
})
onMounted(() => { loadAccount(); loadRegisterPolicy() })
onUnmounted(() => { alive = false; clearSecrets(true); account.value = null })
async function submit() {
  if (busy.value || session.state.identityBusy || mode.value === 'login' && loginUnconfirmed.value) return
  const minLen = registerPolicy.value.minPasswordLength
  if (mode.value === 'register') {
    const trimmedUsername = username.value.trim()
    if (!ACCOUNT_USERNAME_RE.test(trimmedUsername)) {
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
    if (password.value.length < minLen || password.value.length > 64 || !PRINTABLE_ASCII_RE.test(password.value)) {
      message.value = `新密码须为 ${minLen}–64 位英文、数字或常见符号。`; return
    }
    if (password.value !== confirmPassword.value) { message.value = '两次输入的密码不一致。'; return }
  }
  busy.value = true; message.value = ''
  try {
    if (mode.value === 'login') {
      await api.login(username.value.trim(), password.value, remember.value)
      if (alive) await router.replace(safeRuleReturn(route.query.return))
    } else if (mode.value === 'register') {
      await api.register(username.value.trim(), password.value, confirmPassword.value,
        registerPolicy.value.inviteCodeRequired ? inviteCode.value.trim() : undefined)
      if (alive) { clearSecrets(true); await router.push({ path: '/login', query: { return: safeRuleReturn(route.query.return), registered: '1' } }) }
    } else {
      await api.changePassword(currentPassword.value, password.value, confirmPassword.value)
      if (alive) await router.replace({ path: '/login', query: { return: '/rules', changed: '1' } })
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
    <RuleHeader>
      <RouterLink v-slot="{ href, navigate }" to="/rules" custom>
        <UiButton as="a" class="header-button" size="sm" variant="secondary" :href="href" @click="navigate">
          <ArrowLeft :size="15" aria-hidden="true" />返回规则查证
        </UiButton>
      </RouterLink>
    </RuleHeader>
    <div class="account-card">
      <h1>{{ mode === 'login' ? '登录规则查证' : mode === 'register' ? '注册账号' : '账号信息' }}</h1>
      <p v-if="mode === 'login'" class="field-hint">重新登录后无法恢复上次的查证，请重新提问。</p>
      <UiNotice v-if="route.query.registered" variant="ok">注册成功，请登录。</UiNotice>
      <UiNotice v-if="route.query.changed" variant="ok">密码已修改，请重新登录。</UiNotice>
      <UiNotice v-if="route.query.changeUnknown" variant="warn">修改结果尚未确认，请尝试登录以核对，不要重复提交。</UiNotice>
      <template v-if="mode === 'account'">
        <div class="account-identity">
          <dl class="account-profile">
            <dt>账号</dt><dd class="account-name"><UiBadge :variant="account ? 'accent' : 'neutral'" class="text-[length:inherit] font-bold whitespace-normal">{{ account?.loginName || '未提供' }}</UiBadge></dd>
            <dt>用户 ID</dt><dd class="account-user-id">{{ session.state.actor?.userId || '未提供' }}</dd>
          </dl>
          <UiButton v-if="session.state.actor?.userId" class="account-copy" variant="ghost" size="icon-sm"
            aria-label="复制用户 ID" title="复制用户 ID" @click="copyUserId">
            <Check v-if="copyStatus === true" :size="16" aria-hidden="true" />
            <Copy v-else :size="16" aria-hidden="true" />
          </UiButton>
        </div>
        <UiNotice v-if="copyStatus !== null" :variant="copyStatus ? 'ok' : 'warn'">
          {{ copyStatus ? '用户 ID 已复制。' : '复制失败，可选中用户 ID 手动复制。' }}
        </UiNotice>
        <StudentMemory v-if="supportsMemory && account && session.state.actor?.role === 'USER'" :key="session.state.epoch" />
        <h2>修改密码</h2>
      </template>
      <form @submit.prevent="submit">
        <template v-if="mode !== 'account'">
          <label for="account-username">账号</label>
          <UiInput id="account-username" v-model="username" autocomplete="username" required :maxlength="mode === 'register' ? 32 : 100" :placeholder="mode === 'register' ? '例如：zhangsan-2025' : '输入账号'" :disabled="busy" />
          <p v-if="mode === 'register'" class="field-hint">账号须以小写字母开头、3–32 位（仅小写字母、数字和短横线 -）。</p>
        </template>
        <template v-if="mode === 'account'"><label for="current-password">当前密码</label><UiInput id="current-password" placeholder="输入当前密码" v-model="currentPassword" type="password" autocomplete="current-password" required :disabled="busy" /></template>
        <label for="account-password">{{ mode === 'login' ? '密码' : '新密码' }}</label>
        <UiInput id="account-password" :placeholder="mode === 'login' ? '输入密码' : `输入 ${registerPolicy.minPasswordLength}–64 位新密码`" v-model="password" type="password" :autocomplete="mode === 'login' ? 'current-password' : 'new-password'" required :disabled="busy" />
        <p v-if="mode === 'register' || mode === 'account'" class="field-hint">密码须为 {{ registerPolicy.minPasswordLength }}–64 位英文、数字或常见符号。</p>
        <template v-if="mode !== 'login'"><label for="confirm-password">确认密码</label><UiInput id="confirm-password" placeholder="再次输入新密码" v-model="confirmPassword" type="password" autocomplete="new-password" required :disabled="busy" /></template>
        <template v-if="mode === 'register' && registerPolicy.inviteCodeRequired">
          <label for="register-invite-code">邀请码</label>
          <UiInput id="register-invite-code" v-model="inviteCode" autocomplete="off" required maxlength="128" placeholder="输入试点邀请码" :disabled="busy" />
          <p class="field-hint">试跑期间注册需填写邀请码，请联系维护同学获取。</p>
        </template>
        <label v-if="mode === 'login'" class="remember"><input v-model="remember" type="checkbox" :disabled="busy" /> 保持登录</label>
        <UiNotice v-show="message" as="p" class="feedback" variant="warn" role="status" aria-live="polite">{{ message }}</UiNotice>
        <UiButton type="submit" :disabled="busy || session.state.identityBusy || (mode === 'login' && loginUnconfirmed)">
          <component :is="mode === 'login' ? LogIn : mode === 'register' ? UserPlus : KeyRound" :size="16" aria-hidden="true" />
          {{ busy ? '正在处理…' : mode === 'login' ? '登录' : mode === 'register' ? '注册' : '修改密码' }}
        </UiButton>
      </form>
      <UiButton v-if="mode === 'login' && loginUnconfirmed" class="account-recovery" size="sm" variant="secondary" :disabled="busy" @click="checkLogin"><RefreshCw :size="15" aria-hidden="true" />核对登录状态</UiButton>
      <RouterLink v-if="mode === 'login'" v-slot="{ href, navigate }"
        :to="{ path: '/register', query: { return: safeRuleReturn(route.query.return) } }" custom>
        <UiButton as="a" size="sm" variant="link" :href="href" @click="navigate"><UserPlus :size="15" aria-hidden="true" />注册新账号</UiButton>
      </RouterLink>
      <RouterLink v-if="mode === 'register'" v-slot="{ href, navigate }"
        :to="{ path: '/login', query: { return: safeRuleReturn(route.query.return) } }" custom>
        <UiButton as="a" size="sm" variant="link" :href="href" @click="navigate"><LogIn :size="15" aria-hidden="true" />已有账号？登录</UiButton>
      </RouterLink>
      <div v-if="mode === 'account' || session.state.reason === 'LOGOUT_UNCONFIRMED'" class="account-danger">
        <UiButton class="account-logout" size="sm" variant="danger" data-testid="logout" :disabled="busy" @click="logout">
          <LogOut :size="15" aria-hidden="true" />
          {{ session.state.reason === 'LOGOUT_UNCONFIRMED' ? '重试退出' : '退出登录' }}
        </UiButton>
      </div>
    </div>
  </main>
</template>
