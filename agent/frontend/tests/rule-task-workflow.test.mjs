import test from 'node:test'
import assert from 'node:assert/strict'
import {readFile} from 'node:fs/promises'
import {createControlledSession} from '../src/state/controlled-session.js'
import {createRuleTaskWorkflow} from '../src/state/rule-task-workflow.js'
import { createRuleTaskClient, validateAccepted, validateAnswerFeedbackReceipt, ruleTaskErrorMessage } from '../src/api/rule-task.js'
const data=JSON.parse(await readFile(new URL('../../../knowledge/src/test/resources/ruleagent/contract-v3-fixtures.json',import.meta.url),'utf8'))
const sample=name=>structuredClone(data.snapshots.find(x=>x.name===name).value)
const ID='22222222-2222-4222-8222-222222222222'
const ticket={taskId:ID,turnId:ID,runId:ID,version:1,duplicate:false}
const deferred=()=>{let resolve,reject;const promise=new Promise((a,b)=>{resolve=a;reject=b});return{promise,resolve,reject}}
function setup(overrides={},history){const session=createControlledSession();session.state.actor={userId:ID,role:'USER',authRevision:0};const timers=[];const calls=[];const client={cancelResults(){},create:async(q,key)=>{calls.push([q,key]);return ticket},snapshot:async()=>sample('complete'),message:async()=>ticket,cancel:async()=>ticket,original:async()=>({}),lookup:async()=>ticket,...overrides};const flow=createRuleTaskWorkflow({client,session,history,keyFactory:()=>ID,schedule:fn=>{timers.push(fn);return timers.length},unschedule(){},now:()=>0});return{session,flow,timers,calls}}
test('accepted contract rejects unsafe identifiers, versions and extra server authority',()=>{assert.equal(validateAccepted(ticket),ticket);for(const value of [{...ticket,actorId:ID},{...ticket,version:0},{...ticket,version:1.5},{...ticket,runId:'bad'}])assert.throws(()=>validateAccepted(value))})
test('task transport consumes async receipt and validates snapshot',async()=>{const session=createControlledSession();session.csrf={headerName:'X-CSRF-TOKEN',token:'test'};const seen=[];const client=createRuleTaskClient({session,fetchImpl:async(url,options)=>{seen.push([url,options]);return{ok:true,status:url.endsWith('/tasks')?202:200,json:async()=>url.endsWith('/tasks')?ticket:sample('complete')}}});assert.equal((await client.create('合成问题',ID)).taskId,ID);assert.equal((await client.snapshot(ID)).taskStatus,'RESOLVED');assert.equal(seen[0][1].credentials,'same-origin');assert.equal(JSON.parse(seen[0][1].body).clientRequestId,ID)})
test('create returns immediately then polling stops on published snapshot',async()=>{const {flow,timers}=setup();await flow.start('合成问题');assert.equal(flow.state.ticket.taskId,ID);assert.equal(flow.state.polling,true);await timers.shift()();assert.equal(flow.state.snapshot.taskStatus,'RESOLVED');assert.equal(flow.state.polling,false);flow.dispose()})
test('query failure keeps accepted task and does not repeat POST',async()=>{const {flow,timers,calls}=setup({snapshot:async()=>{throw{status:503}}});await flow.start('问题');await timers.shift()();assert.equal(flow.state.ticket.taskId,ID);assert.equal(flow.state.snapshot,null);assert.match(flow.state.error,/查询/);assert.equal(calls.length,1);flow.dispose()})
test('lost create acknowledgement recovers by original request key only',async()=>{const {flow,calls}=setup({create:async()=>{calls.push('post');throw{code:'NETWORK_UNAVAILABLE'}}});await flow.start('问题');assert.equal(flow.state.pending.action,'CREATE');assert.equal(flow.state.ticket,null);await flow.recover();assert.equal(flow.state.ticket.taskId,ID);assert.equal(calls.length,1);flow.dispose()})
test('same-task clarification uses nonce/version; new run accepts safe old result',async()=>{let sent;const active=sample('resume-can-retain-previous-result');const waiting=sample('partial-and-clarification');const {flow,timers}=setup({snapshot:async()=>waiting,message:async(task,body)=>{sent=[task,body];return{taskId:ID,turnId:active.turnId,runId:active.runId,version:active.version,duplicate:false}}});await flow.start('问题');await timers.shift()();const c=waiting.result.items.flatMap(x=>x.clarification)[0];await flow.clarify(c.allowedValues[0]);assert.equal(sent[0],ID);assert.equal(sent[1].continuationToken,waiting.continuationToken);assert.equal(sent[1].expectedVersion,waiting.version);flow.dispose()})
test('cancel accepted is not terminal and continues polling until backend termination',async()=>{const active=sample('cancel-request-is-not-termination');let reads=0;const {flow,timers}=setup({snapshot:async()=>reads++?sample('cancelled-with-safe-partial-content'):active});await flow.start('问题');await timers.shift()();await flow.cancel();assert.equal(flow.state.polling,true);assert.equal(flow.state.snapshot.terminated,false);assert.equal(flow.state.cancelRequested,true);await timers.shift()();assert.equal(flow.state.snapshot.taskStatus,'STOPPED');assert.equal(flow.state.polling,false);flow.dispose()})
test('old polling success cannot repopulate next question or identity',async()=>{for(const identity of [false,true]){const delayed=deferred();const {flow,session,timers}=setup({snapshot:()=>delayed.promise});await flow.start('旧问题');const poll=timers.shift()();if(identity)session.clear();else flow.reset();delayed.resolve(sample('complete'));await poll;assert.equal(flow.state.snapshot,null);assert.equal(flow.state.ticket,null);flow.dispose()}})
test('snapshot identity and version conflicts are rejected without inventing task failure',async()=>{for(const bad of [{...sample('complete'),taskId:'33333333-3333-4333-8333-333333333333'},{...sample('complete'),version:0}]){const {flow,timers}=setup({snapshot:async()=>bad});await flow.start('问题');await timers.shift()();assert.equal(flow.state.snapshot,null);assert.equal(flow.state.ticket.taskId,ID);assert.match(flow.state.error,/查询/);flow.dispose()}})
test('HTTP version conflict preserves snapshot and asks for fresh query',async()=>{const {flow,timers}=setup({snapshot:async()=>sample('partial-and-clarification'),message:async()=>{throw{status:409}}});await flow.start('问题');await timers.shift()();await flow.clarify('A');assert.equal(flow.state.snapshot.taskStatus,'WAITING_USER');assert.match(flow.state.error,/更新/);flow.dispose()})
test('late original and dispose cannot retain old identity content',async()=>{const delayed=deferred();const {flow,session,timers}=setup({original:()=>delayed.promise});await flow.start('问题');await timers.shift()();const pending=flow.openOriginal(ID);session.clear();delayed.resolve({contextText:'旧正文'});await pending;assert.equal(flow.state.original,null);flow.dispose()})

