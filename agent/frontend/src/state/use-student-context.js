import { computed, ref, watch } from 'vue'
import { levels, taskOptions } from './student-memory.js'

export function useStudentContext(api, owner, state) {
  const memory = ref(null)
  const skills = ref([])
  const choices = ref({ cohort: true, educationLevel: true })
  const skill = ref('auto')
  const followUp = ref(false)
  const taskContext = ref(null)
  const saving = ref(false)
  const saved = ref(false)
  const saveMessage = ref('')
  let contextGeneration = 0

  watch(owner, (userId, _, onCleanup) => {
    let current = true
    onCleanup(() => { current = false })
    memory.value = null
    skills.value = []
    if (!userId) return
    // 附加服务可独立降级。未读到账号资料时不推断默认值，也不开放保存入口。
    api.memory().then(value => { if (current) memory.value = value }).catch(() => {})
    api.skills().then(value => { if (current) skills.value = value }).catch(() => {})
  }, { immediate: true, flush: 'sync' })

  function resetOptions() {
    choices.value = { cohort: true, educationLevel: true }
    skill.value = 'auto'
    followUp.value = false
  }

  const publishedTask = computed(() => {
    const snapshot = state.snapshot
    return snapshot?.terminated && snapshot.execution.mode === 'ONLINE' && !state.evidenceUnavailable
      && state.ticket?.taskId === snapshot.taskId ? snapshot.taskId : null
  })
  watch([owner, publishedTask], ([userId, taskId], _, onCleanup) => {
    resetOptions()
    saving.value = false
    saved.value = false
    saveMessage.value = ''
    if (!userId || !taskId) return
    // 历史恢复与实时查证都以当前会话取回的快照为准，切题后旧上下文立即失效。
    const generation = contextGeneration
    onCleanup(() => {
      contextGeneration++
      taskContext.value = null
    })
    api.context(taskId).then(value => {
      if (generation === contextGeneration) taskContext.value = value
    }).catch(() => {})
  }, { immediate: true, flush: 'sync' })

  const canFollowUp = computed(() => !!taskContext.value && state.snapshot?.taskStatus === 'RESOLVED')
  function optionsForQuestion() {
    const parent = canFollowUp.value && followUp.value ? publishedTask.value : null
    return taskOptions(memory.value, choices.value, skills.value.length ? skill.value : 'off', parent)
  }

  const changes = computed(() => {
    if (saved.value || !memory.value || !taskContext.value) return {}
    return Object.fromEntries(Object.entries(taskContext.value.suggestions)
      .filter(([field, value]) => memory.value[field] !== value))
  })
  const suggestion = computed(() => {
    const { cohort, educationLevel } = changes.value
    return [cohort && cohort + ' 级', levels[educationLevel]].filter(Boolean).join('、')
  })
  async function saveSuggestion() {
    if (saving.value || !suggestion.value) return
    const generation = contextGeneration
    const patch = changes.value
    saving.value = true
    saveMessage.value = ''
    try {
      // PUT 会替换整份记忆。先读最新值，只合并刚才展示过的变更，避免覆盖别处修改的回答详略。
      const latest = await api.memory()
      if (generation !== contextGeneration) return
      const conflict = Object.keys(patch).some(key => latest[key] !== memory.value[key] && latest[key] !== patch[key])
      if (conflict) {
        memory.value = latest
        saveMessage.value = '账户资料已变化，请重新确认。'
        return
      }
      const update = { ...latest, ...patch }
      const result = await api.memory('PUT', update, latest)
      if (generation !== contextGeneration) return
      memory.value = result
      if (Object.keys(update).some(key => result[key] !== update[key])) {
        saveMessage.value = '返回的账户资料与提交内容不同，请在账号页核对。'
        return
      }
      saved.value = true
      saveMessage.value = '已保存到账户，下次提问时可取消使用。'
    } catch (error) {
      if (generation === contextGeneration && error.code !== 'STALE_RESPONSE') {
        saveMessage.value = error.code === 'MEMORY_CONFLICT'
          ? '账户资料已变化，未保存，请重新确认。'
          : '保存结果未确认，请在账号页核对。'
      }
    } finally {
      if (generation === contextGeneration) saving.value = false
    }
  }
  return {
    memory, skills, choices, skill, taskContext, canFollowUp, followUp, optionsForQuestion, resetOptions,
    suggestion, saving, saveMessage, saveSuggestion
  }
}
