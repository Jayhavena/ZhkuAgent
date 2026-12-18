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
const crossRefMessages = {
  ADDED: (sourceClause, targetClause) => `跟查了关联条款（${sourceClause} → ${targetClause}），找到新的候选条文。`,
  NO_NEW_EVIDENCE: (sourceClause, targetClause) => `跟查了关联条款（${sourceClause} → ${targetClause}），未新增候选条文。`,
  UNAVAILABLE: (sourceClause, targetClause) => `暂时无法跟查关联条款（${sourceClause} → ${targetClause}）。`,
  CONFLICT: (sourceClause, targetClause) => `跟查了关联条款（${sourceClause} → ${targetClause}），条文版本有冲突。`,
  REF_CROSS_VERSION: (sourceClause, targetClause) => `未跟查关联条款（${sourceClause} → ${targetClause}），对应版本不一致。`,
  UNRESOLVED_EXTERNAL: (sourceClause, targetClause) => `未检索库外引用（${sourceClause} → ${targetClause}），当前已审核库未收录。`,
  AMBIGUOUS: (sourceClause, targetClause) => `未跟查关联引用（${sourceClause} → ${targetClause}），目标条款不唯一。`
}
const CROSS_REF_TOOL = 'cross-ref-follow'
const SOURCE_CLAUSE_RE = /^(?:第[一二三四五六七八九十百零〇\d]{1,8}条|正文片段)$/
const TARGET_CLAUSE_RE = /^第[一二三四五六七八九十百零〇\d]{1,8}条$/
const DIAGNOSTIC_TARGET_RE = /^(?:第[一二三四五六七八九十百零〇\d]{1,8}[章节条]|第[\d、,，]{1,16}条|《[\u4e00-\u9fffA-Za-z0-9（）()、，·—-]{2,48}》)$/

export function validSkillChecks(checks) {
  if (!Array.isArray(checks) || checks.length > 4) return false
  const seenSkillTools = new Set()
  const seenCrossRefs = new Set()
  let crossRefCount = 0
  let executedFollowCount = 0
  for (const item of checks) {
    if (item === null || typeof item !== 'object' || Array.isArray(item)) return false
    if (item.tool === CROSS_REF_TOOL) {
      if (Object.keys(item).length !== 4) return false
      if (typeof item.status !== 'string' || !Object.hasOwn(crossRefMessages, item.status)) return false
      if (typeof item.sourceClause !== 'string' || !SOURCE_CLAUSE_RE.test(item.sourceClause)) return false
      const diagnostic = !Object.hasOwn(checkMessages, item.status) && item.status !== 'REF_CROSS_VERSION'
      const targetPattern = diagnostic ? DIAGNOSTIC_TARGET_RE : TARGET_CLAUSE_RE
      if (typeof item.targetClause !== 'string' || !targetPattern.test(item.targetClause)) return false
      const pair = `${item.sourceClause}|${item.targetClause}`
      if (seenCrossRefs.has(pair)) return false
      seenCrossRefs.add(pair)
      if (++crossRefCount > 2) return false
      if (Object.hasOwn(checkMessages, item.status) && ++executedFollowCount > 1) return false
    } else {
      if (Object.keys(item).length !== 2) return false
      if (typeof item.tool !== 'string' || !Object.hasOwn(checkTopics, item.tool)) return false
      if (typeof item.status !== 'string' || !Object.hasOwn(checkMessages, item.status)) return false
      if (seenSkillTools.has(item.tool)) return false
      seenSkillTools.add(item.tool)
      if (seenSkillTools.size > 2) return false
    }
  }
  return true
}

export function skillCheckLabel({ tool, status, sourceClause, targetClause }) {
  if (tool === CROSS_REF_TOOL) {
    return crossRefMessages[status](sourceClause, targetClause)
  }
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