test('a follow-up starts a fresh request, recovering only by its key when the acknowledgement is missing', async () => {
  const child = '33333333-3333-4333-8333-333333333333'
  const posts = [], lookups = []
  const history = { list: () => [{ taskId: ID }], remember() {} }
  const { flow } = setup({
    async create(...args) { posts.push(args); throw { code: 'NETWORK_UNAVAILABLE' } },
    async lookup(...args) { lookups.push(args); return { ...ticket, taskId: child } }
  }, history)
  await flow.restoreLatest()
  await flow.start('不属于本题', { parentTaskId: child })
  assert.equal(posts.length, 0)
  await flow.start('那补考呢？', { parentTaskId: ID })
  assert.deepEqual(flow.state.pending, { action: 'CREATE', clientRequestId: ID })
  await flow.start('重复点击', { parentTaskId: ID })
  await flow.recover()
  assert.deepEqual(posts, [['那补考呢？', ID, { parentTaskId: ID }]])
  assert.deepEqual(lookups, [['CREATE', ID]])
  assert.equal(flow.state.ticket.taskId, child)
  assert.equal(flow.state.snapshot, null)
  flow.dispose()
})

test('an expired parent never downgrades silently to an independent submission', async () => {
  for (const status of [404, 409]) {
    const posts = []
    const { flow, timers } = setup({
      async create(q, key, options) {
        posts.push(options)
        if (options?.parentTaskId) throw { status }
        return ticket
      }
    })
    await flow.start('第一题')
    await timers.shift()()
    await flow.start('追问', { parentTaskId: ID })
    assert.deepEqual(posts, [undefined, { parentTaskId: ID }])
    assert.equal(flow.state.pending, null)
    assert.match(flow.state.error, /上一题.*独立查证/)
    flow.dispose()
  }
})

