<script setup>
import { computed } from 'vue'
import { Check, ChevronDown, SlidersHorizontal } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import UiPopover from '../ui/UiPopover.vue'
import { levels } from '../../state/student-memory.js'

const props = defineProps(['memory', 'skills', 'disabled', 'canFollowUp'])
const choices = defineModel('choices')
const skill = defineModel('skill')
const followUp = defineModel('followUp')

const selected = computed(() => (props.skills || []).find(item => item.name === skill.value))
const skillLabel = computed(() => selected.value?.description || (skill.value === 'off' ? '技能关闭' : '技能'))
</script>

<template>
  <div v-if="canFollowUp || memory?.cohort || memory?.educationLevel || skills.length"
    class="chat-options" role="group" aria-label="本次查证选项">
    <!-- 将已保存的年级与培养层次显性化为可一键切换的轻胶囊，避免塞进单按钮被截断。 -->
    <button
      v-if="memory?.cohort"
      type="button"
      class="option-chip"
      :class="{ 'option-chip--active': choices.cohort }"
      :aria-pressed="choices.cohort"
      :disabled="disabled"
      data-testid="chip-cohort"
      @click="choices.cohort = !choices.cohort"
    >
      <Check v-if="choices.cohort" :size="12" aria-hidden="true" />
      <span>{{ memory.cohort }} 级</span>
    </button>
    <button
      v-if="memory?.educationLevel"
      type="button"
      class="option-chip"
      :class="{ 'option-chip--active': choices.educationLevel }"
      :aria-pressed="choices.educationLevel"
      :disabled="disabled"
      data-testid="chip-level"
      @click="choices.educationLevel = !choices.educationLevel"
    >
      <Check v-if="choices.educationLevel" :size="12" aria-hidden="true" />
      <span>{{ levels[memory.educationLevel] }}</span>
    </button>
    <UiPopover v-if="skills.length" align="start"
      class="chat-settings" aria-label="提问设置" width="280px">
      <template #trigger>
        <UiButton variant="ghost" class="chat-settings-trigger" :title="skillLabel"
          :aria-label="'技能设置，' + skillLabel" :disabled="disabled">
          <SlidersHorizontal :size="15" aria-hidden="true" />
          <span>{{ skillLabel }}</span>
        </UiButton>
      </template>
      <strong>本次提问技能</strong>
      <label>技能
        <span class="skill-select-wrap">
          <select aria-label="技能" v-model="skill" :disabled="disabled">
            <option value="auto">自动匹配</option>
            <option v-for="item in skills" :key="item.name" :value="item.name">{{ item.description }}</option>
            <option value="off">关闭</option>
          </select>
          <ChevronDown :size="14" class="skill-select-chevron" aria-hidden="true" />
        </span>
      </label>
      <p v-if="selected && selected.description.length > 10">{{ selected.description }}</p>
    </UiPopover>
    <label v-if="canFollowUp" class="chat-follow" title="开启后沿用上题可识别的主题和明确条件，不沿用证据">
      <input v-model="followUp" type="checkbox" role="switch" :disabled="disabled" data-testid="follow-up" aria-describedby="follow-up-note" />追问上题
    </label>
  </div>
</template>
