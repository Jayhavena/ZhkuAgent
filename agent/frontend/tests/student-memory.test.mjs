import test from 'node:test'
import assert from 'node:assert/strict'
import { taskOptions, validMemory } from '../src/state/student-memory.js'
import { createRuleTaskClient } from '../src/api/rule-task.js'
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
