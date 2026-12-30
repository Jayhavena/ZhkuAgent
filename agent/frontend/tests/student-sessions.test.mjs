import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRuleTaskWorkflow } from '../src/state/rule-task-workflow.js'
import { createControlledSession } from '../src/state/controlled-session.js'
import { createRuleTaskClient, attachAcceptedSessionId, acceptedSessionId, attachSnapshotSessionId, snapshotSessionId } from '../src/api/rule-task.js'

const userA = '22222222-2222-4222-8222-222222222222'
const s1 = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const s2 = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const t1 = '11111111-1111-4111-8111-111111111111'
const run1 = '33333333-3333-4333-8333-333333333333'
const turn1 = '44444444-4444-4444-8444-444444444444'
const fixtures = JSON.parse(await readFile(new URL('../../../knowledge/src/test/resources/ruleagent/contract-v3-fixtures.json', import.meta.url), 'utf8'))
const completeSnap = (taskId = t1) => {
  const s = structuredClone(fixtures.snapshots.find(x => x.name === 'complete').value)
  s.taskId = taskId
  s.turnId = turn1
  s.runId = run1
  s.result.originatingRunId = run1
  return s
}
const summary = (sessionId, title, version = 0, itemCount = 1) => ({
  sessionId,
  title,
  userRenamed: false,
  version,
  itemCount,
  lastActivityAt: '2026-12-01T00:00:00Z',
  createdAt: '2026-12-01T00:00:00Z',
  updatedAt: '2026-12-01T00:00:00Z',
})

function fakeHistory() {
  return { list: () => [], remember() {}, forget() {}, clear() {} }
}

function fakeSession(actor = { userId: userA, role: 'USER' }) {
  const session = createControlledSession()
  session.state.actor = actor
  return session
}

test('loadSessions supports more than 5 sessions and cursor pagination without dropping entries', async () => {
  const session = fakeSession()
  const calls = []
  const page1 = Array.from({ length: 6 }, (_, i) =>
    summary(`00000000-0000-4000-8000-${String(i + 1).padStart(12, '0')}`, `问题 ${i + 1}`))
  const page2 = [summary(`00000000-0000-4000-8000-000000000007`, '问题 7')]
  const client = {
    cancelResults() {},
    async listSessions({ cursor }) {
      calls.push(cursor)
      return cursor ? { sessions: page2, nextCursor: null } : { sessions: page1, nextCursor: 'cursor-1' }
    },
  }
  const flow = createRuleTaskWorkflow({ client, session, history: fakeHistory() })
  try {
    await flow.loadSessions()
    assert.equal(flow.state.sessionsEnabled, true)
    assert.equal(flow.state.sessions.length, 6)
    assert.equal(flow.state.sessionsNextCursor, 'cursor-1')
    await flow.loadSessions({ append: true })
    assert.equal(flow.state.sessions.length, 7)
    assert.equal(flow.state.sessionsNextCursor, null)
    assert.deepEqual(calls, [null, 'cursor-1'])
  } finally {
    flow.dispose()
  }
})

test('openSession reads valid archived items via sessionOriginal and withdraws immediately on 409', async () => {
  const session = fakeSession()
  const snap = completeSnap(t1)
  const evidence = snap.result.evidence[0]
  let originalCalls = 0
  let shouldExpire = false
  const client = {
    cancelResults() {},
    async getSession() {
      return {
        ...summary(s1, '重修规定'),
        items: [{
          taskId: t1,
          turnId: turn1,
          runId: run1,
          snapshotVersion: snap.version,
          question: '公选课挂科能重修吗？',
          status: 'RESOLVED',
          liveResumable: false,
          evidenceState: 'VALID',
          evidenceReason: null,
          clarificationExpired: false,
          clarificationQuestion: null,
          snapshot: snap,
          createdAt: '2026-12-01T00:00:00Z',
          updatedAt: '2026-12-01T00:00:00Z',
          expiresAt: '2026-12-01T00:15:00Z',
        }],
      }
    },
    async sessionOriginal(sid, tid, token) {
      originalCalls++
      assert.equal(sid, s1)
      assert.equal(tid, t1)
      assert.equal(token, evidence.originalToken)
      if (shouldExpire) throw { status: 409 }
      return { citationId: evidence.id }
    },
  }
  const flow = createRuleTaskWorkflow({ client, session, history: fakeHistory() })
  try {
    await flow.openSession(s1)
    assert.equal(flow.state.historyReadOnly, true)
    assert.equal(flow.state.historyEvidenceState, 'VALID')
    assert.equal(flow.state.snapshot.taskId, t1)
    await flow.openOriginal(evidence.originalToken)
    assert.equal(originalCalls, 1)
    assert.deepEqual(flow.state.original, { citationId: evidence.id })

    shouldExpire = true
    await flow.openOriginal(evidence.originalToken)
    assert.equal(originalCalls, 2)
    assert.equal(flow.state.evidenceUnavailable, true)
    assert.equal(flow.state.historyEvidenceState, 'INVALIDATED')
    assert.equal(flow.state.original, null)
  } finally {
    flow.dispose()
  }
})