test('snapshot qualification rejection retracts cached answer and original without retrying POST',async()=>{
  let withdrawn=false
  const {flow,timers,calls}=setup({snapshot:async()=>{if(withdrawn)throw{status:409};return sample('complete')}})
  await flow.start('问题');await timers.shift()();flow.state.original={contextText:'旧正文'}
  withdrawn=true;await flow.refresh()
  assert.equal(flow.state.snapshot,null);assert.equal(flow.state.original,null);assert.equal(flow.state.ticket,null)
  assert.match(flow.state.error,/撤回/);assert.equal(calls.length,1);flow.dispose()
})

test('abandoning an unknown receipt unlocks a new question while the original request stays queryable',async()=>{
  const session=createControlledSession();session.state.actor={userId:ID,role:'USER',authRevision:0}
  const posts=[];const lookups=[];let attempts=0
  const client={cancelResults(){},create:async(q,key)=>{posts.push(key);if(++attempts===1)throw{code:'NETWORK_UNAVAILABLE'};return ticket},snapshot:async()=>sample('complete'),lookup:async(action,key)=>{lookups.push(key);throw{code:'NETWORK_UNAVAILABLE'}}}
  let n=0;const flow=createRuleTaskWorkflow({client,session,keyFactory:()=>`k${++n}`,schedule:fn=>0,unschedule(){},now:()=>0})
  await flow.start('原始问题')
  assert.equal(flow.state.pending.action,'CREATE');assert.equal(flow.state.ticket,null)
  await flow.start('受理未知期间的新问题');assert.equal(posts.length,1)
  flow.abandonPending()
  assert.equal(flow.state.pending,null);assert.equal(flow.state.abandonedRequest.clientRequestId,'k1')
  await flow.recover();assert.equal(lookups.length,1);assert.equal(flow.state.abandonedRequest.clientRequestId,'k1');assert.equal(flow.state.ticket,null)
  await flow.start('新问题')
  assert.equal(posts.length,2);assert.equal(posts[1],'k2');assert.equal(flow.state.abandonedRequest,null);assert.equal(flow.state.ticket.taskId,ID)
  flow.dispose()
})

test('original network failure reports only to the original panel and a retry succeeds',async()=>{
  const session=createControlledSession();session.state.actor={userId:ID,role:'USER',authRevision:0}
  let fail=true;const reads=[];const timers=[]
  const client={cancelResults(){},create:async()=>ticket,snapshot:async()=>sample('complete'),original:async(task,token)=>{reads.push(token);if(fail){fail=false;throw{code:'NETWORK_UNAVAILABLE'}}return{contextText:'合成正文'}}}
  const flow=createRuleTaskWorkflow({client,session,keyFactory:()=>ID,schedule:fn=>{timers.push(fn);return timers.length},unschedule(){},now:()=>0})
  await flow.start('问题');await timers.shift()()
  const token=sample('complete').result.evidence[0].originalToken
  await flow.openOriginal(token)
  assert.equal(flow.state.error,'');assert.match(flow.state.originalError,/原文/);assert.equal(flow.state.originalToken,token)
  await flow.openOriginal(flow.state.originalToken)
  assert.equal(flow.state.original.contextText,'合成正文');assert.equal(flow.state.originalError,'');assert.equal(reads.length,2)
  flow.dispose()
})

test('original eligibility conflict still withdraws cached display (protection unchanged)',async()=>{
  const {flow,timers}=setup({original:async()=>{throw{status:409}}})
  await flow.start('问题');await timers.shift()()
  const token=sample('complete').result.evidence[0].originalToken
  await flow.openOriginal(token)
  assert.equal(flow.state.evidenceUnavailable,true);assert.match(flow.state.error,/重新查证/);assert.equal(flow.state.originalError,'')
  flow.dispose()
})

