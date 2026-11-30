<script setup>
import { computed, ref, watch } from 'vue'
const props = defineProps(['question', 'hero', 'disabled', 'busy', 'waitingForClarification', 'evidenceUnavailable', 'terminal'])
const emit = defineEmits(['update:question', 'submit'])
const questionModel = computed({ get: () => props.question, set: value => emit('update:question', value) })
const nextQuestion = ref(null)

function autoResize() {
  const input = nextQuestion.value
  if (!input) return
  input.style.height = 'auto'
  input.style.height = input.scrollHeight + 'px'
}

watch(() => props.question, autoResize, { flush: 'post' })
watch(nextQuestion, (input, _, onCleanup) => {
  if (!input) return
  autoResize()
  if (typeof ResizeObserver === 'undefined') return
  // 打开原文会改变左栏宽度；只响应宽度变化，避免输入框自身增高反复触发测量。
  let width = input.offsetWidth
  const observer = new ResizeObserver(() => {
    if (input.offsetWidth === width) return
    width = input.offsetWidth
    autoResize()
  })
  observer.observe(input)
  onCleanup(() => observer.disconnect())
}, { flush: 'post' })
</script>

<template>
  <form v-if="hero" class="composer composer--hero" @submit.prevent="$emit('submit')">
    <label class="visually-hidden" for="question-home">输入校园规则问题</label>
    <textarea id="question-home" v-model="questionModel" rows="2" maxlength="2048" required :disabled="disabled" placeholder="输入你的校园规则问题……" data-testid="question-home" @keydown.enter.exact.prevent="$emit('submit')"></textarea>
    <div class="composer-footer composer-footer--end">
      <button class="send-button" type="submit" aria-label="提交问题" data-testid="submit-question" :disabled="!question.trim() || disabled">{{ busy ? '…' : '↑' }}</button>
    </div>
  </form>
  <!-- 对话态输入栏与提示留在报告滚动区之外，长内容仍能在输入栏内继续滚动。 -->
  <div v-else class="composer-bottom">
    <form class="composer composer--bottom" @submit.prevent="$emit('submit')">
      <label class="visually-hidden" for="question-next">提出新的校园规则问题</label>
      <textarea id="question-next" ref="nextQuestion" v-model="questionModel" rows="1" maxlength="2048" :disabled="disabled" :placeholder="evidenceUnavailable ? '旧结果已暂停展示，请重新查证或点击顶栏「新提问」…' : waitingForClarification ? '当前任务待补充，请点击顶栏「新提问」重新开始…' : '提出新的校园规则问题…'" data-testid="question-next" @keydown.enter.exact.prevent="$emit('submit')"></textarea>
      <div class="composer-footer">
        <button class="send-button" type="submit" aria-label="提交新问题" data-testid="submit-next" :disabled="!question.trim() || disabled">↑</button>
      </div>
    </form>
    <p v-if="evidenceUnavailable" class="composer-note">旧结果已暂停展示，请点击上方按钮重新查证或点击顶栏「新提问」。</p>
    <p v-else-if="waitingForClarification" class="composer-note">当前任务待补充，可点击顶栏「新提问」重新查证。</p>
    <p v-else-if="terminal" class="composer-note">新问题将独立查证，不会自动沿用上一题条件。</p>
    <p v-else class="composer-note">依据不足时会明确说明</p>
  </div>
</template>
