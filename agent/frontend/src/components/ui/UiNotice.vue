<script setup>
import { AlertCircle, AlertTriangle, CheckCircle2, Info } from '@lucide/vue'
import { cva } from 'class-variance-authority'
import { cn } from '../../lib/cn.js'

defineOptions({ inheritAttrs: false })
defineProps({
  as: { type: String, default: 'div', validator: value => ['div', 'p'].includes(value) },
  variant: { type: String, default: 'info' },
  role: { type: String, validator: value => ['status', 'alert'].includes(value) },
})

const icons = { info: Info, warn: AlertTriangle, danger: AlertCircle, ok: CheckCircle2 }
const notice = cva('flex items-start gap-2 rounded-r-[8px] rounded-l-none border-0 border-l-[3px] border-solid px-3 py-2 text-[13px] leading-relaxed', {
  variants: {
    variant: {
      info: 'border-l-strong bg-subtle text-ink-secondary',
      warn: 'border-l-status-warn-border bg-status-warn-bg text-status-warn-fg',
      danger: 'border-l-status-danger-border bg-status-danger-bg text-status-danger-fg',
      ok: 'border-l-accent bg-status-ok-bg text-status-ok-fg',
    },
  },
})
</script>

<template>
  <component :is="as" v-bind="{ ...$attrs, class: cn(notice({ variant }), $attrs.class) }"
    :role="role || (variant === 'danger' ? 'alert' : 'status')">
    <component :is="icons[variant]" :size="15" class="mt-0.5 shrink-0" aria-hidden="true" />
    <span class="min-w-0 break-words"><slot /></span>
    <span v-if="$slots.action" class="ml-auto shrink-0"><slot name="action" /></span>
  </component>
</template>