test('evidence change preserves the original question for one-click recheck',async()=>{
  const {flow,timers,calls}=setup({snapshot:async()=>{throw{status:409}}})
  await flow.start('原始问题');await timers.shift()()
  assert.equal(flow.state.evidenceUnavailable,true);assert.equal(flow.state.question,'');assert.equal(flow.state.lastQuestion,'原始问题');assert.equal(calls.length,1)
  flow.dispose()
})

test('closing the panel, resetting or changing identity invalidates an in-flight original', async () => {
  for (const dismiss of [
    flow => flow.closeOriginal(),
    flow => flow.reset(),
    (flow, session) => session.clear('IDENTITY_CHANGED_ELSEWHERE')
  ]) {
    const response = deferred()
    const { flow, session, timers } = setup({ original: () => response.promise })
    await flow.start('第一题')
    await timers.shift()()
    const token = flow.state.snapshot.result.evidence[0].originalToken
    const request = flow.openOriginal(token)
    assert.equal(flow.state.originalToken, token)
    assert.equal(flow.state.originalBusy, true)
    dismiss(flow, session)
    assert.equal(flow.state.originalToken, null)
    assert.equal(flow.state.originalBusy, false)
    response.resolve({ contextText: '旧原文' })
    await request
    assert.equal(flow.state.original, null)
    assert.equal(flow.state.originalToken, null)
    flow.dispose()
  }
})

test('resuming another task closes the original before snapshot arrival and ignores a late rejection', async () => {
  const other = '33333333-3333-4333-8333-333333333333'
  const original = deferred()
  const restored = deferred()
  const history = { list: () => [{ taskId: other }], remember() {} }
  const { flow, timers } = setup({
    snapshot: async task => task === other ? restored.promise : sample('complete'),
    original: () => original.promise
  }, history)
  await flow.start('第一题')
  await timers.shift()()
  const request = flow.openOriginal(flow.state.snapshot.result.evidence[0].originalToken)
  const resume = flow.resume(other)
  assert.equal(flow.state.originalToken, null)
  assert.equal(flow.state.originalBusy, false)
  restored.resolve({ ...sample('complete'), taskId: other })
  await resume
  original.reject({ status: 409 })
  await request
  assert.equal(flow.state.snapshot.taskId, other)
  assert.equal(flow.state.original, null)
  assert.equal(flow.state.originalToken, null)
  assert.equal(flow.state.evidenceUnavailable, false)
  assert.equal(flow.state.error, '')
  flow.dispose()
})

test('snapshot or original 404/409 immediately drops the panel token', async () => {
  for (const status of [404, 409]) {
    for (const endpoint of ['snapshot', 'original']) {
      let withdrawn = false
      const pending = deferred()
      const { flow, timers } = setup({
        snapshot: async () => {
          if (withdrawn) throw { status }
          return sample('complete')
        },
        original: () => pending.promise
      })
      await flow.start('第一题')
      await timers.shift()()
      const request = flow.openOriginal(flow.state.snapshot.result.evidence[0].originalToken)
      assert.ok(flow.state.originalToken)
      if (endpoint === 'snapshot') {
        withdrawn = true
        await flow.refresh()
        pending.resolve({ contextText: '旧原文' })
      } else {
        pending.reject({ status })
      }
      await request
      assert.equal(flow.state.originalToken, null)
      assert.equal(flow.state.original, null)
      assert.equal(flow.state.originalBusy, false)
      assert.equal(flow.state.evidenceUnavailable, true)
      flow.dispose()
    }
  }
})

test('same-task original selection uses the latest evidence even if an earlier read returns last', async () => {
  const snapshot = sample('complete')
  const first = snapshot.result.evidence[0]
  const second = { ...first, id: 'e2', originalToken: '55555555-5555-4555-8555-555555555555' }
  snapshot.result.evidence.push(second)
  snapshot.result.evidenceRelations.push({
    ...snapshot.result.evidenceRelations[0], evidenceId: second.id
  })
  const earlier = deferred()
  const latest = { contextText: '第二条原文' }
  const { flow, timers } = setup({
    snapshot: async () => snapshot,
    original: async (_task, token) => token === first.originalToken ? earlier.promise : latest
  })
  await flow.start('同一题的两条依据')
  await timers.shift()()
  const pending = flow.openOriginal(first.originalToken)
  await flow.openOriginal(second.originalToken)
  earlier.resolve({ contextText: '第一条迟到的原文' })
  await pending
  assert.equal(flow.state.originalToken, second.originalToken)
  assert.deepEqual(flow.state.original, latest)
  assert.equal(flow.state.originalBusy, false)
  flow.dispose()
})

