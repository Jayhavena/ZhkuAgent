<script setup>
import { computed, ref } from 'vue'
import { cn } from '../../lib/cn.js'

defineOptions({ inheritAttrs: false })
const props = defineProps({ modelValue: [String, Number], value: [String, Number] })
const emit = defineEmits(['update:modelValue'])
const element = ref(null)
defineExpose({ element })

const valueModel = computed({
  get: () => props.modelValue ?? props.value ?? '',
  set: value => emit('update:modelValue', value),
})
</script>

<template>
  <textarea ref="element" v-bind="{ ...$attrs, class: cn('min-h-[42px] w-full min-w-0 rounded-za-sm border border-solid border-strong bg-subtle px-3 py-2 font-sans text-[16px] text-ink placeholder:text-ink-muted transition-colors duration-za-fast ease-za focus:border-accent focus:bg-surface disabled:opacity-[.56] disabled:cursor-not-allowed', $attrs.class) }" v-model="valueModel" />
</template>
