import {createRuleCheckClient,RuleCheckError} from './rule-check.js'
import {validateRuleAgentSnapshot} from './rule-agent-contract.js'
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
export function validateRuntimeInfo(x){
  if(!x||Object.keys(x).some(k=>!['mode','simulatedQuestion'].includes(k))||!['SIMULATED','ONLINE'].includes(x.mode)
    ||(x.mode==='SIMULATED'?(typeof x.simulatedQuestion!=='string'||!x.simulatedQuestion.trim()||x.simulatedQuestion.length>2048):x.simulatedQuestion!=null))throw new RuleCheckError('BAD_RESPONSE')
  return {mode:x.mode,simulatedQuestion:x.simulatedQuestion??null}
}
export function validateAccepted(x){
  const keys=['taskId','turnId','runId','version','duplicate']
  if(!x||Object.keys(x).length!==keys.length||Object.keys(x).some(k=>!keys.includes(k))||!uuid(x.taskId)||!uuid(x.turnId)||!uuid(x.runId)||!Number.isSafeInteger(x.version)||x.version<1||typeof x.duplicate!=='boolean')throw new RuleCheckError('BAD_RESPONSE')
  return x
}
export function createRuleTaskClient(options={}){
  const auth=createRuleCheckClient(options),read=path=>auth.taskRequest('GET',path),write=async(path,body)=>validateAccepted(await auth.taskRequest('POST',path,body))
  return {
    ...auth,
    runtimeInfo:async()=>validateRuntimeInfo(await read('/tasks/runtime')),
    capabilities:async()=>{const x=await read('/tasks/capabilities');if(x.schemaVersion!==3||x.asynchronous!==true||Object.keys(x).length!==2)throw new RuleCheckError('BAD_RESPONSE');return x},
    create:(question,clientRequestId)=>write('/tasks',{question,clientRequestId:requireId(clientRequestId)}),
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
    original:(task,token)=>auth.taskOriginal(task,token)
  }
}
export const ruleTaskClient=createRuleTaskClient()