test('feedback transport requires runId without client traceId and aligns stored duplicate receipt', async () => {
  const session = createControlledSession()
  session.csrf = { headerName: 'X-CSRF-TOKEN', token: 'test' }
  const receipt = { accepted: true, duplicate: false, traceId: 'trace-abcdefgh', rating: 'HELPFUL', reason: null }
  assert.equal(validateAnswerFeedbackReceipt(receipt), receipt)
  let reply = receipt
  const seen = []
  const client = createRuleTaskClient({
    session,
    fetchImpl: async (url, options) => {
      seen.push([url, options])
      return { ok: true, status: 201, json: async () => reply }
    }
  })
  assert.deepEqual(await client.feedback(ID, { runId: ID, rating: 'HELPFUL' }), receipt)
  assert.match(seen[0][0], new RegExp(`/tasks/${ID}/feedback$`))
  assert.deepEqual(JSON.parse(seen[0][1].body), { runId: ID, rating: 'HELPFUL' })
  await assert.rejects(() => client.feedback(ID, { rating: 'HELPFUL' }), error => error.code === 'INVALID_TASK_REQUEST')
  await assert.rejects(() => client.feedback(ID, { runId: ID, traceId: 'trace-abcdefgh', rating: 'HELPFUL' }), error => error.code === 'INVALID_TASK_REQUEST')
  await assert.rejects(() => client.feedback(ID, { runId: ID, rating: 'INACCURATE' }), error => error.code === 'INVALID_TASK_REQUEST')
  await assert.rejects(() => client.feedback(ID, { runId: ID, rating: 'HELPFUL', reason: 'OTHER' }), error => error.code === 'INVALID_TASK_REQUEST')
  for (const bad of [
    { ...receipt, accepted: 'yes' },
    { ...receipt, traceId: 'short' },
    { ...receipt, reason: 'OTHER' },
    { ...receipt, rating: 'INACCURATE', reason: null },
    { ...receipt, extra: true }
  ]) {
    reply = bad
    await assert.rejects(() => client.feedback(ID, { runId: ID, rating: 'HELPFUL' }), error => error.code === 'BAD_RESPONSE')
  }
})

test('terminal feedback submits runId without client traceId, aligns duplicate stored rating, and clears on reset/identity change', async () => {
  const sent = []
  let duplicateStoredReply = false
  const { flow, session, timers } = setup({
    feedback: async (task, body) => {
      sent.push([task, body])
      if (duplicateStoredReply) {
        return { accepted: true, duplicate: true, traceId: 'trace-stored-run', rating: 'HELPFUL', reason: null }
      }
      return { accepted: true, duplicate: false, traceId: 'trace-stored-run', rating: body.rating, reason: body.reason ?? null }
    }
  })
  await flow.start('问题')
  await timers.shift()()
  await flow.submitFeedback('HELPFUL')
  assert.deepEqual(sent, [[ID, { runId: sample('complete').runId, rating: 'HELPFUL' }]])
  assert.equal(flow.state.feedbackStatus, 'submitted')
  assert.equal(flow.state.feedbackRating, 'HELPFUL')
  await flow.submitFeedback('HELPFUL')
  assert.equal(sent.length, 1)
  flow.reset()
  assert.equal(flow.state.feedbackStatus, 'idle')
  assert.equal(flow.state.feedbackRating, '')
  assert.equal(flow.state.feedbackReason, '')
  assert.equal(flow.state.feedbackError, '')

  duplicateStoredReply = true
  await flow.start('问题')
  await timers.shift()()
  await flow.submitFeedback('INACCURATE', 'OTHER')
  assert.equal(flow.state.feedbackStatus, 'submitted')
  // 服务端重复幂等回传首次已保存的 HELPFUL 时，前端显示必须同步收口为已保存评价而非误显报错。
  assert.equal(flow.state.feedbackRating, 'HELPFUL')
  assert.equal(flow.state.feedbackReason, '')
  session.clear('AUTH_EXPIRED')
  assert.equal(flow.state.feedbackStatus, 'idle')
  flow.dispose()
})

