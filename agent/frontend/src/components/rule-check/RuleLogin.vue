<script setup>
import { computed } from 'vue'
import { LogIn, LogOut, RefreshCw, UserPlus } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import UiInput from '../ui/UiInput.vue'
import UiNotice from '../ui/UiNotice.vue'
import UiPasswordInput from '../ui/UiPasswordInput.vue'
const props = defineProps(['username', 'password', 'rememberMe', 'authChecking', 'loginBusy', 'identityBusy', 'reason', 'loginError', 'identityMessage'])
const emit = defineEmits(['update:username', 'update:password', 'update:rememberMe', 'login', 'logout', 'checkLogin'])
const usernameModel = computed({ get: () => props.username, set: value => emit('update:username', value) })
</script>

<template>
  <section class="login-view rule-login" aria-labelledby="login-title" data-testid="login-view">
    <div class="login-card">
      <h1 id="login-title">登录规则查证</h1>
      <p class="login-description">依据当前可核验的校园规则资料回答，无法确认时会明确说明。重新登录后无法恢复上次的查证，请重新提问。</p>
      <UiNotice v-if="authChecking" class="mt-2">正在核对登录状态…</UiNotice>
      <form class="login-form" @submit.prevent="$emit('login')">
        <div class="auth-field">
          <label for="username">账号</label>
          <UiInput id="username" v-model="usernameModel" class="text-[16px]" name="username" autocomplete="username" required maxlength="100" placeholder="输入账号" data-testid="username" :disabled="authChecking || loginBusy || identityBusy" />
        </div>
        <div class="auth-field">
          <label for="password">密码</label>
          <!-- 登录表单不锁死注册下限，避免运维调整策略或旧账号密码长度变化时在前端被拦截。 -->
          <UiPasswordInput
            id="password"
            name="password"
            class="text-[16px]"
            placeholder="输入密码"
            :model-value="password"
            autocomplete="current-password"
            maxlength="64"
            required
            :disabled="authChecking || loginBusy || identityBusy"
            aria-describedby="login-feedback"
            @update:model-value="$emit('update:password', $event)"
          />
        </div>
        <label class="remember"><input type="checkbox" :checked="rememberMe" @change="$emit('update:rememberMe', $event.target.checked)" /> 保持登录（30 天内免重复登录）</label>
        <UiNotice v-show="loginError || identityMessage" id="login-feedback" as="p" class="login-feedback"
          variant="warn" role="status" aria-live="polite">{{ loginError || identityMessage }}</UiNotice>
        <UiButton class="login-submit" type="submit" data-testid="login-submit" :disabled="authChecking || loginBusy || identityBusy || reason === 'LOGIN_UNCONFIRMED'">
          <LogIn :size="16" aria-hidden="true" />
          {{ loginBusy || identityBusy ? '正在核对登录状态…' : '登录' }}
        </UiButton>
      </form>
      <UiButton v-if="reason === 'LOGOUT_UNCONFIRMED'" class="recovery-button" size="sm" variant="secondary" :disabled="identityBusy" @click="$emit('logout')"><LogOut :size="15" aria-hidden="true" />重试退出</UiButton>
      <UiButton v-if="reason === 'LOGIN_UNCONFIRMED'" class="recovery-button" size="sm" variant="secondary" :disabled="authChecking || identityBusy" @click="$emit('checkLogin')"><RefreshCw :size="15" aria-hidden="true" />核对登录状态</UiButton>
      <div class="auth-switch">
        <span>还没有账号？</span>
        <RouterLink v-slot="{ href, navigate }" to="/register" custom>
          <UiButton as="a" size="sm" variant="link" :href="href" @click="navigate"><UserPlus :size="15" aria-hidden="true" />注册新账号</UiButton>
        </RouterLink>
      </div>
    </div>
  </section>
</template>
