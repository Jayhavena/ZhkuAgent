<script setup>
import { computed } from 'vue'
import { SlidersHorizontal } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import UiPopover from '../ui/UiPopover.vue'
import { levels } from '../../state/student-memory.js'
const props = defineProps(['memory', 'skills', 'disabled', 'canFollowUp'])
const choices = defineModel('choices')
const skill = defineModel('skill')
const followUp = defineModel('followUp')
const selected = computed(() => props.skills.find(item => item.name === skill.value))
const summary = computed(() => [
  props.memory?.cohort && choices.value.cohort && props.memory.cohort + ' 级',
  props.memory?.educationLevel && choices.value.educationLevel && levels[props.memory.educationLevel],
  selected.value?.description || (skill.value === 'off' && '技能关闭')
].filter(Boolean).join(' · '))
</script>

<template>
  <div v-if="canFollowUp || memory?.cohort || memory?.educationLevel || skills.length"
    class="chat-options" role="group" aria-label="本次查证选项">
    <UiPopover v-if="memory?.cohort || memory?.educationLevel || skills.length" align="start"
      class="chat-settings" aria-label="提问设置" width="280px">
      <template #trigger>
        <UiButton variant="ghost" class="chat-settings-trigger" :title="summary || '提问设置'"
          :aria-label="summary ? '提问设置，' + summary : '提问设置'" :disabled="disabled">
          <SlidersHorizontal :size="18" aria-hidden="true" />
          <span v-if="summary">{{ summary }}</span>
        </UiButton>
      </template>
      <strong>本次提问</strong>
      <label v-if="memory?.cohort">
        <input v-model="choices.cohort" type="checkbox" :disabled="disabled" />使用 {{ memory.cohort }} 级
      </label>
      <label v-if="memory?.educationLevel">
        <input v-model="choices.educationLevel" type="checkbox" :disabled="disabled" />使用{{ levels[memory.educationLevel] }}
      </label>
      <label v-if="skills.length">技能
        <select aria-label="技能" v-model="skill" :disabled="disabled">
          <option value="auto">自动匹配</option>
          <option v-for="item in skills" :key="item.name" :value="item.name">{{ item.description }}</option>
          <option value="off">关闭</option>
        </select>
      </label>
      <p v-if="selected && selected.description.length > 10">{{ selected.description }}</p>
    </UiPopover>
    <label v-if="canFollowUp" class="chat-follow" title="开启后沿用上题可识别的主题和明确条件，不沿用证据">
      <input v-model="followUp" type="checkbox" role="switch" :disabled="disabled" data-testid="follow-up" aria-describedby="follow-up-note" />追问上题
    </label>
  </div>
</template>
