<script setup>
import { ref, onMounted, onUnmounted } from 'vue'
import UiButton from '../ui/UiButton.vue'
import { ruleTaskClient } from '../../api/rule-task.js'
import { levels } from '../../state/student-memory.js'

const draft = ref(null)
const status = ref('')
const busy = ref(false)
const years = Array.from({ length: 30 }, (_, i) => String(2039 - i))
let alive = true
async function update(action) {
  if (busy.value) return
  busy.value = true
  status.value = ''
  try {
    const result = await ruleTaskClient.memory(action, action === 'PUT' ? { ...draft.value } : undefined)
    if (!alive) return
    draft.value = result
    status.value = action === 'DELETE' ? '记忆已清空。' : action === 'PUT' ? '账号记忆已保存。' : ''
  } catch (e) {
    if (alive && e.code !== 'STALE_RESPONSE') {
      status.value = action === 'GET' ? '暂时无法读取记忆。' : '操作未确认，请重新读取记忆。'
      draft.value = null
    }
  } finally { busy.value = false }
}
onMounted(() => update('GET'))
onUnmounted(() => { alive = false })
</script>

<template>
  <section aria-labelledby="memory-heading" class="my-5">
    <h2 id="memory-heading">我的记忆</h2>
    <p class="field-hint">仅保存你选择的资料。提问时可取消，清空后不影响已有任务。</p>
    <div v-if="draft" class="grid gap-3 mt-3">
      <label class="flex items-center justify-between">入学年级
        <select v-model="draft.cohort" class="memory-choice" :disabled="busy">
          <option :value="null">未设置</option>
          <option v-for="year in years" :key="year" :value="year">{{ year }} 级</option>
        </select>
      </label>
      <label class="flex items-center justify-between">培养层次
        <select v-model="draft.educationLevel" class="memory-choice" :disabled="busy">
          <option :value="null">未设置</option>
          <option v-for="(label, code) in levels" :key="code" :value="code">{{ label }}</option>
        </select>
      </label>
      <label class="flex items-center justify-between">回答详略
        <select v-model="draft.detail" class="memory-choice" :disabled="busy">
          <option value="BRIEF">简洁 · 收起依据</option>
          <option value="DETAILED">详细 · 展开依据</option>
        </select>
      </label>
      <div class="flex gap-2">
        <UiButton size="sm" :disabled="busy" @click="update('PUT')">保存记忆</UiButton>
        <UiButton size="sm" variant="ghost" :disabled="busy" @click="update('DELETE')">清空记忆</UiButton>
      </div>
    </div>
    <UiButton v-else-if="!busy" size="sm" variant="secondary" @click="update('GET')">重新读取</UiButton>
    <p role="status" class="field-hint">{{ status }}</p>
  </section>
</template>

<style scoped>
.memory-choice {
  min-width: 10rem;
  padding: .5rem;
  border: 1px solid var(--za-border-strong);
  border-radius: 8px;
  color: var(--za-ink-primary);
  background: var(--za-bg-surface);
}
</style>
