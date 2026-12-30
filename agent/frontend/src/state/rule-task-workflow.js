import {effectScope,reactive,watch} from 'vue'
import {ruleTaskClient,validateAccepted,feedbackReasons,ruleTaskErrorMessage,acceptedSessionId,snapshotSessionId} from '../api/rule-task.js'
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

/** 本地只管理请求和显示；任务成功、资料缺失、取消退出及长期会话均取服务端快照。 */
export function createRuleTaskWorkflow({client=ruleTaskClient,session=ruleCheckSession,history=ruleTaskHistory,persistentSessions=typeof client?.listSessions==='function'||typeof client?.getSession==='function',keyFactory=()=>crypto.randomUUID(),schedule=(fn,ms)=>setTimeout(fn,ms),unschedule=id=>clearTimeout(id),now=()=>Date.now()}={}){
  // 持久会话模式由入口能力显式决定，不与首次历史列表请求是否成功耦合，避免列表 503/断网导致追问保护失效。
  const persistentMode=Boolean(persistentSessions)
  const state=reactive({question:'',ticket:null,snapshot:null,pending:null,abandonedRequest:null,busy:false,polling:false,cancelRequested:false,error:'',original:null,originalBusy:false,originalError:'',originalToken:null,evidenceUnavailable:false,lastQuestion:'',recent:[],feedbackStatus:'idle',feedbackRating:'',feedbackReason:'',feedbackError:'',sessions:[],sessionsNextCursor:null,sessionsBusy:false,sessionsError:'',sessionsLoaded:false,sessionsEnabled:persistentMode,activeSessionId:null,activeSessionTitle:'',activeSessionVersion:0,historyReadOnly:false,historyEvidenceState:null,historyEvidenceReason:'',historyClarificationExpired:false,historyClarificationQuestion:'',sessionItems:[]})
  const previews=sessionPreviews(session)
  let generation=0,originalGeneration=0,sessionListGeneration=0,timer=null,alive=true,deadline=0,pendingMeta=null
  const usable=()=>alive&&!session.state.identityBusy&&session.state.actor?.role==='USER'
  const guard=()=>{const g=generation,e=session.state.epoch;return()=>alive&&g===generation&&e===session.state.epoch}
  function stopPolling(){if(timer!==null)unschedule(timer);timer=null;state.polling=false}
  function closeOriginal(){
    // 撤回面板的同时使在途响应失效，避免覆盖同任务内后来选中的原文。
    originalGeneration++
    Object.assign(state,{original:null,originalBusy:false,originalError:'',originalToken:null})
  }
  function clearHistoryView(){
    Object.assign(state,{historyReadOnly:false,historyEvidenceState:null,historyEvidenceReason:'',historyClarificationExpired:false,historyClarificationQuestion:'',sessionItems:[]})
  }
  function clearActiveSession(){
    Object.assign(state,{activeSessionId:null,activeSessionTitle:'',activeSessionVersion:0})
  }
  function clearSessions(){
    sessionListGeneration++
    Object.assign(state,{sessions:[],sessionsNextCursor:null,sessionsBusy:false,sessionsError:'',sessionsLoaded:false,sessionsEnabled:persistentMode})
    clearActiveSession()
  }
  // P0-B：reset 撤回任务现场，但保留上一次问题文本，供依据变化后一键重查；身份边界另行清空。
  function reset(){generation++;pendingMeta=null;closeOriginal();stopPolling();client.cancelResults();const keep=state.question;Object.assign(state,{question:'',ticket:null,snapshot:null,pending:null,abandonedRequest:null,busy:false,cancelRequested:false,error:'',evidenceUnavailable:false,lastQuestion:keep||state.lastQuestion,feedbackStatus:'idle',feedbackRating:'',feedbackReason:'',feedbackError:''});clearHistoryView()}
  function newSession(){clearActiveSession();reset()}
  // clear先递增epoch，再写reason；此处只撤回内容，不能用上一轮reason误删恢复元数据。
  const stop=watch(()=>session.state.epoch,()=>{reset();clearSessions();state.lastQuestion='';state.recent=[]},{flush:'sync'})
  const stopReason=watch(()=>session.state.reason,reason=>{
    if(['LOGOUT','LOGOUT_UNCONFIRMED','IDENTITY_CHANGED','IDENTITY_CHANGED_ELSEWHERE'].includes(reason))history.clear()
  },{flush:'sync'})
  function upsertSessionSummary(summary){
    if(!summary?.sessionId)return
    const rest=state.sessions.filter(item=>item.sessionId!==summary.sessionId)
    state.sessions=[summary,...rest]
    if(state.activeSessionId===summary.sessionId){
      state.activeSessionTitle=summary.title
      state.activeSessionVersion=summary.version
    }
  }
  async function loadSessions({append=false}={}){
    if(!persistentMode||!usable()||typeof client.listSessions!=='function')return
    const listRound=++sessionListGeneration,epoch=session.state.epoch
    const cursor=append?state.sessionsNextCursor:null
    if(append&&!cursor)return
    state.sessionsBusy=true;state.sessionsError=''
    try{
      const page=await client.listSessions({limit:30,cursor})
      if(!alive||epoch!==session.state.epoch||listRound!==sessionListGeneration)return
      if(append){
        const existing=new Set(state.sessions.map(item=>item.sessionId))
        state.sessions=[...state.sessions,...page.sessions.filter(item=>!existing.has(item.sessionId))]
      }else{
        state.sessions=page.sessions
      }
      state.sessionsNextCursor=page.nextCursor
      state.sessionsLoaded=true
    }catch(error){
      if(alive&&epoch===session.state.epoch&&listRound===sessionListGeneration&&error.code!=='STALE_RESPONSE'){
        state.sessionsError='历史会话列表暂不可用，请稍后重试。'
      }
    }finally{
      if(alive&&epoch===session.state.epoch&&listRound===sessionListGeneration)state.sessionsBusy=false
    }
  }
  async function openSession(sessionId){
    if(!persistentMode||!usable()||state.busy||state.pending||state.snapshot?.taskStatus==='ACTIVE'||typeof client.getSession!=='function')return
    reset();const current=guard();state.busy=true
    try{
      const detail=await client.getSession(sessionId);if(!current())return
      Object.assign(state,{activeSessionId:detail.sessionId,activeSessionTitle:detail.title,activeSessionVersion:detail.version})
      upsertSessionSummary({sessionId:detail.sessionId,title:detail.title,userRenamed:detail.userRenamed,version:detail.version,itemCount:detail.itemCount,lastActivityAt:detail.lastActivityAt,createdAt:detail.createdAt,updatedAt:detail.updatedAt})
      if(!detail.items.length){
        return
      }
      const latest=detail.items[detail.items.length-1]
      state.sessionItems=detail.items.slice(0,-1)
      state.question=latest.question
      // 同会话未过期任务仍走 /tasks/{taskId} 实时恢复，保留轮询、取消与主动澄清。
      if(latest.liveResumable){
        state.historyReadOnly=false
        state.historyEvidenceState=latest.evidenceState
        state.historyEvidenceReason=latest.evidenceReason||''
        try{
          const live=validateRuleAgentSnapshot(await client.snapshot(latest.taskId));if(!current())return
          if(live.taskId!==latest.taskId)throw new Error('BAD_RESPONSE')
          state.ticket={taskId:live.taskId,runId:live.runId,turnId:live.turnId,version:live.version,duplicate:false}
          state.snapshot=live
          remember(state.ticket)
          deadline=now()+900000
          if(live.taskStatus==='ACTIVE')queuePoll(0)
          return
        }catch(liveError){
          if(!current())return
          // 若运行态快照在并发瞬间过期/撤销，立即回落到历史只读与证据状态判定，不伪造有效结论。
          if(![404,409].includes(liveError.status))throw liveError
          if(liveError.status===409){
            state.historyReadOnly=true
            state.historyEvidenceState='INVALIDATED'
            state.historyEvidenceReason='EVIDENCE_CHANGED_OR_RETRACTED'
            state.evidenceUnavailable=true
            state.error='该记录引用的资料已撤回、变更或版本更新，旧回答不再作为有效证据展示，请重新提问查证。'
            return
          }
        }
      }
      state.historyReadOnly=true
      state.historyEvidenceState=latest.evidenceState
      state.historyEvidenceReason=latest.evidenceReason||''
      state.historyClarificationExpired=latest.clarificationExpired
      state.historyClarificationQuestion=latest.clarificationQuestion||''
      if(latest.evidenceState==='INVALIDATED'){
        state.evidenceUnavailable=true
        state.error='该记录引用的资料已撤回、变更或版本更新，旧回答不再作为有效证据展示，请重新提问查证。'
        return
      }
      if(latest.evidenceState==='UNAVAILABLE'){
        state.evidenceUnavailable=true
        state.error='暂时无法核验该记录引用的依据，旧回答已暂停展示，请稍后重试。'
        return
      }
      if(latest.clarificationExpired){
        state.snapshot=null
        state.ticket=null
        return
      }
      if(latest.snapshot){
        state.snapshot=latest.snapshot
        state.ticket={taskId:latest.taskId,runId:latest.runId,turnId:latest.turnId,version:latest.snapshot.version,duplicate:false}
      }else{
        state.snapshot=null
        state.ticket=null
      }
    }catch(error){
      if(current()&&error.code!=='STALE_RESPONSE'){
        if(error.status===404){
          state.sessions=state.sessions.filter(item=>item.sessionId!==sessionId)
          if(state.activeSessionId===sessionId)clearActiveSession()
          state.error='未找到该查证会话，可能已被删除或不属于当前账号。'
        }else{
          state.error='会话加载未确认，请稍后重试。'
        }
      }
    }finally{
      if(current())state.busy=false
    }
  }
  async function renameSession(sessionId,title){
    if(!persistentMode||!usable()||typeof client.renameSession!=='function')return false
    const trimmed=typeof title==='string'?title.trim():''
    if(!trimmed||trimmed.length>120){state.sessionsError='会话名称需为 1 至 120 个字符。';return false}
    const epoch=session.state.epoch
    const existing=state.sessions.find(item=>item.sessionId===sessionId)
    state.sessionsError=''
    try{
      const updated=await client.renameSession(sessionId,trimmed,existing?.version??null)
      if(!alive||epoch!==session.state.epoch)return false
      state.sessions=state.sessions.map(item=>item.sessionId===sessionId?updated:item)
      if(state.activeSessionId===sessionId){
        state.activeSessionTitle=updated.title
        state.activeSessionVersion=updated.version
      }
      return true
    }catch(error){
      if(!alive||epoch!==session.state.epoch||error.code==='STALE_RESPONSE')return false
      if(error.status===409){
        state.sessionsError='会话已在其他窗口更新，已刷新列表，请重试重命名。'
        await loadSessions()
      }else if(error.status===404){
        state.sessions=state.sessions.filter(item=>item.sessionId!==sessionId)
        if(state.activeSessionId===sessionId)newSession()
        state.sessionsError='该会话已不存在或不属于当前账号。'
      }else{
        state.sessionsError='重命名未成功，请稍后重试。'
      }
      return false
    }
  }
  async function deleteSession(sessionId){
    if(!persistentMode||!usable()||typeof client.deleteSession!=='function')return false
    const epoch=session.state.epoch
    state.sessionsError=''
    try{
      await client.deleteSession(sessionId)
      if(!alive||epoch!==session.state.epoch)return false
      state.sessions=state.sessions.filter(item=>item.sessionId!==sessionId)
      if(state.activeSessionId===sessionId)newSession()
      return true
    }catch(error){
      if(!alive||epoch!==session.state.epoch||error.code==='STALE_RESPONSE')return false
      if(error.status===404){
        state.sessions=state.sessions.filter(item=>item.sessionId!==sessionId)
        if(state.activeSessionId===sessionId)newSession()
        return true
      }
      state.sessionsError='删除未成功，请稍后重试。'
      return false
    }
  }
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
    // 恢复旧任务前先清空陈旧会话绑定，仅认服务端本次快照响应头中的真实 sessionId，严禁按列表顺序猜测。
    clearActiveSession();reset();const current=guard(),owner=session.state.actor.userId;state.busy=true
    try{
      // 本地ID不授予访问权；只有本次会话取得的真实快照才能恢复澄清/原文权限。
      const value=validateRuleAgentSnapshot(await client.snapshot(taskId));if(!current())return
      if(value.taskId!==taskId)throw new Error('BAD_RESPONSE')
      const boundSessionId=snapshotSessionId(value)
      if(boundSessionId)state.activeSessionId=boundSessionId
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
    if(!usable()||!state.ticket||state.busy||state.historyReadOnly)return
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
    if(action==='CREATE'){
      if(state.question)previews.set(ticket.taskId,state.question.trim())
      // 仅绑定服务端回传的真实会话 ID，严禁按历史列表最新项猜测。
      const boundSessionId=acceptedSessionId(ticket)
      if(boundSessionId)state.activeSessionId=boundSessionId
    }
    state.ticket=ticket;remember(ticket);state.pending=null;pendingMeta=null;state.abandonedRequest=null;state.error='';state.originalError='';if(action==='CANCEL')state.cancelRequested=true
    if(action==='CREATE'&&persistentMode&&typeof client.listSessions==='function')loadSessions()
    deadline=now()+900000;queuePoll(0)
  }
  const MAX_SAFE_CREATE_RETRIES=1
  const PENDING_TTL_MS=900000
  async function mutate(action,body){
    if(!usable()||state.busy||state.pending)return
    const current=guard(),task=state.ticket?.taskId;stopPolling();state.busy=true;state.error=''
    state.pending={action,clientRequestId:body.clientRequestId}
    pendingMeta={
      action,
      clientRequestId:body.clientRequestId,
      body:action==='CREATE'?structuredClone(body):null,
      createdAt:now(),
      epoch:session.state.epoch,
      retries:0,
      allowRetry:action==='CREATE'
    }
    try{
      const ticket=await(action==='CREATE'?client.create(body.question,body.clientRequestId,body.options):action==='MESSAGE'?client.message(task,body):client.cancel(task,body));if(current())install(ticket,action)
    }catch(error){if(current()&&error.code!=='STALE_RESPONSE'){
      const uncertain503=error.status===503
      const unknown=error.code==='NETWORK_UNAVAILABLE'||error.code==='BAD_RESPONSE'||!error.status||uncertain503
      if(unknown){
        state.error=uncertain503
          ? ruleTaskErrorMessage(error)
          : '受理结果尚未确认，请按原请求查询；不会自动重新提交。'
      } else {
        state.pending = null
        pendingMeta = null
        if (action === 'CREATE' && body.options?.sessionId && error.status === 404) {
          clearActiveSession()
        }
        state.error = action === 'CREATE' && body.options?.parentTaskId && [404, 409].includes(error.status)
          ? '上一题已过期或原会话已删除，无法继续原历史追问，请点击「新提问」主动发起独立查证。'
          : ruleTaskErrorMessage(error)
      }
    }}finally{if(current())state.busy=false}
  }
  return {
    state,reset,newSession,refresh,resume,closeOriginal,loadSessions,openSession,renameSession,deleteSession,
    async restoreLatest(){recent();if(!state.ticket&&state.recent.length)await resume(state.recent[0].taskId)},
    async start(question, options) {
      if (!usable() || state.busy || state.pending || state.ticket && state.snapshot?.taskStatus === 'ACTIVE') return
      if (typeof question !== 'string' || !question.trim() || question.length > 2048) return
      if (options?.parentTaskId && (state.evidenceUnavailable || state.snapshot?.taskStatus !== 'RESOLVED'
        || state.snapshot.execution.mode !== 'ONLINE'
        || state.snapshot.taskId !== options.parentTaskId || state.ticket?.taskId !== options.parentTaskId)) return
      const isFollowUp = Boolean(options?.parentTaskId)
      const explicitSessionId = options?.sessionId ?? null
      // 持久模式与历史列表加载状态解耦：只要处于持久模式且缺少权威会话绑定（即使列表 503/断网），一律禁止追问，不退化为无 sessionId 新建会话。
      if (isFollowUp && persistentMode && !explicitSessionId && (state.historyReadOnly || !state.activeSessionId)) {
        state.error = '原查证会话已删除或无法确认绑定，无法继续原历史追问，请重试或点击「新提问」主动发起独立查证。'
        return
      }
      const keepSession = isFollowUp && Boolean(state.activeSessionId) && !state.historyReadOnly
      if (!keepSession) clearActiveSession()
      const existingSessionId = explicitSessionId ?? (keepSession ? state.activeSessionId : null)
      reset()
      state.question = question
      // 后端 POST /tasks 已在未传 sessionId 时同事务创建持久化会话；明确追问沿用实际 sessionId，主动新聊天独立建会话。
      const finalOptions = existingSessionId
        ? { ...(options || {}), sessionId: existingSessionId }
        : options
      await mutate('CREATE', { question, options: finalOptions, clientRequestId: keyFactory() })
    },
    async recover(){
      const request=state.pending||state.abandonedRequest
      if(!usable()||state.busy||!request)return
      const meta=state.pending===request&&pendingMeta?.clientRequestId===request.clientRequestId?pendingMeta:null
      if(meta&&(meta.epoch!==session.state.epoch||now()-meta.createdAt>=PENDING_TTL_MS)){
        state.pending=null
        pendingMeta=null
        state.error='原请求已超过有效期或登录身份已变化，未自动重发，请重新提问。'
        return
      }
      const current=guard(),pending={...request};state.busy=true
      try{
        // 优先查询原请求；查询 404 不代表一定未受理，仅在未过期且同账号下允许有限次同键同参安全重试。
        const ticket=await client.lookup(pending.action,pending.clientRequestId)
        if(current())install(ticket,pending.action)
      }catch(error){
        if(!current()||error.code==='STALE_RESPONSE')return
        const canSafeRetry=error.status===404
          && meta?.allowRetry
          && meta.action==='CREATE'
          && meta.body
          && meta.retries<MAX_SAFE_CREATE_RETRIES
          && meta.epoch===session.state.epoch
          && now()-meta.createdAt<PENDING_TTL_MS
        if(canSafeRetry){
          meta.retries++
          try{
            const retried=await client.create(meta.body.question,pending.clientRequestId,meta.body.options)
            if(current())install(retried,'CREATE')
            return
          }catch(retryError){
            if(!current()||retryError.code==='STALE_RESPONSE')return
            const retryUncertain=retryError.code==='NETWORK_UNAVAILABLE'||retryError.code==='BAD_RESPONSE'||!retryError.status||retryError.status===503
            if(!retryUncertain){
              state.pending=null
              pendingMeta=null
              state.error=ruleTaskErrorMessage(retryError)
              return
            }
          }
        }
        state.error='原请求受理情况仍未确认，请稍后按原请求查询。'
      }finally{if(current())state.busy=false}
    },
    // P0-B：放弃等待是用户显式动作；原 clientRequestId 仍可按原请求查询，新提交使用新键，不把受理未知当作未受理。
    abandonPending(){if(!usable()||state.busy||!state.pending)return;state.abandonedRequest={...state.pending};state.pending=null;pendingMeta=null;state.error='已停止等待本次结果。可稍后查询原请求；重新提问不会重复原请求。'},
    async clarify(value){const s=state.snapshot,c=s?.result?.items.flatMap(q=>q.clarification)[0];if(state.historyReadOnly||s?.taskStatus!=='WAITING_USER'||!c||!c.allowedValues.includes(value)){state.error='请只确认本轮要求的条件。';return}await mutate('MESSAGE',{message:value,continuationToken:s.continuationToken,expectedVersion:s.version,clientRequestId:keyFactory()})},
    async cancel(){const s=state.snapshot,t=state.ticket;if(state.historyReadOnly||!t||s&&s.taskStatus!=='ACTIVE'||state.cancelRequested)return;await mutate('CANCEL',{runId:t.runId,expectedVersion:s?.version??t.version,clientRequestId:keyFactory()})},
    // 反馈只接受终态回答与固定枚举；runId 绑定当前已发布终态运行，由服务端反查运行 traceId，不在客户端拼装全局 trace。
    async submitFeedback(rating,reason=null){
      if(!usable()||state.historyReadOnly||!state.ticket||!state.snapshot?.terminated||state.snapshot.taskStatus==='WAITING_USER'||state.evidenceUnavailable||state.feedbackStatus==='submitting'||state.feedbackStatus==='submitted')return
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
    async openOriginal(token, targetTaskId = null, targetEvidence = null){
      if(!usable()||!state.ticket||!state.snapshot?.result||state.evidenceUnavailable)return
      const useTaskId=targetTaskId||state.ticket.taskId
      const evidence=targetEvidence||state.snapshot.result.evidence.find(e=>e.originalToken===token)
      if(!evidence)return
      const current=guard(),originalRound=++originalGeneration
      Object.assign(state,{original:null,originalBusy:true,originalError:'',originalToken:token})
      try{
        const value=state.historyReadOnly&&state.activeSessionId&&typeof client.sessionOriginal==='function'
          ? await client.sessionOriginal(state.activeSessionId,useTaskId,token,evidence)
          : await client.original(useTaskId,token,evidence)
        if(current()&&originalRound===originalGeneration)state.original=value
      }catch(error){
        if(current()&&originalRound===originalGeneration&&error.code!=='STALE_RESPONSE'){
          if([404,409].includes(error.status)){
            previews.delete(useTaskId)
            recent()
            closeOriginal()
            state.evidenceUnavailable=true
            if(state.historyReadOnly)state.historyEvidenceState='INVALIDATED'
            state.error='依据资格或版本已变化，旧结果暂停展示；请重新查证。'
          }else state.originalError='原文查询未确认，请稍后重试。'
        }
      }finally{if(current()&&originalRound===originalGeneration)state.originalBusy=false}
    },
    dispose(){alive=false;stop();stopReason();reset();clearSessions()}
  }
}
