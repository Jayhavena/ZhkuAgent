<script setup>
import RuleComposer from './RuleComposer.vue'
import UiButton from '../ui/UiButton.vue'
defineProps(['question', 'composerDisabled', 'busy', 'sampleQuestions'])
defineEmits(['update:question', 'submit', 'example'])
</script>

<template>
  <section class="welcome-view" aria-labelledby="welcome-title">
    <h1 id="welcome-title" data-testid="welcome-title">校园规则，直接问。</h1>
    <p class="welcome-description">查选课、学分与毕业规定，每条结论附《学生手册》依据。</p>
    <RuleComposer :hero="true" :question="question" :disabled="composerDisabled" :busy="busy" @update:question="$emit('update:question', $event)" @submit="$emit('submit')" />
    <slot />
    <div v-if="sampleQuestions.length" class="example-prompts" aria-label="示例问题" data-testid="example-prompts">
      <span class="example-label">试试这样问</span>
      <UiButton
        v-for="example in sampleQuestions"
        :key="example"
        variant="secondary"
        size="sm"
        class="example-prompt-chip h-auto min-h-[40px] rounded-full whitespace-normal px-3.5 py-2 text-left font-medium text-ink-secondary hover:text-accent"
        :disabled="composerDisabled"
        @click="$emit('example', example)"
      >{{ example }}</UiButton>
    </div>
  </section>
</template>
