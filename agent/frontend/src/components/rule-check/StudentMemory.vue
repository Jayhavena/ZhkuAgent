<script setup>
import { ref, onMounted, onUnmounted } from 'vue'
import { AlertCircle, Check, ChevronDown } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import { ruleTaskClient } from '../../api/rule-task.js'
import { levels } from '../../state/student-memory.js'
import { showToast } from '../../state/toast.js'

const draft = ref(null)
const status = ref('')
const statusTone = ref('ok')
const busy = ref(false)
const confirmingClear = ref(false)
const years = Array.from({ length: 30 }, (_, i) => String(2039 - i))
let alive = true
let statusTimer

function clearStatusTimer() {
  if (statusTimer !== undefined) clearTimeout(statusTimer)
  statusTimer = undefined
}

function setStatus(text, tone = 'ok', autoClear = false) {
  clearStatusTimer()
  status.value = text
  statusTone.value = tone
  if (autoClear) {
    statusTimer = setTimeout(() => {
      if (alive && status.value === text) status.value = ''
    }, 2200)
  }
}

async function update(action) {
  if (busy.value) return
  busy.value = true
  confirmingClear.value = false
  if (action === 'GET') setStatus('', 'ok')
  try {
    const result = await ruleTaskClient.memory(action, action === 'PUT' ? { ...draft.value } : undefined)
    if (!alive) return
    draft.value = result
    if (action === 'DELETE') {
      setStatus('记忆已清空', 'ok', true)
      showToast('记忆已清空')
    } else if (action === 'PUT') {
      setStatus('已自动保存', 'ok', true)
      showToast('已自动保存')
    } else {
      setStatus('', 'ok')
    }
  } catch (e) {
    if (alive && e.code !== 'STALE_RESPONSE') {
      // 写入失败时保留用户当前草稿，绝不把已选内容清零。
      setStatus(action === 'GET' ? '暂时无法读取记忆' : '保存未确认，请重试', 'warn', false)
    }
  } finally {
    busy.value = false
  }
}

onMounted(() => update('GET'))
onUnmounted(() => {
  alive = false
  clearStatusTimer()
})
</script>

<template>
  <section aria-labelledby="memory-heading" class="settings-group">
    <div class="settings-group-head">
      <h2 id="memory-heading" class="settings-group-title">我的记忆</h2>
      <div class="settings-group-actions">
        <p
          v-if="status"
          role="status"
          class="settings-autosave-status"
          :class="{ 'settings-autosave-status--warn': statusTone === 'warn' }"
          data-testid="memory-status"
        >
          <AlertCircle v-if="statusTone === 'warn'" :size="13" aria-hidden="true" />
          <Check v-else :size="13" aria-hidden="true" />
          <span>{{ status }}</span>
        </p>
        <UiButton v-if="draft && statusTone === 'warn' && status" size="sm" variant="secondary" :disabled="busy" @click="update('PUT')">重试保存</UiButton>
        <button v-if="draft" type="button" class="settings-muted-action" :disabled="busy" @click="confirmingClear = !confirmingClear">清空记忆</button>
      </div>
    </div>

    <template v-if="draft">
      <div class="settings-list">
        <label class="settings-row">
          <span class="settings-row-label">
            <span class="settings-row-title">入学年级</span>
            <span class="settings-row-desc block">匹配对应届别手册</span>
          </span>
          <span class="settings-row-control">
            <span class="memory-select-wrap">
              <select v-model="draft.cohort" class="memory-choice" :disabled="busy" @change="update('PUT')">
                <option :value="null">未设置</option>
                <option v-for="year in years" :key="year" :value="year">{{ year }} 级</option>
              </select>
              <ChevronDown :size="15" class="memory-select-chevron" aria-hidden="true" />
            </span>
          </span>
        </label>

        <label class="settings-row">
          <span class="settings-row-label">
            <span class="settings-row-title">培养层次</span>
            <span class="settings-row-desc block">区分本科与研究生适用条款</span>
          </span>
          <span class="settings-row-control">
            <span class="memory-select-wrap">
              <select v-model="draft.educationLevel" class="memory-choice" :disabled="busy" @change="update('PUT')">
                <option :value="null">未设置</option>
                <option v-for="(label, code) in levels" :key="code" :value="code">{{ label }}</option>
              </select>
              <ChevronDown :size="15" class="memory-select-chevron" aria-hidden="true" />
            </span>
          </span>
        </label>

        <label class="settings-row">
          <span class="settings-row-label">
            <span class="settings-row-title">回答详略</span>
            <span class="settings-row-desc block">默认是否展开原文依据</span>
          </span>
          <span class="settings-row-control">
            <span class="memory-select-wrap">
              <select v-model="draft.detail" class="memory-choice" :disabled="busy" @change="update('PUT')">
                <option value="BRIEF">简洁 · 收起依据</option>
                <option value="DETAILED">详细 · 展开依据</option>
              </select>
              <ChevronDown :size="15" class="memory-select-chevron" aria-hidden="true" />
            </span>
          </span>
        </label>

        <div v-if="confirmingClear" class="settings-confirm-bar" role="region" aria-label="确认清空记忆">
          <span>确认清空全部记忆设置吗？不影响已有查证记录。</span>
          <div class="settings-confirm-actions">
            <UiButton size="sm" variant="danger" :disabled="busy" data-testid="confirm-clear-memory" @click="update('DELETE')">确认清空</UiButton>
            <UiButton size="sm" variant="ghost" :disabled="busy" @click="confirmingClear = false">取消</UiButton>
          </div>
        </div>
      </div>

      <p class="settings-group-footnote">选择后自动保存 · 提问时可随时取消</p>
    </template>

    <div v-else-if="!busy" class="settings-list">
      <div class="settings-row">
        <span class="settings-row-label">
          <span class="settings-row-title">暂未读取到记忆资料</span>
          <span class="settings-row-desc block">网络波动或服务暂时不可用</span>
        </span>
        <span class="settings-row-control">
          <UiButton size="sm" variant="secondary" @click="update('GET')">重新读取</UiButton>
        </span>
      </div>
    </div>
  </section>
</template>
