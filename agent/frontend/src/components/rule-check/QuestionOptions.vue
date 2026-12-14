<script setup>
import { computed } from 'vue'
import { Info } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import UiPopover from '../ui/UiPopover.vue'
import { levels } from '../../state/student-memory.js'
const props = defineProps(['memory', 'skills', 'disabled', 'canFollowUp'])
const choices = defineModel('choices')
const skill = defineModel('skill')
const followUp = defineModel('followUp')
const selected = computed(() => props.skills.find(item => item.name === skill.value))
</script>

<template>
  <div v-if="canFollowUp || memory?.cohort || memory?.educationLevel || skills.length" class="flex flex-wrap gap-2 items-center justify-center my-3 text-[13px] text-ink-secondary" role="group" aria-label="本次查证选项">
    <span v-if="memory?.cohort || memory?.educationLevel">本题默认</span>
    <label v-if="memory?.cohort" class="option-chip flex items-center gap-1 cursor-pointer">
      <input v-model="choices.cohort" type="checkbox" :disabled="disabled" />{{ memory.cohort }} 级
    </label>
    <label v-if="memory?.educationLevel" class="option-chip flex items-center gap-1 cursor-pointer">
      <input v-model="choices.educationLevel" type="checkbox" :disabled="disabled" />{{ levels[memory.educationLevel] }}
    </label>
    <div v-if="skills.length" class="flex items-center gap-1 min-w-0">
      <label class="flex gap-1 items-center min-w-0 whitespace-nowrap">技能
        <select aria-label="技能" v-model="skill" :disabled="disabled" class="min-w-0 max-w-[12rem] truncate rounded-full h-[34px] px-2 py-1 bg-surface border border-solid border-default text-accent">
          <option value="auto">自动匹配</option>
          <option v-for="item in skills" :key="item.name" :value="item.name">{{ item.description }}</option>
          <option value="off">关闭</option>
        </select>
      </label>
      <UiPopover v-if="selected && selected.description.length > 10" align="center" aria-label="技能说明">
        <template #trigger>
          <UiButton variant="ghost" size="icon-sm" aria-label="查看完整技能说明">
            <Info :size="16" aria-hidden="true" />
          </UiButton>
        </template>
        <p class="[overflow-wrap:anywhere]">{{ selected.description }}</p>
      </UiPopover>
    </div>
    <label v-if="canFollowUp" class="option-chip flex items-center gap-1 cursor-pointer">
      <input v-model="followUp" type="checkbox" :disabled="disabled" data-testid="follow-up" aria-describedby="follow-up-note" />接着上一题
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
@media (max-width: 520px) {
  .option-chip, select, button { min-height: 40px; }
  select { max-width: 10rem; }
}
</style>