test('a completed clarification turn cannot be rated before the final answer', async () => {
  const sent = []
  const { flow, timers } = setup({
    snapshot: async () => sample('partial-and-clarification'),
    feedback: async (...args) => sent.push(args)
  })
  await flow.start('问题')
  await timers.shift()()
  assert.equal(flow.state.snapshot.terminated, true)
  assert.equal(flow.state.snapshot.taskStatus, 'WAITING_USER')
  await flow.submitFeedback('INACCURATE', 'OTHER')
  assert.equal(sent.length, 0)
  assert.equal(flow.state.feedbackStatus, 'idle')
  flow.dispose()
})

test('inaccurate feedback rejects free-form reasons and a failed submit stays retryable', async () => {
  let fail = true
  const sent = []
  const { flow, timers } = setup({
    feedback: async (task, body) => {
      sent.push(body)
      if (fail) {
        fail = false
        throw { status: 503 }
      }
      return { accepted: true, duplicate: false, traceId: 'trace-abcdefgh', rating: body.rating, reason: body.reason }
    }
  })
  await flow.start('问题')
  await timers.shift()()
  await flow.submitFeedback('INACCURATE')
  await flow.submitFeedback('INACCURATE', 'FREE_TEXT')
  assert.equal(sent.length, 0)
  assert.match(flow.state.feedbackError, /有效的反馈选项/)
  await flow.submitFeedback('INACCURATE', 'TABLE_NUMBER_ERROR')
  assert.equal(flow.state.feedbackStatus, 'error')
  assert.equal(flow.state.feedbackError, '反馈暂未提交，请稍后重试。')
  await flow.submitFeedback('INACCURATE', 'TABLE_NUMBER_ERROR')
  assert.equal(flow.state.feedbackStatus, 'submitted')
  assert.equal(flow.state.feedbackRating, 'INACCURATE')
  assert.equal(flow.state.feedbackReason, 'TABLE_NUMBER_ERROR')
  assert.equal(sent.length, 2)
  assert.deepEqual(sent[1], { runId: sample('complete').runId, rating: 'INACCURATE', reason: 'TABLE_NUMBER_ERROR' })
  flow.dispose()
})

test('HTTP 429 quota, rate limit and capacity codes map to explicit Chinese messages without locking submissions', async () => {
  assert.equal(ruleTaskErrorMessage({ code: 'ACTOR_DAILY_QUOTA_EXCEEDED', status: 429 }), '今日提问次数已达上限，请明天再试。')
  assert.equal(ruleTaskErrorMessage({ code: 'TASK_RATE_LIMITED', status: 429 }), '提交过于频繁，请稍后再试。')
  assert.equal(ruleTaskErrorMessage({ code: 'TASK_CAPACITY', status: 429 }), '当前查证排队较多，请稍后再试。')
  assert.equal(ruleTaskErrorMessage({ code: 'HTTP_429', status: 429 }), '提交过于频繁，请稍后再试。')

  const cases = [
    {
      status: 429,
      body: { code: 'ACTOR_DAILY_QUOTA_EXCEEDED', message: '今日查证任务配额已达上限，请明日再试。' },
      expectedCode: 'ACTOR_DAILY_QUOTA_EXCEEDED',
      expectedMessage: '今日提问次数已达上限，请明天再试。'
    },
    {
      status: 429,
      body: { code: 'TASK_RATE_LIMITED', message: '提交查证任务过于频繁，请稍后再试。' },
      expectedCode: 'TASK_RATE_LIMITED',
      expectedMessage: '提交过于频繁，请稍后再试。'
    },
    {
      status: 429,
      body: { code: 'TASK_CAPACITY', message: '请求未获确认，请根据任务状态继续操作。' },
      expectedCode: 'TASK_CAPACITY',
      expectedMessage: '当前查证排队较多，请稍后再试。'
    },
    {
      status: 429,
      body: {},
      expectedCode: 'HTTP_429',
      expectedMessage: '提交过于频繁，请稍后再试。'
    }
  ]

  for (const row of cases) {
    const session = createControlledSession()
    session.state.actor = { userId: ID, role: 'USER', authRevision: 0 }
    session.csrf = { headerName: 'X-CSRF-TOKEN', token: 'csrf-429' }
    let attempts = 0
    const client = createRuleTaskClient({
      session,
      fetchImpl: async () => {
        attempts++
        if (attempts <= 2) {
          return new Response(JSON.stringify(row.body), {
            status: row.status,
            headers: { 'Content-Type': 'application/json' }
          })
        }
        return new Response(JSON.stringify(ticket), {
          status: 202,
          headers: { 'Content-Type': 'application/json' }
        })
      }
    })

    await assert.rejects(
      () => client.create('直接调用配额检查', ID),
      error => error.code === row.expectedCode && error.status === 429
    )

    const timers = []
    const flow = createRuleTaskWorkflow({
      client,
      session,
      history: { list: () => [], remember() {}, forget() {}, clear() {} },
      keyFactory: () => ID,
      schedule: fn => { timers.push(fn); return timers.length },
      unschedule() {},
      now: () => 0
    })

    await flow.start('选修课没过怎么办？')
    assert.equal(flow.state.pending, null)
    assert.equal(flow.state.ticket, null)
    assert.equal(flow.state.busy, false)
    assert.equal(flow.state.error, row.expectedMessage)

    await flow.start('稍后重新提交')
    assert.equal(flow.state.error, '')
    assert.equal(flow.state.ticket.taskId, ID)
    flow.dispose()
  }
})

