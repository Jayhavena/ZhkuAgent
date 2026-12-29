<script setup>
import { ref } from 'vue'
import { ChevronDown } from '@lucide/vue'
const expanded = ref(false)
import RuleComposer from './RuleComposer.vue'
import UiButton from '../ui/UiButton.vue'
import UiNotice from '../ui/UiNotice.vue'
defineProps(['question', 'composerDisabled', 'busy', 'sampleQuestions', 'pendingExample'])
defineEmits(['update:question', 'submit', 'example', 'confirmExample', 'cancelExample'])
</script>

<template>
  <section class="welcome-view" aria-labelledby="welcome-title">
    <h1 id="welcome-title" data-testid="welcome-title">想查哪条校园规章？</h1>
    <p class="welcome-description">直接提问，结论附原文出处。</p>
    <RuleComposer :hero="true" :question="question" :disabled="composerDisabled" :busy="busy" @update:question="$emit('update:question', $event)" @submit="$emit('submit')">
      <slot />
    </RuleComposer>
    <UiNotice v-if="pendingExample" variant="info" role="status" class="example-confirm" data-testid="example-confirm">
      <span>当前输入框已有内容，要替换为该示例吗？</span>
      <template #action>
        <span class="example-confirm-actions">
          <UiButton variant="secondary" size="sm" data-testid="confirm-example" @click="$emit('confirmExample')">替换</UiButton>
          <UiButton variant="ghost" size="sm" data-testid="cancel-example" @click="$emit('cancelExample')">保留原内容</UiButton>
        </span>
      </template>
    </UiNotice>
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
