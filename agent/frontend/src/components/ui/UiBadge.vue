<script setup>
import { cva } from 'class-variance-authority'
import { cn } from '../../lib/cn.js'

defineOptions({ inheritAttrs: false })
defineProps({ variant: { type: String, default: 'neutral' } })

const badge = cva('inline-flex items-center rounded-full px-1.5 py-0.5 text-xs font-semibold leading-none', {
  variants: {
    variant: {
      neutral: 'bg-subtle text-ink-secondary',
      accent: 'bg-accent-soft text-accent',
      ok: 'bg-status-ok-bg text-status-ok-fg',
      warn: 'bg-status-warn-bg text-status-warn-fg',
      danger: 'bg-status-danger-bg text-status-danger-fg',
    },
  },
})
</script>

<template>
  <span v-bind="{ ...$attrs, class: cn(badge({ variant }), $attrs.class) }"><slot /></span>
</template>
