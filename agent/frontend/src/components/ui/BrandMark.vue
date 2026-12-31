<script setup>
import { BookOpen } from '@lucide/vue'

defineProps({
  size: { type: String, default: 'sm', validator: value => ['sm', 'lg'].includes(value) },
})
</script>

<template>
  <span class="brand-mark" :class="size === 'lg' ? 'brand-mark--lg' : 'brand-mark--sm'" aria-hidden="true">
    <BookOpen :size="size === 'lg' ? 19 : 15" :stroke-width="2" />
  </span>
</template>
