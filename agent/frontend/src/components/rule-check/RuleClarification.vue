<script setup>
import { computed } from 'vue'
import { Check, RotateCcw } from '@lucide/vue'
import { ruleCheckConditionLabel } from '../../state/rule-check-labels.js'
import UiButton from '../ui/UiButton.vue'

const props = defineProps(['choice', 'nextCondition', 'busy', 'pending'])
const emit = defineEmits(['update:choice', 'clarify', 'newQuestion'])
const choiceModel = computed({ get: () => props.choice, set: value => emit('update:choice', value) })
</script>

<template>
  <form class="clarification-form" data-testid="clarification-form" @submit.prevent="$emit('clarify', choice)">
    <h3 data-testid="clarification-question">{{ nextCondition.question }}</h3>
    <p class="clarification-hint">请选择你能确认的情况；不确定时不要猜。</p>
    <div class="clarification-options">
      <!-- 保留原生 radio 控件以维持表单语义与方向键导航，仅视觉隐藏原生圆点改用自绘深林绿选中环。 -->
      <label v-for="value in nextCondition.allowedValues" :key="value" class="clarification-option">
        <input
          v-model="choiceModel"
          class="clarification-radio-input"
          type="radio"
          name="rule-condition"
          :value="value"
          data-testid="clarification-option"
          :disabled="busy || !!pending"
        />
        <span class="clarification-radio-ring" aria-hidden="true"></span>
        <span>{{ ruleCheckConditionLabel(nextCondition.conditionId, value) }}</span>
      </label>
    </div>
    <div class="clarification-actions">
      <UiButton
        type="submit"
        variant="primary"
        size="md"
        data-testid="submit-clarification"
        :disabled="!choice || busy || !!pending"
      ><Check :size="16" aria-hidden="true" />确认并继续</UiButton>
      <UiButton
        variant="ghost"
        size="sm"
        class="change-question-button"
        :disabled="busy || !!pending"
        @click="$emit('newQuestion')"
      ><RotateCcw :size="15" aria-hidden="true" />改问其他问题</UiButton>
    </div>
  </form>
</template>