test('openSession suppresses invalidated snapshot and handles expired clarification honestly', async () => {
  const session = fakeSession()
  let mode = 'invalidated'
  const client = {
    cancelResults() {},
    async getSession() {
      return {
        ...summary(s1, '旧回答'),
        items: [{
          taskId: t1,
          turnId: turn1,
          runId: run1,
          snapshotVersion: 2,
          question: '旧条款问题',
          status: mode === 'invalidated' ? 'RESOLVED' : 'WAITING_USER',
          liveResumable: false,
          evidenceState: mode === 'invalidated' ? 'INVALIDATED' : 'NOT_APPLICABLE',
          evidenceReason: mode === 'invalidated' ? 'EVIDENCE_VERSION_CHANGED' : null,
          clarificationExpired: mode !== 'invalidated',
          clarificationQuestion: mode !== 'invalidated' ? '请选择年级' : null,
          snapshot: null,
          createdAt: '2026-12-01T00:00:00Z',
          updatedAt: '2026-12-01T00:00:00Z',
          expiresAt: '2026-12-01T00:15:00Z',
        }],
      }
    },
  }
  const flow = createRuleTaskWorkflow({ client, session, history: fakeHistory() })
  try {
    await flow.openSession(s1)
    assert.equal(flow.state.evidenceUnavailable, true)
    assert.equal(flow.state.snapshot, null)
    assert.equal(flow.state.historyEvidenceState, 'INVALIDATED')

    mode = 'clarify-expired'
    await flow.openSession(s1)
    assert.equal(flow.state.historyClarificationExpired, true)
    assert.equal(flow.state.historyClarificationQuestion, '请选择年级')
    assert.equal(flow.state.snapshot, null)
    assert.equal(flow.state.ticket, null)
  } finally {
    flow.dispose()
  }
})

test('renameSession uses CAS expectedVersion, reloads on 409, and deleteSession clears active view', async () => {
  const session = fakeSession()
  let conflictOnce = true
  const client = {
    cancelResults() {},
    async listSessions() {
      return { sessions: [summary(s1, '远端新标题', 3), summary(s2, '另一会话', 0)], nextCursor: null }
    },
    async renameSession(id, title, expectedVersion) {
      if (conflictOnce) {
        conflictOnce = false
        assert.equal(expectedVersion, 0)
        throw { status: 409 }
      }
      assert.equal(expectedVersion, 3)
      return { ...summary(id, title, 4), userRenamed: true }
    },
    async deleteSession(id) {
      assert.equal(id, s1)
    },
  }
  const flow = createRuleTaskWorkflow({ client, session, history: fakeHistory() })
  try {
    await flow.loadSessions()
    assert.equal(await flow.renameSession(s1, '我的命名'), false)
    assert.equal(flow.state.sessions[0].version, 3)
    assert.equal(await flow.renameSession(s1, '我的命名'), true)
    assert.equal(flow.state.sessions[0].title, '我的命名')

    flow.state.activeSessionId = s1
    assert.equal(await flow.deleteSession(s1), true)
    assert.equal(flow.state.activeSessionId, null)
    assert.deepEqual(flow.state.sessions.map(x => x.sessionId), [s2])
  } finally {
    flow.dispose()
  }
})

