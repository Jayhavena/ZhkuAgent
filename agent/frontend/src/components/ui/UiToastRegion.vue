<script setup>
import { AlertCircle, AlertTriangle, CheckCircle2, Info } from '@lucide/vue'
import { useToast } from '../../state/toast.js'

const { state, pauseToast, resumeToast } = useToast()
const icons = { ok: CheckCircle2, info: Info, warn: AlertTriangle, danger: AlertCircle }
</script>

<template>
  <div class="za-toast-region za-portal" aria-live="polite" aria-atomic="true">
    <Transition name="za-toast">
      <div
        v-if="state.current"
        :key="state.current.id"
        class="za-toast"
        :class="'za-toast--' + state.current.tone"
        role="status"
        data-testid="toast"
        @mouseenter="pauseToast"
        @mouseleave="resumeToast"
      >
        <component :is="icons[state.current.tone] || CheckCircle2" :size="15" aria-hidden="true" />
        <span>{{ state.current.message }}</span>
      </div>
    </Transition>
  </div>
</template>
