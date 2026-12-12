<script setup>
import { levels } from '../../state/student-memory.js'
defineProps(['memory', 'skills', 'disabled'])
const choices = defineModel('choices')
const skill = defineModel('skill')
</script>

<template>
  <div v-if="memory?.cohort || memory?.educationLevel || skills.length" class="flex flex-wrap gap-2 items-center justify-center my-3 text-[13px] text-ink-secondary" role="group" aria-label="本次查证选项">
    <span v-if="memory?.cohort || memory?.educationLevel">本题默认</span>
    <label v-if="memory?.cohort" class="option-chip flex items-center gap-1 cursor-pointer">
      <input v-model="choices.cohort" type="checkbox" :disabled="disabled" />{{ memory.cohort }} 级
    </label>
    <label v-if="memory?.educationLevel" class="option-chip flex items-center gap-1 cursor-pointer">
      <input v-model="choices.educationLevel" type="checkbox" :disabled="disabled" />{{ levels[memory.educationLevel] }}
    </label>
    <label v-if="skills.length" class="flex gap-1 items-center">技能
      <select aria-label="技能" v-model="skill" :disabled="disabled" class="rounded-full h-[34px] px-2 py-1 bg-surface border border-solid border-default text-accent">
        <option value="auto">自动匹配</option>
        <option v-for="item in skills" :key="item.name" :value="item.name">{{ item.description }}</option>
        <option value="off">关闭</option>
      </select>
    </label>
  </div>
</template>

<style scoped>
.option-chip {
  min-height: 32px;
  border: 1px solid var(--za-border-strong);
  border-radius: 20px;
  padding: 0 10px;
}
.option-chip:has(input:checked) {
  background: var(--za-accent-soft);
  color: var(--za-accent);
  border-color: var(--za-border-hairline);
}
.option-chip input {
  margin: 0;
  accent-color: var(--za-accent);
}
</style>