test('identity change clears all persistent sessions synchronously and rejects stale responses', async () => {
  const session = fakeSession()
  let resolveList
  const client = {
    cancelResults() {},
    listSessions: () => new Promise(r => { resolveList = r }),
  }
  const flow = createRuleTaskWorkflow({ client, session, history: fakeHistory() })
  try {
    flow.state.sessions = [summary(s1, '隐私记录')]
    flow.state.activeSessionId = s1
    flow.state.historyReadOnly = true
    const inflight = flow.loadSessions()
    session.clear('LOGOUT')
    assert.deepEqual(flow.state.sessions, [])
    assert.equal(flow.state.activeSessionId, null)
    assert.equal(flow.state.historyReadOnly, false)
    resolveList({ sessions: [summary(s2, '迟到隐私记录')], nextCursor: null })
    await inflight
    assert.deepEqual(flow.state.sessions, [])
  } finally {
    flow.dispose()
  }
})

test('ruleTaskClient reads X-Zhku-Session-Id header on create and CREATE lookup while preserving strict 5-field Accepted JSON', async () => {
  const session = fakeSession()
  session.csrf = { headerName: 'X-CSRF-TOKEN', token: 'csrf-tok' }
  const acceptedBody = { taskId: t1, turnId: turn1, runId: run1, version: 1, duplicate: false }
  const fakeFetch = async (url) => new Response(JSON.stringify(acceptedBody), {
    status: url.includes('/requests/') ? 200 : 202,
    headers: { 'Content-Type': 'application/json', 'X-Zhku-Session-Id': s1 },
  })
  const client = createRuleTaskClient({ session, fetchImpl: fakeFetch })
  const created = await client.create('问题一', t1)
  assert.deepEqual(Object.keys(created).sort(), ['duplicate', 'runId', 'taskId', 'turnId', 'version'])
  assert.equal(acceptedSessionId(created), s1)

  const lookedUp = await client.lookup('CREATE', t1)
  assert.deepEqual(Object.keys(lookedUp).sort(), ['duplicate', 'runId', 'taskId', 'turnId', 'version'])
  assert.equal(acceptedSessionId(lookedUp), s1)
})

test('explicit follow-up reuses server-bound sessionId and newSession creates an independent session without guessing from list', async () => {
  const session = fakeSession()
  const t2 = '55555555-5555-4555-8555-555555555555'
  const t3 = '66666666-6666-4666-8666-666666666666'
  const sentCreates = []
  let seq = 0
  const timers = []
  const client = {
    cancelResults() {},
    async listSessions() {
      // 故意返回不同的 s2 作为列表首项，验证前端绝不按列表最新项猜测 sessionId。
      return { sessions: [summary(s2, '无关旧会话')], nextCursor: null }
    },
    async create(question, clientRequestId, options) {
      sentCreates.push({ question, clientRequestId, options })
      seq++
      const taskId = seq === 1 ? t1 : seq === 2 ? t2 : t3
      const sid = seq <= 2 ? s1 : s2
      return attachAcceptedSessionId({ taskId, turnId: turn1, runId: run1, version: 1, duplicate: false }, sid)
    },
    async snapshot(taskId) {
      return completeSnap(taskId)
    },
  }
  const flow = createRuleTaskWorkflow({
    client, session, history: fakeHistory(),
    schedule: fn => { timers.push(fn); return timers.length },
    unschedule() {},
  })
  try {
    await flow.start('首次提问')
    assert.equal(flow.state.activeSessionId, s1)
    assert.equal(sentCreates[0].options?.sessionId, undefined)
    await timers.shift()()

    await flow.start('明确追问', { parentTaskId: t1 })
    assert.equal(sentCreates[1].options?.sessionId, s1)
    assert.equal(sentCreates[1].options?.parentTaskId, t1)
    assert.equal(flow.state.activeSessionId, s1)
    await timers.shift()()

    flow.newSession()
    assert.equal(flow.state.activeSessionId, null)
    await flow.start('主动新聊天')
    assert.equal(sentCreates[2].options?.sessionId, undefined)
    assert.equal(flow.state.activeSessionId, s2)
  } finally {
    flow.dispose()
  }
})

