import test from 'node:test'
import assert from 'node:assert/strict'
import { matchedSkillLabel, taskOptions, validMemory } from '../src/state/student-memory.js'
import { createRuleTaskClient } from '../src/api/rule-task.js'
import { PREFIX } from '../src/api/rule-check.js'
import { createControlledSession } from '../src/state/controlled-session.js'

const memory = { cohort: '2025', educationLevel: 'UPGRADE', detail: 'DETAILED' }
const id = '22222222-2222-4222-8222-222222222222'

test('only selected fields go into the question and clearing defaults preserves the old contract', () => {
  assert.deepEqual(taskOptions(memory, { cohort: true }, 'auto'), { cohort: '2025', skill: 'auto' })
  assert.deepEqual(taskOptions(memory, { educationLevel: true }, 'exam-retake'), { educationLevel: 'UPGRADE', skill: 'exam-retake' })
  assert.deepEqual(taskOptions(memory, {}, 'off'), {})
  assert.equal(validMemory({ ...memory, cohort: 'ignore' }), false)
  assert.equal(validMemory({ ...memory, educationLevel: 'other' }), false)
})

test('personal settings use authenticated CSRF writes and the task submits the original question', async () => {
  const session = createControlledSession()
  session.state.actor = { userId: id, role: 'USER', authRevision: 0 }
  session.csrf = { headerName: 'X-CSRF-TOKEN', token: 'synthetic' }
  const calls = []
  const client = createRuleTaskClient({ session, fetchImpl: async (path, init) => {
    calls.push(init)
    assert.equal(init.cache, 'no-store')
    if (init.method !== 'GET') assert.equal(init.headers['X-CSRF-TOKEN'], 'synthetic')
    if (path.endsWith('/memory')) return Response.json(memory)
    return Response.json({ taskId: id, turnId: id, runId: id, version: 1, duplicate: false })
  } })
  assert.deepEqual(await client.memory(), memory)
  await client.memory('PUT', memory)
  await client.memory('DELETE')
  await client.create('补考', id, taskOptions(memory, { cohort: true }, 'exam-retake'))
  assert.deepEqual(calls.map(i => i.method), ['GET', 'PUT', 'DELETE', 'POST'])
  assert.deepEqual(JSON.parse(calls.at(-1).body), { question: '补考', clientRequestId: id, cohort: '2025', skill: 'exam-retake' })
})

test('catalogue and context validate skill metadata and only accept explicit profile fields', async () => {
  const session = createControlledSession()
  const skill = { name: '1-' + 'a'.repeat(62), description: '查'.repeat(1024), version: '2.0.' + '1'.repeat(28) }
  let reply = { skills: [skill] }
  const requests = []
  const api = createRuleTaskClient({ session, fetchImpl: async (url, options) => {
    requests.push(url)
    assert.equal(options.method, 'GET')
    assert.equal(options.cache, 'no-store')
    return Response.json(reply)
  } })
  assert.deepEqual(await api.skills(), [skill])
  for (const invalid of [
    { name: skill.name + 'x' }, { name: 'a--b' }, { name: 'other/' }, { name: 'auto' }, { name: 'off' },
    { description: skill.description + '长' }, { version: skill.version + '0' }, { version: '-1' }, { version: 'v1/1' }
  ]) {
    reply = { skills: [{ ...skill, ...invalid }] }
    await assert.rejects(api.skills(), { code: 'BAD_RESPONSE' })
  }

  const context = { skill: skill.name, version: skill.version, parentTaskId: id, suggestions: { cohort: '2026', educationLevel: 'GRADUATE' } }
  for (reply of [context, { ...context, version: '1.0' }, { ...context, version: 'v1.1-beta_2+rc' },
    { suggestions: {} }, { skill: null, version: null, parentTaskId: null, suggestions: {} }]) {
    assert.deepEqual(await api.context(id), reply)
    assert.equal(requests.at(-1), PREFIX + '/tasks/' + id + '/context')
  }
  for (reply of [
    {}, { ...context, parentTaskId: 'other' }, { ...context, skill: 'Other' }, { ...context, version: null },
    { ...context, originalToken: id }, { suggestions: [] }, { suggestions: { detail: 'BRIEF' } },
    { suggestions: { cohort: null } }, { suggestions: { cohort: 2025 } }, { suggestions: { educationLevel: ['GRADUATE'] } }
  ]) await assert.rejects(api.context(id), { code: 'BAD_RESPONSE' })
})

test('task labels use only the short Chinese description of the exact matched skill release', () => {
  const context = { skill: 'exam-retake', version: '2.0.0' }
  const item = { name: 'exam-retake', version: '2.0.0', description: '补考与重修' }
  assert.equal(matchedSkillLabel(context, [item]), '补考与重修')
  assert.equal(matchedSkillLabel(context, [{ ...item, description: '文'.repeat(16) }]), '文'.repeat(16))
  for (const catalogue of [[], [{ ...item, name: 'other' }], [{ ...item, version: '1.0.0' }],
    [{ ...item, description: '文'.repeat(17) }], [{ ...item, description: 'English' }]]) {
    assert.equal(matchedSkillLabel(context, catalogue), 'exam-retake')
  }
})

test('a follow-up submits only the selected parent ID, the new question and this question’s options', async () => {
  const session = createControlledSession()
  session.csrf = { headerName: 'X-CSRF-TOKEN', token: 'synthetic' }
  const posts = []
  const api = createRuleTaskClient({ session, fetchImpl: async (url, options) => {
    assert.equal(url, PREFIX + '/tasks')
    posts.push(JSON.parse(options.body))
    return Response.json({ taskId: id, turnId: id, runId: id, version: 1, duplicate: false })
  } })
  const parentTaskId = '33333333-3333-4333-8333-333333333333'
  const options = taskOptions(memory, {}, 'off', parentTaskId)
  await api.create('那补考呢？', id, options)
  for (const bad of [{ parentTaskId: 'other' }, { parentTaskId, evidence: [] }, { parentTaskId, originalToken: id }]) {
    await assert.rejects(api.create('那补考呢？', id, bad), { code: 'INVALID_TASK_REQUEST' })
  }
  assert.deepEqual(posts, [{ parentTaskId, question: '那补考呢？', clientRequestId: id }])
})
