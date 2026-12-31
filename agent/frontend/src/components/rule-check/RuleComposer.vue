<script setup>
import { computed, ref, watch } from 'vue'
import { ArrowUp, Loader2, Square } from '@lucide/vue'
import UiButton from '../ui/UiButton.vue'
import UiTextarea from '../ui/UiTextarea.vue'

const props = defineProps([
  'question', 'hero', 'disabled', 'busy', 'canStop', 'cancelRequested',
  'waitingForClarification', 'evidenceUnavailable', 'terminal', 'followUp'
])
const emit = defineEmits(['update:question', 'submit', 'cancel'])
const questionModel = computed({ get: () => props.question, set: value => emit('update:question', value) })
const nextQuestion = ref(null)

function autoResize() {
  // UiTextarea 通过 expose({ element }) 暴露底层原生 textarea，高度测量必须作用于真实 DOM 节点。
  const input = nextQuestion.value?.element
  if (!input) return
  input.style.height = 'auto'
  input.style.height = input.scrollHeight + 'px'
}

let composing = false
let compositionEndedAt = 0

function onCompositionStart() {
  composing = true
}

function onCompositionEnd() {
  composing = false
  compositionEndedAt = Date.now()
}

function submitOnEnter(event) {
  // 防御 macOS Safari 在 compositionend 后同帧触发 keydown Enter 误发未完成中文。
  if (event.isComposing || event.keyCode === 229 || composing || Date.now() - compositionEndedAt < 80) return
  // 手机触屏软键盘的回车保留换行，避免单手输入长问题时误发。
  if (typeof window !== 'undefined' && window.matchMedia?.('(pointer: coarse)').matches) return
  event.preventDefault()
  emit('submit')
}

watch(() => props.question, autoResize, { flush: 'post' })
watch(() => nextQuestion.value?.element, (input, _, onCleanup) => {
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
    <UiTextarea
      id="question-home"
      ref="nextQuestion"
      v-model="questionModel"
      rows="1"
      maxlength="2048"
      required
      :disabled="disabled"
      placeholder="输入你的问题"
      data-testid="question-home"
      class="composer-input"
      @compositionstart="onCompositionStart"
      @compositionend="onCompositionEnd"
      @keydown.enter.exact="submitOnEnter"
    />
    <div class="composer-footer composer-footer--end">
      <slot />
      <UiButton
        class="send-button"
        type="submit"
        variant="primary"
        size="icon"
        aria-label="提交问题" :aria-busy="!!busy"
        data-testid="submit-question"
        :disabled="!question.trim() || disabled"
      >
        <Loader2 v-if="busy" :size="16" class="composer-spinner" aria-hidden="true" />
        <ArrowUp v-else :size="16" :stroke-width="2.2" aria-hidden="true" />
      </UiButton>
    </div>
  </form>
  <!-- 对话态统一采用上写字、下工具栏两层结构，保持首页与手机端一致的操作肌肉记忆。 -->
  <div v-else class="composer-bottom">
    <form class="composer composer--bottom" @submit.prevent="$emit('submit')">
      <label class="visually-hidden" for="question-next">{{ followUp ? '输入追问' : '提出新的校园规则问题' }}</label>
      <UiTextarea
        id="question-next"
        ref="nextQuestion"
        v-model="questionModel"
        rows="1"
        maxlength="2048"
        :disabled="disabled"
        :placeholder="evidenceUnavailable ? '可重新查证或输入新问题…' : waitingForClarification ? '请先补充条件…' : followUp ? '继续追问…' : '输入新问题…'"
        data-testid="question-next"
        class="composer-input"
        @compositionstart="onCompositionStart"
        @compositionend="onCompositionEnd"
        @keydown.enter.exact="submitOnEnter"
      />
      <div class="composer-footer">
        <slot v-if="!disabled" />
        <UiButton
          v-if="canStop"
          class="send-button send-button--stop"
          type="button"
          variant="primary"
          size="icon"
          aria-label="停止本次查证"
          title="停止本次查证"
          data-testid="composer-stop"
          :disabled="busy || cancelRequested"
          @click="$emit('cancel')"
        >
          <Loader2 v-if="cancelRequested" :size="15" class="composer-spinner" aria-hidden="true" />
          <Square v-else :size="13" aria-hidden="true" />
        </UiButton>
        <UiButton
          v-else
          class="send-button"
          type="submit"
          variant="primary"
          size="icon"
          aria-label="提交新问题" :aria-busy="!!busy" :aria-describedby="followUp ? 'follow-up-note' : undefined"
          data-testid="submit-next"
          :disabled="!question.trim() || disabled"
        >
          <Loader2 v-if="busy" :size="16" class="composer-spinner" aria-hidden="true" />
          <ArrowUp v-else :size="16" :stroke-width="2.2" aria-hidden="true" />
        </UiButton>
      </div>
    </form>
    <p v-if="evidenceUnavailable" class="composer-note">旧结果已暂停展示，请重新查证。</p>
    <p v-else-if="waitingForClarification" class="composer-note">当前任务待补充，也可点「新提问」重新开始。</p>
    <p v-else-if="terminal" id="follow-up-note" :class="followUp ? 'composer-note' : 'visually-hidden'" aria-live="polite">
      {{ followUp ? '只沿用上题可识别的主题和明确条件，以本题为准，不沿用证据。' : '新问题将独立查证，不会自动沿用上一题条件。' }}
    </p>
  </div>
</template>
