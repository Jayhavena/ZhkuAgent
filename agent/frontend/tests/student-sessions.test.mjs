import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRuleTaskWorkflow } from '../src/state/rule-task-workflow.js'
import { createControlledSession } from '../src/state/controlled-session.js'
import { createRuleTaskClient } from '../src/api/rule-task.js'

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
