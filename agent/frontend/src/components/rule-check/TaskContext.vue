<script setup>
import { ChevronDown } from '@lucide/vue'
import { matchedSkillLabel, skillCheckLabel } from '../../state/student-memory.js'
defineProps(['context', 'skills'])
</script>

<template>
  <details class="check-details">
    <summary>查证详情<ChevronDown :size="14" aria-hidden="true" /></summary>
    <span class="text-xs text-ink-secondary [overflow-wrap:anywhere]" data-testid="task-context"
      :title="context.skill ? context.skill + ' ' + context.version : undefined">
      {{ context.parentTaskId ? '追问' : '独立查证' }} ·
      {{ context.skill ? '匹配技能 ' + matchedSkillLabel(context, skills) : '未匹配技能' }}
    </span>
    <ul v-if="context.checks?.length" class="flex basis-full flex-wrap gap-x-4 gap-y-1 list-none text-xs text-ink-secondary"
      aria-label="本轮补查" data-testid="task-checks">
      <li v-for="check in context.checks" :key="check.sourceClause ? `${check.tool}:${check.sourceClause}:${check.targetClause}` : check.tool">{{ skillCheckLabel(check) }}</li>
    </ul>
  </details>
</template>
