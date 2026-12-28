<script setup>
import { computed, ref, watch } from 'vue'
import { Eye, EyeOff, LogIn, LogOut, RefreshCw, UserPlus } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import UiInput from '../ui/UiInput.vue'
import UiNotice from '../ui/UiNotice.vue'
const props = defineProps(['username', 'password', 'rememberMe', 'authChecking', 'loginBusy', 'identityBusy', 'reason', 'loginError', 'identityMessage'])
const emit = defineEmits(['update:username', 'update:password', 'update:rememberMe', 'login', 'logout', 'checkLogin'])
const usernameModel = computed({ get: () => props.username, set: value => emit('update:username', value) })
const visible = ref(false)
// 提交后清空密码时同时恢复掩码，下一次输入仍按密码字段显示。
watch(() => props.password, value => { if (!value) visible.value = false })
</script>

<template>
  <section class="login-view rule-login" aria-labelledby="login-title" data-testid="login-view">
    <div class="login-card">
      <h1 id="login-title">登录规则查证</h1>
      <p class="login-description">依据当前可核验的校园规则资料回答，无法确认时会明确说明。重新登录后无法恢复上次的查证，请重新提问。</p>
      <UiNotice v-if="authChecking" class="mt-2">正在核对登录状态…</UiNotice>
      <form class="login-form" @submit.prevent="$emit('login')">
        <label for="username">账号</label>
        <UiInput id="username" v-model="usernameModel" class="text-[16px]" name="username" autocomplete="username" required maxlength="32" placeholder="输入账号" data-testid="username" :disabled="authChecking || loginBusy || identityBusy" />
        <label for="password">密码</label>
        <div class="password-field">
          <UiInput id="password" name="password" class="text-[16px]" :model-value="password" @update:model-value="$emit('update:password', $event)"
            :type="visible ? 'text' : 'password'" autocomplete="current-password" minlength="16" maxlength="64" required
            :disabled="authChecking || loginBusy || identityBusy" aria-describedby="password-hint login-feedback" />
          <UiButton variant="ghost" size="icon" :disabled="authChecking || loginBusy || identityBusy"
            :aria-label="visible ? '隐藏密码' : '显示密码'" :aria-pressed="visible" aria-controls="password" @click="visible = !visible">
            <component :is="visible ? EyeOff : Eye" :size="18" aria-hidden="true" />
          </UiButton>
        </div>
        <p id="password-hint" class="field-hint">请输入账号密码。</p>
        <label class="remember"><input type="checkbox" :checked="rememberMe" @change="$emit('update:rememberMe', $event.target.checked)" /> 保持登录</label>
        <RouterLink v-slot="{ href, navigate }" to="/register" custom>
          <UiButton as="a" size="sm" variant="link" class="justify-self-start" :href="href" @click="navigate"><UserPlus :size="15" aria-hidden="true" />注册账号</UiButton>
        </RouterLink>
        <UiNotice v-show="loginError || identityMessage" id="login-feedback" as="p" class="login-feedback"
          variant="warn" role="status" aria-live="polite">{{ loginError || identityMessage }}</UiNotice>
        <UiButton class="login-submit" type="submit" data-testid="login-submit" :disabled="authChecking || loginBusy || identityBusy || reason === 'LOGIN_UNCONFIRMED'">
          <LogIn :size="16" aria-hidden="true" />
          {{ loginBusy || identityBusy ? '正在核对登录状态…' : '登录' }}
        </UiButton>
      </form>
      <UiButton v-if="reason === 'LOGOUT_UNCONFIRMED'" class="recovery-button" size="sm" variant="secondary" :disabled="identityBusy" @click="$emit('logout')"><LogOut :size="15" aria-hidden="true" />重试退出</UiButton>
      <UiButton v-if="reason === 'LOGIN_UNCONFIRMED'" class="recovery-button" size="sm" variant="secondary" :disabled="authChecking || identityBusy" @click="$emit('checkLogin')"><RefreshCw :size="15" aria-hidden="true" />核对登录状态</UiButton>
    </div>
  </section>
</template>