test('uncertain 503 preserves clientRequestId and original params, queries first, does at most one bounded same-key retry, and refuses retry when expired', async () => {
  const session = fakeSession()
  let clockMs = 1000
  const calls = []
  let createAttempt = 0
  const client = {
    cancelResults() {},
    async create(question, clientRequestId, options) {
      createAttempt++
      calls.push({ kind: 'create', question, clientRequestId, options })
      if (createAttempt === 1) throw { status: 503, code: 'TASK_SERVICE_UNAVAILABLE' }
      return attachAcceptedSessionId({ taskId: t1, turnId: turn1, runId: run1, version: 1, duplicate: false }, s1)
    },
    async lookup(action, key) {
      calls.push({ kind: 'lookup', action, key })
      throw { status: 404, code: 'TASK_NOT_AVAILABLE' }
    },
  }
  const flow = createRuleTaskWorkflow({
    client, session, history: fakeHistory(),
    keyFactory: () => t1,
    now: () => clockMs,
    schedule: () => 1,
    unschedule() {},
  })
  try {
    await flow.start('不确定503问题', { cohort: '2025' })
    assert.deepEqual(flow.state.pending, { action: 'CREATE', clientRequestId: t1 })
    await flow.recover()
    assert.deepEqual(calls.map(c => c.kind), ['create', 'lookup', 'create'])
    assert.equal(calls[2].clientRequestId, t1)
    assert.equal(calls[2].options?.cohort, '2025')
    assert.equal(flow.state.activeSessionId, s1)
    assert.equal(flow.state.pending, null)
  } finally {
    flow.dispose()
  }

  // 超过 15 分钟过期后不得静默重发。
  const callsExpired = []
  const flow2 = createRuleTaskWorkflow({
    client: {
      cancelResults() {},
      async create() { callsExpired.push('create'); throw { status: 503, code: 'TASK_SERVICE_UNAVAILABLE' } },
      async lookup() { callsExpired.push('lookup'); throw { status: 404 } },
    },
    session, history: fakeHistory(),
    keyFactory: () => t1,
    now: () => clockMs,
    schedule: () => 1,
    unschedule() {},
  })
  try {
    await flow2.start('超时测试')
    assert.equal(flow2.state.pending?.clientRequestId, t1)
    clockMs += 900001
    await flow2.recover()
    assert.deepEqual(callsExpired, ['create'])
    assert.equal(flow2.state.pending, null)
  } finally {
    flow2.dispose()
  }
})

