<script setup>
import { PopoverContent, PopoverPortal, PopoverRoot, PopoverTrigger } from 'radix-vue'
import { cn } from '../../lib/cn.js'

defineOptions({ inheritAttrs: false })
defineProps({
  inline: Boolean,
  align: { type: String, default: 'end' },
  width: { type: String, default: '320px' },
})
const panel = 'za-portal ui-popover z-30 w-[var(--za-popover-width)] max-w-[var(--radix-popover-content-available-width)] max-h-[var(--radix-popover-content-available-height)] overflow-auto rounded-za-md border border-solid border-default bg-surface p-3 shadow-popover'
const open = defineModel('open', { type: Boolean, default: undefined })
</script>

<template>
  <PopoverRoot v-model:open="open">
    <!-- as-child 让 Radix 接管同一个原生按钮的 ARIA 状态与焦点，避免嵌套按钮。 -->
    <PopoverTrigger as-child><slot name="trigger" /></PopoverTrigger>
    <!-- 原生模态抽屉外的浮层无法接收焦点，抽屉内的菜单需留在原 DOM 中。 -->
    <PopoverPortal :disabled="inline">
      <PopoverContent v-bind="{ ...$attrs, class: cn(panel, $attrs.class) }" :align="align" :side-offset="8" :collision-padding="12"
        :style="{ '--za-popover-width': width }">
        <slot />
      </PopoverContent>
    </PopoverPortal>
  </PopoverRoot>
</template>

<style>
/* Radix 跨组件挂载内容，使用浮层专属选择器避免 scoped 标记丢失。 */
.za-portal.ui-popover { transform-origin: var(--radix-popover-content-transform-origin); }
.za-portal.ui-popover[data-state="open"] { animation: za-popover-in var(--za-duration) var(--za-ease); }
.za-portal.ui-popover[data-state="closed"] { animation: za-popover-out var(--za-duration-exit) var(--za-ease-exit) forwards; }
@keyframes za-popover-in {
  from { opacity: 0; transform: translateY(-4px) scale(0.98); }
  to { opacity: 1; transform: translateY(0) scale(1); }
}
@keyframes za-popover-out {
  from { opacity: 1; transform: translateY(0) scale(1); }
  to { opacity: 0; transform: translateY(-4px) scale(0.98); }
}
@media (prefers-reduced-motion: reduce) {
  .za-portal.ui-popover[data-state="open"] { animation: za-fade-in 140ms ease-out; }
  .za-portal.ui-popover[data-state="closed"] { animation: za-fade-out 120ms ease-out forwards; }
}
</style>
