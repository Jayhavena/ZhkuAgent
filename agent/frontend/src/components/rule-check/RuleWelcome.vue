<script setup>
import RuleComposer from './RuleComposer.vue'
defineProps(['question', 'composerDisabled', 'busy', 'sampleQuestions'])
defineEmits(['update:question', 'submit', 'example'])
</script>

<template>
  <section class="welcome-view" aria-labelledby="welcome-title">
    <h1 id="welcome-title" data-testid="welcome-title">校园规则，直接问。</h1>
    <p class="welcome-description">查选课、学分与毕业规定，每条结论附《学生手册》依据。</p>
    <RuleComposer :hero="true" :question="question" :disabled="composerDisabled" :busy="busy" @update:question="$emit('update:question', $event)" @submit="$emit('submit')" />
    <div v-if="sampleQuestions.length" class="example-prompts" aria-label="示例问题" data-testid="example-prompts">
      <span class="example-label">试试这样问</span>
      <button v-for="example in sampleQuestions" :key="example" type="button" :disabled="composerDisabled" @click="$emit('example', example)">{{ example }}</button>
    </div>
  </section>
</template>
