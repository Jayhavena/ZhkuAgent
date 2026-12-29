<script setup>
import { ref, watch } from 'vue'
import { Eye, EyeOff } from '@lucide/vue'
import UiButton from './UiButton.vue'
import UiInput from './UiInput.vue'

defineOptions({ inheritAttrs: false })

const props = defineProps({
  modelValue: { type: String, default: '' },
  id: { type: String, required: true },
  disabled: Boolean,
})
const emit = defineEmits(['update:modelValue'])

const visible = ref(false)
// 提交、重置或身份换代清空密码时立即恢复掩码，避免明文残留给下一次输入。
watch(() => props.modelValue, value => {
  if (!value) visible.value = false
})
</script>

<template>
  <div class="password-field">
    <UiInput
      :id="id"
      v-bind="$attrs"
      :model-value="modelValue"
      :type="visible ? 'text' : 'password'"
      :disabled="disabled"
      @update:model-value="emit('update:modelValue', $event)"
    />
    <UiButton
      type="button"
      variant="ghost"
      size="icon"
      class="password-toggle"
      :disabled="disabled"
      :aria-label="visible ? '隐藏密码' : '显示密码'"
      :aria-pressed="visible"
      :aria-controls="id"
      @click="visible = !visible"
    >
      <component :is="visible ? EyeOff : Eye" :size="17" aria-hidden="true" />
    </UiButton>
  </div>
</template>
