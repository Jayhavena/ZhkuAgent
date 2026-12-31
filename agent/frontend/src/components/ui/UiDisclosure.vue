<script setup>
import { ref } from 'vue'
import { ChevronDown } from '@lucide/vue'

// 原生 details 保留 open 属性、toggle 事件和键盘操作，且 summary 必须是直接子元素。
const element = ref(null)
defineExpose({ element })
</script>

<template>
  <details ref="element" class="ui-disclosure">
    <summary class="flex cursor-pointer list-none items-center justify-between gap-2 rounded-za-sm px-2 py-1.5 text-ink-secondary transition-colors duration-za-fast ease-za hover:bg-hover">
      <slot name="summary" />
      <ChevronDown :size="16" class="disclosure-chevron shrink-0 transition-transform duration-za ease-za" aria-hidden="true" />
    </summary>
    <slot />
  </details>
</template>

<style scoped>
.ui-disclosure > summary::-webkit-details-marker { display: none; }
.ui-disclosure[open] > summary .disclosure-chevron { transform: rotate(180deg); }
</style>
