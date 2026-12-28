import {effectScope,reactive,watch} from 'vue'
import {ruleTaskClient,validateAccepted,feedbackReasons,ruleTaskErrorMessage} from '../api/rule-task.js'
import {validateRuleAgentSnapshot} from '../api/rule-agent-contract.js'
import {ruleCheckSession} from './rule-check-session.js'
import {ruleTaskHistory} from './rule-task-history.js'

const previewsBySession=new WeakMap()
function sessionPreviews(session){
  if(!previewsBySession.has(session)){
    const previews=new Map()
    // 账号页往返会卸载查证视图，原题只随当前身份留在内存中，换代时立即清空。
    effectScope(true).run(()=>watch(()=>session.state.epoch,()=>previews.clear(),{flush:'sync'}))
    previewsBySession.set(session,previews)
  }
  return previewsBySession.get(session)
}

/** 本地只管理请求和显示；任务成功、资料缺失、取消退出均取服务端快照。 */
export function createRuleTaskWorkflow({client=ruleTaskClient,session=ruleCheckSession,history=ruleTaskHistory,keyFactory=()=>crypto.randomUUID(),schedule=(fn,ms)=>setTimeout(fn,ms),unschedule=id=>clearTimeout(id),now=()=>Date.now()}={}){
  const state=reactive({question:'',ticket:null,snapshot:null,pending:null,abandonedRequest:null,busy:false,polling:false,cancelRequested:false,error:'',original:null,originalBusy:false,originalError:'',originalToken:null,evidenceUnavailable:false,lastQuestion:'',recent:[],feedbackStatus:'idle',feedbackRating:'',feedbackReason:'',feedbackError:''})
  const previews=sessionPreviews(session)
  let generation=0,originalGeneration=0,timer=null,alive=true,deadline=0
  const usable=()=>alive&&!session.state.identityBusy&&session.state.actor?.role==='USER'
  const guard=()=>{const g=generation,e=session.state.epoch;return()=>alive&&g===generation&&e===session.state.epoch}
  function stopPolling(){if(timer!==null)unschedule(timer);timer=null;state.polling=false}
  function closeOriginal(){
    // 撤回面板的同时使在途响应失效，避免覆盖同任务内后来选中的原文。
    originalGeneration++
    Object.assign(state,{original:null,originalBusy:false,originalError:'',originalToken:null})
  }
  // P0-B：reset 撤回任务现场，但保留上一次问题文本，供依据变化后一键重查；身份边界另行清空。
  function reset(){generation++;closeOriginal();stopPolling();client.cancelResults();const keep=state.question;Object.assign(state,{question:'',ticket:null,snapshot:null,pending:null,abandonedRequest:null,busy:false,cancelRequested:false,error:'',evidenceUnavailable:false,lastQuestion:keep||state.lastQuestion,feedbackStatus:'idle',feedbackRating:'',feedbackReason:'',feedbackError:''})}
  // clear先递增epoch，再写reason；此处只撤回内容，不能用上一轮reason误删恢复元数据。
  const stop=watch(()=>session.state.epoch,()=>{reset();state.lastQuestion='';state.recent=[]},{flush:'sync'})
  const stopReason=watch(()=>session.state.reason,reason=>{
    if(['LOGOUT','LOGOUT_UNCONFIRMED','IDENTITY_CHANGED','IDENTITY_CHANGED_ELSEWHERE'].includes(reason))history.clear()
  },{flush:'sync'})
  function recent(){
    if(!usable()){state.recent=[];return}
    const entries=history.list(session.state.actor.userId)
    // 仅对视图副本附加原题，写入 history 的仍只有任务回执。
    const retained=new Set(entries.map(entry=>entry.taskId))
    for(const taskId of previews.keys())if(!retained.has(taskId))previews.delete(taskId)
    state.recent=entries.map(entry=>({...entry,preview:previews.get(entry.taskId)}))
  }
  function remember(ticket){if(!usable())return;history.remember(session.state.actor.userId,ticket);recent()}
  async function resume(taskId){
    if(!usable()||state.busy||state.pending||state.snapshot?.taskStatus==='ACTIVE')return
    recent();if(!state.recent.some(x=>x.taskId===taskId))return
    reset();const current=guard(),owner=session.state.actor.userId;state.busy=true
    try{
      // 本地ID不授予访问权；只有本次会话取得的真实快照才能恢复澄清/原文权限。
      const value=validateRuleAgentSnapshot(await client.snapshot(taskId));if(!current())return
      if(value.taskId!==taskId)throw new Error('BAD_RESPONSE')
      state.question='已恢复的查证任务';state.ticket={taskId:value.taskId,runId:value.runId,turnId:value.turnId,version:value.version,duplicate:false};state.snapshot=value;remember(state.ticket)
      deadline=now()+900000;if(value.taskStatus==='ACTIVE')queuePoll(0)
    }catch(error){if(current()){
      if ([404, 409].includes(error.status)) {
        history.forget(owner, taskId)
        recent()
        state.error = error.status === 404
          ? '本次登录无法恢复这条查证，请重新提问。'
          : '这条查证已过期或依据已变化，请重新提问。'
      }
      else state.error='任务恢复尚未确认，请稍后重试；不会自动重新提交。'
    }}finally{if(current())state.busy=false}
  }
  function queuePoll(delay=800){stopPolling();if(!alive||!state.ticket)return;state.polling=true;timer=schedule(()=>{timer=null;return refresh()},delay)}
  async function refresh(){
    if(!usable()||!state.ticket||state.busy)return
    const current=guard(),ticket={...state.ticket};stopPolling()
    try{
      const value=validateRuleAgentSnapshot(await client.snapshot(ticket.taskId));if(!current())return
      const prior=state.snapshot
      if(value.taskId!==ticket.taskId||value.runId!==ticket.runId||value.turnId!==ticket.turnId||value.version<ticket.version||prior&&value.version<prior.version||prior?.terminated&&value.version===prior.version&&!value.terminated)throw new Error('BAD_RESPONSE')
      state.snapshot=value;state.error='';remember({taskId:value.taskId,runId:value.runId,turnId:value.turnId,version:value.version})
      if(value.taskStatus==='ACTIVE'){
        if(now()>=deadline){state.error='本地查询等待已到时限，任务状态仍未确认；可主动继续查询。';return}
        queuePoll()
      }
    }catch(error){if(current()&&error.code!=='STALE_RESPONSE'){
      if([404,409].includes(error.status)){
        // 后端资格拒绝是撤回信号，不能按临时网络故障继续保留旧结论/原文。
        history.forget(session.state.actor.userId,ticket.taskId);reset();recent()
        state.evidenceUnavailable=true;state.error='任务或依据已过期或不可访问，旧结果已撤回，请重新查证。'
      }else state.error='任务查询未确认，已保留任务；请继续查询，不必重复提交问题。'
    }}
  }
  function install(ticket,action){
    validateAccepted(ticket)
    if(action!=='CREATE'&&state.ticket&&ticket.taskId!==state.ticket.taskId)throw new Error('BAD_RESPONSE')
    if(action==='MESSAGE'){closeOriginal();state.snapshot=null;state.cancelRequested=false;Object.assign(state,{feedbackStatus:'idle',feedbackRating:'',feedbackReason:'',feedbackError:''})}
    if(action==='CREATE'&&state.question)previews.set(ticket.taskId,state.question.trim())
    state.ticket=ticket;remember(ticket);state.pending=null;state.abandonedRequest=null;state.error='';state.originalError='';if(action==='CANCEL')state.cancelRequested=true
    deadline=now()+900000;queuePoll(0)
  }
  async function mutate(action,body){
    if(!usable()||state.busy||state.pending)return
    const current=guard(),task=state.ticket?.taskId;stopPolling();state.busy=true;state.error='';state.pending={action,clientRequestId:body.clientRequestId}
    try{
      const ticket=await(action==='CREATE'?client.create(body.question,body.clientRequestId,body.options):action==='MESSAGE'?client.message(task,body):client.cancel(task,body));if(current())install(ticket,action)
    }catch(error){if(current()&&error.code!=='STALE_RESPONSE'){
      const unknown=error.code==='NETWORK_UNAVAILABLE'||error.code==='BAD_RESPONSE'||!error.status
      if(unknown)state.error='受理结果尚未确认，请按原请求查询；不会自动重新提交。'
      else {
        state.pending = null
        state.error = action === 'CREATE' && body.options?.parentTaskId && [404, 409].includes(error.status)
          ? '上一题已过期或无法继续，请补全问题后独立查证。'
          : ruleTaskErrorMessage(error)
      }
    }}finally{if(current())state.busy=false}
  }
  return {
    state,reset,refresh,resume,closeOriginal,
    async restoreLatest(){recent();if(!state.ticket&&state.recent.length)await resume(state.recent[0].taskId)},
    async start(question, options) {
      if (!usable() || state.busy || state.pending || state.ticket && state.snapshot?.taskStatus === 'ACTIVE') return
      if (typeof question !== 'string' || !question.trim() || question.length > 2048) return
      if (options?.parentTaskId && (state.evidenceUnavailable || state.snapshot?.taskStatus !== 'RESOLVED'
        || state.snapshot.execution.mode !== 'ONLINE'
        || state.snapshot.taskId !== options.parentTaskId || state.ticket?.taskId !== options.parentTaskId)) return
      reset()
      state.question = question
      await mutate('CREATE', { question, options, clientRequestId: keyFactory() })
    },
    async recover(){const request=state.pending||state.abandonedRequest;if(!usable()||state.busy||!request)return;const current=guard(),pending={...request};state.busy=true;try{const ticket=await client.lookup(pending.action,pending.clientRequestId);if(current())install(ticket,pending.action)}catch(error){if(current()&&error.code!=='STALE_RESPONSE')state.error='原请求受理情况仍未确认，请稍后按原请求查询。'}finally{if(current())state.busy=false}},
    // P0-B：放弃等待是用户显式动作；原 clientRequestId 仍可按原请求查询，新提交使用新键，不把受理未知当作未受理。
    abandonPending(){if(!usable()||state.busy||!state.pending)return;state.abandonedRequest={...state.pending};state.pending=null;state.error='已停止等待本次结果。可稍后查询原请求；重新提问不会重复原请求。'},
    async clarify(value){const s=state.snapshot,c=s?.result?.items.flatMap(q=>q.clarification)[0];if(s?.taskStatus!=='WAITING_USER'||!c||!c.allowedValues.includes(value)){state.error='请只确认本轮要求的条件。';return}await mutate('MESSAGE',{message:value,continuationToken:s.continuationToken,expectedVersion:s.version,clientRequestId:keyFactory()})},
    async cancel(){const s=state.snapshot,t=state.ticket;if(!t||s&&s.taskStatus!=='ACTIVE'||state.cancelRequested)return;await mutate('CANCEL',{runId:t.runId,expectedVersion:s?.version??t.version,clientRequestId:keyFactory()})},
    // 反馈只接受终态回答与固定枚举；runId 绑定当前已发布终态运行，由服务端反查运行 traceId，不在客户端拼装全局 trace。
    async submitFeedback(rating,reason=null){
      if(!usable()||!state.ticket||!state.snapshot?.terminated||state.snapshot.taskStatus==='WAITING_USER'||state.evidenceUnavailable||state.feedbackStatus==='submitting'||state.feedbackStatus==='submitted')return
      const valid=rating==='HELPFUL'?reason==null:rating==='INACCURATE'&&feedbackReasons.includes(reason)
      if(!valid){state.feedbackError='反馈未提交，请选择有效的反馈选项。';return}
      const current=guard(),taskId=state.ticket.taskId,runId=state.snapshot.runId
      state.feedbackStatus='submitting';state.feedbackError=''
      try{
        const receipt=await client.feedback(taskId,{runId,rating,...(reason?{reason}:{})})
        if(current()){state.feedbackStatus='submitted';state.feedbackRating=receipt.rating;state.feedbackReason=receipt.reason||''}
      }catch(error){
        if(current()&&error.code!=='STALE_RESPONSE'){state.feedbackStatus='error';state.feedbackError='反馈暂未提交，请稍后重试。'}
      }
    },
    // P0-B：原文失败与任务失败分离——非资格类错误只写 originalError，避免结果区「继续查询」误导；originalToken 供面板重试。
    async openOriginal(token){
      if(!usable()||!state.ticket||!state.snapshot?.result||state.evidenceUnavailable)return
      const evidence=state.snapshot.result.evidence.find(e=>e.originalToken===token)
      if(!evidence)return
      const current=guard(),originalRound=++originalGeneration
      Object.assign(state,{original:null,originalBusy:true,originalError:'',originalToken:token})
      try{
        const value=await client.original(state.ticket.taskId,token,evidence)
        if(current()&&originalRound===originalGeneration)state.original=value
      }catch(error){
        if(current()&&originalRound===originalGeneration&&error.code!=='STALE_RESPONSE'){
          if([404,409].includes(error.status)){
            previews.delete(state.ticket.taskId)
            recent()
            closeOriginal()
            state.evidenceUnavailable=true
            state.error='依据资格或版本已变化，旧结果暂停展示；请重新查证。'
          }else state.originalError='原文查询未确认，请稍后重试。'
        }
      }finally{if(current()&&originalRound===originalGeneration)state.originalBusy=false}
    },
    dispose(){alive=false;stop();stopReason();reset()}
  }
}
