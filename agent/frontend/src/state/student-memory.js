export const levels = Object.freeze({ UNDERGRADUATE: '全日制本科', UPGRADE: '专升本', GRADUATE: '研究生' })

const cohort = value => typeof value === 'string' && /^20[1-3]\d$/.test(value)
const educationLevel = value => typeof value === 'string' && Object.hasOwn(levels, value)

export function validMemory(m) {
  return m != null && Object.keys(m).length === 3 && (m.cohort === null || cohort(m.cohort))
    && (m.educationLevel === null || educationLevel(m.educationLevel))
    && ['BRIEF', 'DETAILED'].includes(m.detail)
}

export function validSuggestions(data) {
  return data !== null && typeof data === 'object' && !Array.isArray(data)
    && Object.entries(data).every(([key, value]) =>
      key === 'cohort' ? cohort(value) : key === 'educationLevel' && educationLevel(value))
}

export function validSkill(name, version) {
  return typeof name === 'string' && name.length <= 64 && /^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(name)
    && name !== 'auto' && name !== 'off'
    && typeof version === 'string' && /^[A-Za-z0-9][A-Za-z0-9._+-]{0,31}$/.test(version)
}

export function matchedSkillLabel(context, skills) {
  // 恢复旧任务时，同名的新版本可能已改变用途，不能借用它的说明。
  const match = skills.find(item => item.name === context.skill && item.version === context.version)
  return match && Array.from(match.description).length <= 16 && /\p{Script=Han}/u.test(match.description)
    ? match.description : context.skill
}

const checkTopics = {
  'retake-rules': '补考与重修规定',
  'graduation-credits': '毕业学分要求',
  'elective-credits': '公选课学分要求'
}
// 补查只描述候选条文的变化，回答实际引用的依据仍由已发布的证据关系决定。
const checkMessages = {
  ADDED: topic => `补查了${topic}，找到新的候选条文。`,
  NO_NEW_EVIDENCE: topic => `补查了${topic}，未新增候选条文。`,
  UNAVAILABLE: topic => `暂时无法补查${topic}。`,
  CONFLICT: topic => `补查了${topic}，条文版本有冲突。`
}

export function validSkillChecks(checks) {
  return Array.isArray(checks) && checks.length <= 2
    && checks.every(item => item !== null && typeof item === 'object' && !Array.isArray(item)
      && Object.keys(item).length === 2
      && typeof item.tool === 'string' && Object.hasOwn(checkTopics, item.tool)
      && typeof item.status === 'string' && Object.hasOwn(checkMessages, item.status))
    && new Set(checks.map(item => item.tool)).size === checks.length
}

export function skillCheckLabel({ tool, status }) {
  return checkMessages[status](checkTopics[tool])
}

export function taskOptions(memory, choices, skill, parentTaskId) {
  const options = {}
  if (memory?.cohort && choices.cohort) options.cohort = memory.cohort
  if (memory?.educationLevel && choices.educationLevel) options.educationLevel = memory.educationLevel
  if (skill && skill !== 'off') options.skill = skill
  if (parentTaskId) options.parentTaskId = parentTaskId
  return options
}
