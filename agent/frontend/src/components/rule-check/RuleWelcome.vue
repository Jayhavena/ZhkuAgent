<script setup>
import { ref } from 'vue'
import { ChevronDown } from '@lucide/vue'
const expanded = ref(false)
import RuleComposer from './RuleComposer.vue'
import UiButton from '../ui/UiButton.vue'
defineProps(['question', 'composerDisabled', 'busy', 'sampleQuestions'])
defineEmits(['update:question', 'submit', 'example'])
</script>

<template>
  <section class="welcome-view" aria-labelledby="welcome-title">
    <h1 id="welcome-title" data-testid="welcome-title">今天想问点什么？</h1>
    <p class="welcome-description">查校园规章，核对原文依据。</p>
    <RuleComposer :hero="true" :question="question" :disabled="composerDisabled" :busy="busy" @update:question="$emit('update:question', $event)" @submit="$emit('submit')">
      <slot />
    </RuleComposer>
    <div v-if="sampleQuestions.length" class="example-prompts" aria-label="示例问题" data-testid="example-prompts">
      <span class="example-label">试试这样问</span>
      <UiButton
        v-for="(example, index) in sampleQuestions"
        v-show="index < 2 || expanded"
        :key="example"
        variant="secondary"
        size="sm"
        class="example-prompt-chip h-auto min-h-[40px] rounded-full whitespace-normal px-3.5 py-2 text-left font-medium text-ink-secondary hover:text-accent"
        :disabled="composerDisabled"
        @click="$emit('example', example)"
      >{{ example }}</UiButton>
      <UiButton v-if="sampleQuestions.length > 2" variant="ghost" size="sm" class="more-examples"
        :aria-expanded="expanded" @click="expanded = !expanded">
        {{ expanded ? '收起' : '更多示例' }}<ChevronDown :size="14" aria-hidden="true" />
      </UiButton>
    </div>
  </section>
</template>