test('resume binds authoritative snapshot X-Zhku-Session-Id header, refresh does not overwrite it, and missing binding blocks persistent follow-up', async () => {
  const session = fakeSession()
  const snap = completeSnap(t1)
  const fakeFetch = async () => new Response(JSON.stringify(snap), {
    status: 200,
    headers: { 'Content-Type': 'application/json', 'X-Zhku-Session-Id': s1 },
  })
  const realClient = createRuleTaskClient({ session, fetchImpl: fakeFetch })
  const fetched = await realClient.snapshot(t1)
  assert.equal(snapshotSessionId(fetched), s1)
  assert.equal(Object.hasOwn(fetched, 'sessionId'), false)

  // 1) resume 清空陈旧 activeSessionId，仅绑定快照响应头的真实 s1，后续追问沿用 s1；正常轮询不覆盖当前会话。
  const sentCreates = []
  let pollReturnSession = s2
  const client = {
    cancelResults() {},
    async listSessions() { return { sessions: [summary(s2, '列表首项')], nextCursor: null } },
    async snapshot(taskId) {
      return attachSnapshotSessionId(completeSnap(taskId), pollReturnSession)
    },
    async create(question, clientRequestId, options) {
      sentCreates.push({ question, clientRequestId, options })
      return attachAcceptedSessionId({ taskId: '55555555-5555-4555-8555-555555555555', turnId: turn1, runId: run1, version: 1, duplicate: false }, s1)
    },
  }
  const history = { list: () => [{ taskId: t1 }], remember() {}, forget() {}, clear() {} }
  const flow = createRuleTaskWorkflow({ client, session, history, schedule: () => 1, unschedule() {} })
  try {
    await flow.loadSessions()
    flow.state.activeSessionId = s2
    pollReturnSession = s1
    await flow.resume(t1)
    assert.equal(flow.state.activeSessionId, s1)
    // 正常 refresh 轮询即使收到不同头也不覆盖当前已绑定的 activeSessionId。
    pollReturnSession = s2
    await flow.refresh()
    assert.equal(flow.state.activeSessionId, s1)
    await flow.start('恢复后明确追问', { parentTaskId: t1 })
    assert.equal(sentCreates.length, 1)
    assert.equal(sentCreates[0].options?.sessionId, s1)
  } finally {
    flow.dispose()
  }

  // 2) 原会话被另一窗口删除 -> resume 快照无 X-Zhku-Session-Id -> 已启用持久会话时拒绝追问并引导独立查证，不自动建替代会话。
  const blockedCreates = []
  const deletedClient = {
    cancelResults() {},
    async listSessions() { return { sessions: [], nextCursor: null } },
    async snapshot(taskId) { return completeSnap(taskId) },
    async create(...args) { blockedCreates.push(args); return { taskId: t1, turnId: turn1, runId: run1, version: 1, duplicate: false } },
  }
  const flowDeleted = createRuleTaskWorkflow({ client: deletedClient, session, history, schedule: () => 1, unschedule() {} })
  try {
    await flowDeleted.loadSessions()
    assert.equal(flowDeleted.state.sessionsEnabled, true)
    await flowDeleted.resume(t1)
    assert.equal(flowDeleted.state.activeSessionId, null)
    await flowDeleted.start('尝试在已删会话上追问', { parentTaskId: t1 })
    assert.equal(blockedCreates.length, 0)
    assert.match(flowDeleted.state.error, /独立查证/)
  } finally {
    flowDeleted.dispose()
  }
})

