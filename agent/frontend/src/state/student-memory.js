export const levels = Object.freeze({ UNDERGRADUATE: '全日制本科', UPGRADE: '专升本', GRADUATE: '研究生' })

export function validMemory(m) {
  return m != null && (m.cohort === null || typeof m.cohort === 'string' && /^20[1-3]\d$/.test(m.cohort))
    && (m.educationLevel === null || Object.hasOwn(levels, m.educationLevel))
    && ['BRIEF', 'DETAILED'].includes(m.detail)
}

export function taskOptions(memory, choices, skill) {
  const options = {}
  if (memory?.cohort && choices.cohort) options.cohort = memory.cohort
  if (memory?.educationLevel && choices.educationLevel) options.educationLevel = memory.educationLevel
  if (skill && skill !== 'off') options.skill = skill
  return options
}