test('401, 403, 409, 422 and 503 task errors keep existing recovery and auth semantics', async () => {
  for (const row of [
    { status: 403, code: 'ROLE_DENIED', expected: '请求未获确认，请保留任务并稍后查询。', keepsPending: false },
    { status: 409, code: 'TASK_CONFLICT', expected: '任务版本或条件已更新，请继续查询最新状态。', keepsPending: false },
    { status: 422, code: 'NEW_TASK_REQUIRED', expected: '补充未获确认，请只回答本轮必要条件。', keepsPending: false },
    { status: 503, code: 'TASK_SERVICE_UNAVAILABLE', expected: '请求未获确认，请保留任务并稍后查询。', keepsPending: true }
  ]) {
    const session = createControlledSession()
    session.state.actor = { userId: ID, role: 'USER', authRevision: 0 }
    session.csrf = { headerName: 'X-CSRF-TOKEN', token: 'csrf-other' }
    const client = createRuleTaskClient({
      session,
      fetchImpl: async () => new Response(JSON.stringify({ code: row.code, message: '请求未获确认' }), {
        status: row.status,
        headers: { 'Content-Type': 'application/json' }
      })
    })
    const flow = createRuleTaskWorkflow({
      client,
      session,
      history: { list: () => [], remember() {}, forget() {}, clear() {} },
      keyFactory: () => ID,
      schedule: () => 1,
      unschedule() {},
      now: () => 0
    })
    await flow.start('回归检查问题')
    if (row.keepsPending) {
      assert.equal(flow.state.pending?.clientRequestId, ID)
    } else {
      assert.equal(flow.state.pending, null)
    }
    assert.equal(flow.state.error, row.expected)
    flow.dispose()
  }

  const expiredSession = createControlledSession()
  expiredSession.state.actor = { userId: ID, role: 'USER', authRevision: 0 }
  expiredSession.csrf = { headerName: 'X-CSRF-TOKEN', token: 'csrf-401' }
  const client401 = createRuleTaskClient({
    session: expiredSession,
    fetchImpl: async () => new Response(JSON.stringify({ code: 'AUTH_REVOKED' }), { status: 401 })
  })
  const flow401 = createRuleTaskWorkflow({
    client: client401,
    session: expiredSession,
    history: { list: () => [], remember() {}, forget() {}, clear() {} },
    keyFactory: () => ID,
    schedule: () => 1,
    unschedule() {},
    now: () => 0
  })
  await flow401.start('登录失效测试')
  assert.equal(expiredSession.state.actor, null)
  assert.equal(expiredSession.state.reason, 'AUTH_EXPIRED')
  assert.equal(flow401.state.error, '')
  flow401.dispose()
})