test('persistent mode is decoupled from list load status: 503/network failure blocks unbound follow-up, allows bound follow-up, and keeps non-persistent entries compatible', async () => {
  const session = fakeSession()
  const t2 = '55555555-5555-4555-8555-555555555555'
  const t3 = '66666666-6666-4666-8666-666666666666'
  const history = { list: () => [{ taskId: t1 }], remember() {}, forget() {}, clear() {} }

  // 1) 列表 503 与断网场景下，原会话已删（GET /tasks/{id} 无 X-Zhku-Session-Id）-> 禁止追问，零创建请求。
  for (const listErr of [{ status: 503, code: 'SERVICE_UNAVAILABLE' }, { code: 'NETWORK_UNAVAILABLE' }]) {
    const creates = []
    const client = {
      cancelResults() {},
      async listSessions() { throw listErr },
      async snapshot(taskId) { return completeSnap(taskId) },
      async create(...args) {
        creates.push(args)
        return attachAcceptedSessionId({ taskId: t2, turnId: turn1, runId: run1, version: 1, duplicate: false }, s2)
      },
    }
    const flow = createRuleTaskWorkflow({ client, session, history, schedule: () => 1, unschedule() {} })
    try {
      assert.equal(flow.state.sessionsEnabled, true)
      assert.equal(flow.state.sessionsLoaded, false)
      await flow.loadSessions()
      assert.equal(flow.state.sessionsEnabled, true)
      assert.equal(flow.state.sessionsLoaded, false)
      assert.ok(flow.state.sessionsError)

      await flow.resume(t1)
      assert.equal(flow.state.activeSessionId, null)
      await flow.start('列表失败且无绑定时追问', { parentTaskId: t1 })
      assert.equal(creates.length, 0)
      assert.match(flow.state.error, /重试|独立查证/)

      // 主动新聊天仍独立正常。
      flow.newSession()
      await flow.start('主动新聊天')
      assert.equal(creates.length, 1)
      assert.equal(creates[0][2]?.sessionId, undefined)
      assert.equal(creates[0][2]?.parentTaskId, undefined)
      assert.equal(flow.state.activeSessionId, s2)
    } finally {
      flow.dispose()
    }
  }

  // 2) 列表 503/断网，但恢复快照带有效权威 X-Zhku-Session-Id -> 连续两次追问正常沿用同一会话。
  const boundCreates = []
  let seq = 0
  const timers = []
  const boundClient = {
    cancelResults() {},
    async listSessions() { throw { status: 503 } },
    async snapshot(taskId) {
      return attachSnapshotSessionId(completeSnap(taskId), s1)
    },
    async create(question, clientRequestId, options) {
      boundCreates.push({ question, clientRequestId, options })
      seq++
      const nextTask = seq === 1 ? t2 : t3
      return attachAcceptedSessionId({ taskId: nextTask, turnId: turn1, runId: run1, version: 1, duplicate: false }, s1)
    },
  }
  const boundFlow = createRuleTaskWorkflow({
    client: boundClient, session, history,
    schedule: fn => { timers.push(fn); return timers.length },
    unschedule() {},
  })
  try {
    await boundFlow.loadSessions()
    assert.equal(boundFlow.state.sessionsEnabled, true)
    assert.equal(boundFlow.state.sessionsLoaded, false)
    await boundFlow.resume(t1)
    assert.equal(boundFlow.state.activeSessionId, s1)

    await boundFlow.start('列表503下追问一', { parentTaskId: t1 })
    assert.equal(boundCreates.length, 1)
    assert.equal(boundCreates[0].options?.sessionId, s1)
    assert.equal(boundCreates[0].options?.parentTaskId, t1)
    await timers.shift()()

    await boundFlow.start('列表503下追问二', { parentTaskId: t2 })
    assert.equal(boundCreates.length, 2)
    assert.equal(boundCreates[1].options?.sessionId, s1)
    assert.equal(boundCreates[1].options?.parentTaskId, t2)
    assert.equal(boundFlow.state.activeSessionId, s1)
  } finally {
    boundFlow.dispose()
  }

  // 3) 非持久旧入口（如 simulated / http-fixture 显式 persistentSessions: false）即使 client 带 listSessions 仍兼容无 sessionId 追问。
  let listCalls = 0
  const legacyCreates = []
  const legacyClient = {
    cancelResults() {},
    async listSessions() { listCalls++; return { sessions: [], nextCursor: null } },
    async snapshot(taskId) { return completeSnap(taskId) },
    async create(question, clientRequestId, options) {
      legacyCreates.push({ question, clientRequestId, options })
      return { taskId: t2, turnId: turn1, runId: run1, version: 1, duplicate: false }
    },
  }
  const legacyFlow = createRuleTaskWorkflow({
    client: legacyClient, session, history, persistentSessions: false,
    schedule: () => 1, unschedule() {},
  })
  try {
    assert.equal(legacyFlow.state.sessionsEnabled, false)
    await legacyFlow.loadSessions()
    assert.equal(listCalls, 0)
    await legacyFlow.resume(t1)
    assert.equal(legacyFlow.state.activeSessionId, null)
    await legacyFlow.start('非持久旧入口追问', { parentTaskId: t1 })
    assert.equal(legacyCreates.length, 1)
    assert.equal(legacyCreates[0].options?.parentTaskId, t1)
    assert.equal(legacyCreates[0].options?.sessionId, undefined)
    assert.equal(listCalls, 0)
  } finally {
    legacyFlow.dispose()
  }
})

test('ruleTaskClient rejects malformed session responses and validates optional sessionId on create', async () => {
  const fakeFetch = async () => ({
    ok: true,
    status: 200,
    async json() {
      return { sessions: [{ sessionId: 'bad-uuid', title: 'x' }], nextCursor: null }
    },
  })
  const client = createRuleTaskClient({ fetchImpl: fakeFetch })
  await assert.rejects(() => client.listSessions(), /BAD_RESPONSE/)
  await assert.rejects(() => client.create('问题', t1, { sessionId: 'bad-uuid' }), /INVALID_TASK_REQUEST/)
})
