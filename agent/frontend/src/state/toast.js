import { reactive } from 'vue'

// 纯内存轻量提示状态：不触碰 Web Storage，同屏上限 1 条防堆叠，悬停时暂停自动关闭。
const state = reactive({
  current: null,
})

let seq = 0
let timer = null
let remaining = 0
let startedAt = 0

function clearTimer() {
  if (timer !== null) {
    clearTimeout(timer)
    timer = null
  }
}

export function dismissToast(id) {
  if (id !== undefined && state.current?.id !== id) return
  clearTimer()
  state.current = null
}

export function pauseToast() {
  if (!state.current || timer === null) return
  remaining = Math.max(400, remaining - (Date.now() - startedAt))
  clearTimer()
}

export function resumeToast() {
  if (!state.current || timer !== null || remaining <= 0) return
  const id = state.current.id
  startedAt = Date.now()
  timer = setTimeout(() => dismissToast(id), remaining)
}

export function showToast(message, { tone = 'ok', duration = 2600 } = {}) {
  if (!message) return
  clearTimer()
  const id = ++seq
  state.current = { id, message, tone }
  remaining = duration
  startedAt = Date.now()
  timer = setTimeout(() => dismissToast(id), duration)
}

export function useToast() {
  return { state, showToast, dismissToast, pauseToast, resumeToast }
}
