<script setup>
import { computed } from 'vue'
import PasswordInput from '../PasswordInput.vue'
import UiButton from '../ui/UiButton.vue'
import UiInput from '../ui/UiInput.vue'
import UiNotice from '../ui/UiNotice.vue'
const props = defineProps(['username', 'password', 'rememberMe', 'authChecking', 'loginBusy', 'identityBusy', 'reason', 'loginError', 'identityMessage'])
const emit = defineEmits(['update:username', 'update:password', 'update:rememberMe', 'login', 'logout', 'checkLogin'])
const usernameModel = computed({ get: () => props.username, set: value => emit('update:username', value) })
</script>

<template>
  <section class="login-view rule-login" aria-labelledby="login-title" data-testid="login-view">
    <div class="login-card">
      <h1 id="login-title">登录规则查证</h1>
      <p class="login-description">依据当前可核验的校园规则资料回答；无法确认时会明确说明。</p>
      <UiNotice v-if="authChecking" class="mt-2">正在核对登录状态…</UiNotice>
      <form class="login-form" @submit.prevent="$emit('login')">
        <label for="username">账号</label>
        <UiInput id="username" v-model="usernameModel" name="username" autocomplete="username" required maxlength="32" placeholder="输入账号" data-testid="username" :disabled="authChecking || loginBusy || identityBusy" />
        <label for="password">密码</label>
        <PasswordInput :model-value="password" @update:model-value="$emit('update:password', $event)" :disabled="authChecking || loginBusy || identityBusy" />
        <p id="password-hint" class="field-hint">请输入账号密码。</p>
        <label class="remember"><input type="checkbox" :checked="rememberMe" @change="$emit('update:rememberMe', $event.target.checked)" /> 保持登录</label>
        <RouterLink v-slot="{ href, navigate }" to="/register" custom>
          <UiButton as="a" size="sm" variant="link" class="justify-self-start" :href="href" @click="navigate">注册账号</UiButton>
        </RouterLink>
        <UiNotice v-show="loginError || identityMessage" id="login-feedback" as="p" class="login-feedback"
          variant="warn" role="status" aria-live="polite">{{ loginError || identityMessage }}</UiNotice>
        <UiButton class="login-submit" type="submit" data-testid="login-submit" :disabled="authChecking || loginBusy || identityBusy || reason === 'LOGIN_UNCONFIRMED'">
          {{ loginBusy || identityBusy ? '正在核对登录状态…' : '登录' }}
        </UiButton>
      </form>
      <UiButton v-if="reason === 'LOGOUT_UNCONFIRMED'" class="recovery-button" size="sm" variant="secondary" :disabled="identityBusy" @click="$emit('logout')">重试退出</UiButton>
      <UiButton v-if="reason === 'LOGIN_UNCONFIRMED'" class="recovery-button" size="sm" variant="secondary" :disabled="authChecking || identityBusy" @click="$emit('checkLogin')">核对登录状态</UiButton>
    </div>
  </section>
</template>
