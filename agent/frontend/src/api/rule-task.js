import {createRuleCheckClient,RuleCheckError} from './rule-check.js'
import {validateRuleAgentSnapshot} from './rule-agent-contract.js'
import { validSkill, validSkillChecks, validSuggestions } from '../state/student-memory.js'
const uuid=x=>typeof x==='string'&&/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(x)
const requireId=x=>{if(!uuid(x))throw new RuleCheckError('INVALID_TASK_REQUEST');return x}
const feedbackRatings=['HELPFUL','INACCURATE']
export const feedbackReasons=['WRONG_CONCLUSION','MISSING_CLAUSE','CITATION_MISMATCH','OUTDATED_RULE','TABLE_NUMBER_ERROR','OTHER']
// 与 AnswerFeedbackReceipt 的五个字段和枚举一一对应；多字段或半合法组合都视为不可信响应。
export function validateAnswerFeedbackReceipt(x){
  const keys=['accepted','duplicate','traceId','rating','reason']
  if(!x||typeof x!=='object'||Array.isArray(x)||Object.keys(x).length!==keys.length||Object.keys(x).some(k=>!keys.includes(k))
    ||typeof x.accepted!=='boolean'||typeof x.duplicate!=='boolean'||typeof x.traceId!=='string'||!/^[A-Za-z0-9._-]{8,64}$/.test(x.traceId)
    ||!feedbackRatings.includes(x.rating)||(x.rating==='HELPFUL'?x.reason!==null:!feedbackReasons.includes(x.reason)))throw new RuleCheckError('BAD_RESPONSE')
  return x
}
export function validateAccepted(x){
  const keys=['taskId','turnId','runId','version','duplicate']
  if(!x||Object.keys(x).length!==keys.length||Object.keys(x).some(k=>!keys.includes(k))||!uuid(x.taskId)||!uuid(x.turnId)||!uuid(x.runId)||!Number.isSafeInteger(x.version)||x.version<1||typeof x.duplicate!=='boolean')throw new RuleCheckError('BAD_RESPONSE')
  return x
}
function validateContext(value) {
  const fields = ['skill', 'version', 'parentTaskId', 'suggestions', 'checks']
  if (!value || Object.keys(value).some(key => !fields.includes(key))
    || (value.skill != null || value.version != null) && !validSkill(value.skill, value.version)
    || value.parentTaskId != null && !uuid(value.parentTaskId)
    || Object.hasOwn(value, 'checks') && (!validSkillChecks(value.checks)
      || value.checks.some(item => item.tool !== 'cross-ref-follow') && !value.skill)
    || !validSuggestions(value.suggestions)) throw new RuleCheckError('BAD_RESPONSE')
  return value
}
export function createRuleTaskClient(options={}){
  const auth=createRuleCheckClient(options),read=path=>auth.taskRequest('GET',path),write=async(path,body)=>validateAccepted(await auth.taskRequest('POST',path,body))
  return {
    ...auth,
    capabilities:async()=>{const x=await read('/tasks/capabilities');if(x.schemaVersion!==3||x.asynchronous!==true||Object.keys(x).length!==2)throw new RuleCheckError('BAD_RESPONSE');return x},
    async create(question, clientRequestId, options = {}) {
      // 追问只引用任务 ID，不让上题正文、依据或确认令牌进入新任务。
      const allowed = ['skill', 'cohort', 'educationLevel', 'parentTaskId']
      if (Object.keys(options).some(key => !allowed.includes(key))) throw new RuleCheckError('INVALID_TASK_REQUEST')
      if (Object.hasOwn(options, 'parentTaskId')) requireId(options.parentTaskId)
      return write('/tasks', { ...options, question, clientRequestId: requireId(clientRequestId) })
    },
    context: async task => validateContext(await read(`/tasks/${requireId(task)}/context?includeChecks=true`)),
    snapshot:async task=>validateRuleAgentSnapshot(await read(`/tasks/${requireId(task)}`)),
    message:(task,body)=>write(`/tasks/${requireId(task)}/messages`,body),
    cancel:(task,body)=>write(`/tasks/${requireId(task)}/cancel`,body),
    lookup:async(action,key)=>{if(!['CREATE','MESSAGE','CANCEL'].includes(action))throw new RuleCheckError('INVALID_TASK_REQUEST');return validateAccepted(await read(`/tasks/requests/${action}/${requireId(key)}`))},
    feedback:async(taskId,body)=>{
      // 后端只接受 runId/rating/reason 且由服务端从终态运行解析 traceId；多余字段或非法枚举直接在客户端拦截。
      const keys=['runId','rating','reason']
      if(!body||typeof body!=='object'||Array.isArray(body)||Object.keys(body).some(k=>!keys.includes(k)))throw new RuleCheckError('INVALID_TASK_REQUEST')
      const runId=requireId(body.runId),rating=body.rating,reason=body.reason
      if(!feedbackRatings.includes(rating)||(rating==='HELPFUL'?reason!=null:!feedbackReasons.includes(reason)))throw new RuleCheckError('INVALID_TASK_REQUEST')
      return validateAnswerFeedbackReceipt(await auth.taskRequest('POST',`/tasks/${requireId(taskId)}/feedback`,{runId,rating,...(reason!=null?{reason}:{})}))
    },
    original:(task,token,evidence)=>auth.taskOriginal(task,token,evidence)
  }
}
export const ruleTaskClient=createRuleTaskClient()
// 将后端明确返回的业务拒绝码（含 429 配额/频控与 409/422）映射为学生可读的固定中文提示；
// 不直接透传后端 message，避免内部细节或异常文案泄漏到学生页面。
export function ruleTaskErrorMessage(error){
  if(!error)return '请求未获确认，请保留任务并稍后查询。'
  if(error.code==='ACTOR_DAILY_QUOTA_EXCEEDED')return '今日提问次数已达上限，请明天再试。'
  if(error.code==='TASK_RATE_LIMITED')return '提交过于频繁，请稍后再试。'
  if(error.code==='TASK_CAPACITY')return '当前查证排队较多，请稍后再试。'
  if(error.status===429)return '提交过于频繁，请稍后再试。'
  if(error.status===409)return '任务版本或条件已更新，请继续查询最新状态。'
  if(error.status===422)return '补充未获确认，请只回答本轮必要条件。'
  return '请求未获确认，请保留任务并稍后查询。'
}
