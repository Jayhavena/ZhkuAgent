<script setup>
import { computed, ref } from 'vue'
import { cn } from '../../lib/cn.js'

defineOptions({ inheritAttrs: false })
const props = defineProps({ modelValue: [String, Number], value: [String, Number] })
const emit = defineEmits(['update:modelValue'])
const element = ref(null)
defineExpose({ element })

// 走 Vue 原生 v-model 指令以保留输入法组合输入处理，同时允许独立 value 用法。
const valueModel = computed({
  get: () => props.modelValue ?? props.value ?? '',
  set: value => emit('update:modelValue', value),
})
</script>

<template>
  <input ref="element" v-bind="{ ...$attrs, class: cn('h-[44px] w-full min-w-0 rounded-za-sm border border-solid border-strong bg-surface px-3 font-sans text-base text-ink placeholder:text-ink-muted transition-colors duration-za-fast ease-za focus:border-accent focus:outline-none focus:shadow-[var(--za-focus-ring)] disabled:opacity-[.56] disabled:cursor-not-allowed', $attrs.class) }" v-model="valueModel" />
</template>
