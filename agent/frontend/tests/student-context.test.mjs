import test from 'node:test'
import assert from 'node:assert/strict'
import { effectScope, reactive, ref } from 'vue'
import { useStudentContext } from '../src/state/use-student-context.js'

const task = '22222222-2222-4222-8222-222222222222'
const other = '33333333-3333-4333-8333-333333333333'
const memory = { cohort: '2025', educationLevel: 'UPGRADE', detail: 'DETAILED' }
const context = { skill: 'exam-retake', version: '2.0.0', parentTaskId: other, suggestions: { cohort: '2026' },
  checks: [{ tool: 'retake-rules', status: 'ADDED' }] }
const tick = () => new Promise(resolve => setImmediate(resolve))
const deferred = () => {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

function fixture(t, overrides = {}) {
  const scope = effectScope()
  t.after(() => scope.stop())
  const owner = ref('student')
  const state = reactive({ ticket: null, snapshot: null, evidenceUnavailable: false })
  const api = {
    memory: async () => memory,
    skills: async () => [{ name: 'exam-retake' }],
    context: async () => context,
    ...overrides
  }
  const controls = scope.run(() => useStudentContext(api, owner, state))
  function publish(taskId = task, taskStatus = 'RESOLVED', mode = 'ONLINE') {
    state.ticket = { taskId }
    state.snapshot = { taskId, taskStatus, terminated: taskStatus !== 'ACTIVE', execution: { mode } }
  }
  return { ...controls, owner, state, publish, scope }
}

test('a restored follow-up is independent by default and only the visible resolved task can be selected', async t => {
  const ui = fixture(t)
  ui.publish()
  await tick()
  assert.deepEqual(ui.taskContext.value, context)
  assert.equal(ui.canFollowUp.value, true)
  assert.equal(ui.followUp.value, false)
  assert.equal(ui.optionsForQuestion().parentTaskId, undefined)
  ui.followUp.value = true
  ui.choices.value.educationLevel = false
  ui.skill.value = 'off'
  assert.deepEqual(ui.optionsForQuestion(), { cohort: '2025', parentTaskId: task })
  ui.state.evidenceUnavailable = true
  assert.equal(ui.taskContext.value, null)
  assert.equal(ui.followUp.value, false)
  assert.equal(ui.suggestion.value, '')
  assert.deepEqual(ui.optionsForQuestion(), { cohort: '2025', educationLevel: 'UPGRADE', skill: 'auto' })
  ui.state.evidenceUnavailable = false
  for (const status of ['WAITING_USER', 'FAILED', 'STOPPED', 'ACTIVE']) {
    ui.publish(other, status)
    await tick()
    assert.equal(ui.canFollowUp.value, false)
    ui.followUp.value = true
    assert.equal(ui.optionsForQuestion().parentTaskId, undefined)
  }
})

test('replay, unavailable services and late context responses never carry the old question into another task', async t => {
  const first = deferred()
  const seen = []
  const ui = fixture(t, {
    async memory() { throw new Error('unavailable') },
    async skills() { throw new Error('unavailable') },
    async context(id) {
      seen.push(id)
      if (id === task) return first.promise
      throw new Error('unavailable')
    }
  })
  ui.publish(task, 'RESOLVED', 'ENGINEERING_REPLAY')
  ui.publish(task, 'ACTIVE')
  assert.deepEqual(seen, [])
  ui.publish()
  ui.publish(other)
  first.resolve(context)
  await tick()
  assert.deepEqual(seen, [task, other])
  assert.equal(ui.taskContext.value, null)
  assert.equal(ui.canFollowUp.value, false)
  assert.equal(ui.suggestion.value, '')
  assert.deepEqual(ui.optionsForQuestion(), {})
})

test('a late clarification context cannot replace the final checks on the same task', async t => {
  const first = deferred()
  const final = { ...context, checks: [{ tool: 'graduation-credits', status: 'CONFLICT' }] }
  let reads = 0
  const ui = fixture(t, { context: async () => ++reads === 1 ? first.promise : final })
  ui.publish(task, 'WAITING_USER')
  ui.state.snapshot = null
  ui.publish(task, 'ACTIVE')
  assert.equal(ui.taskContext.value, null)
  assert.equal(reads, 1)
  ui.publish()
  await tick()
  first.resolve(context)
  await tick()
  assert.equal(reads, 2)
  assert.deepEqual(ui.taskContext.value, final)
})

test('only manual confirmation writes suggested changes, preserving fresh unsuggested fields and detail', async t => {
  const writes = []
  const latest = { ...memory, educationLevel: 'GRADUATE', detail: 'BRIEF' }
  let profile = memory
  const ui = fixture(t, {
    async context() { return { suggestions: { cohort: '2026', educationLevel: 'UPGRADE' } } },
    async memory(method, body) {
      if (method === 'PUT') { writes.push(body); profile = body }
      return profile
    }
  })
  ui.publish()
  await tick()
  assert.equal(ui.suggestion.value, '2026 级')
  assert.deepEqual(writes, [])
  profile = latest
  await Promise.all([ui.saveSuggestion(), ui.saveSuggestion()])
  assert.deepEqual(writes, [{ ...latest, cohort: '2026' }])
  assert.equal(ui.memory.value.detail, 'BRIEF')
  assert.equal(ui.suggestion.value, '')
  assert.match(ui.saveMessage.value, /已保存/)
})

test('an intervening edit requires another confirmation and a failed read cannot overwrite the profile', async t => {
  const writes = []
  let profile = memory
  const ui = fixture(t, {
    async memory(method, body) {
      if (method === 'PUT') writes.push(body)
      if (!profile) throw new Error('unavailable')
      return profile
    }
  })
  ui.publish()
  await tick()
  profile = { ...memory, cohort: '2024' }
  await ui.saveSuggestion()
  assert.match(ui.saveMessage.value, /重新确认/)
  assert.deepEqual(ui.memory.value, profile)
  profile = null
  await ui.saveSuggestion()
  assert.match(ui.saveMessage.value, /未确认/)
  assert.deepEqual(writes, [])
})

test('switching account, changing task or unmounting during a confirmation read cancels its write', async t => {
  for (const leave of [ui => { ui.owner.value = null }, ui => ui.publish(other), ui => ui.scope.stop()]) {
    const read = deferred()
    const writes = []
    let calls = 0
    const ui = fixture(t, {
      async memory(method, body) {
        if (method === 'PUT') writes.push(body)
        return ++calls === 1 ? memory : read.promise
      }
    })
    ui.publish()
    await tick()
    const saving = ui.saveSuggestion()
    leave(ui)
    read.resolve(memory)
    await saving
    assert.deepEqual(writes, [])
    assert.equal(ui.saveMessage.value, '')
  }
})

test('a late PUT receipt cannot revive saved defaults or feedback after switching identity', async t => {
  const write = deferred()
  const ui = fixture(t, {
    async memory(method) { return method === 'PUT' ? write.promise : memory }
  })
  ui.publish()
  await tick()
  ui.followUp.value = true
  const saving = ui.saveSuggestion()
  await tick()
  ui.owner.value = null
  write.resolve({ ...memory, cohort: '2026' })
  await saving
  assert.equal(ui.taskContext.value, null)
  assert.equal(ui.followUp.value, false)
  assert.equal(ui.saveMessage.value, '')
  assert.equal(ui.memory.value, null)
  assert.deepEqual(ui.optionsForQuestion(), {})
})

test('a suggestion carries its fresh baseline and does not retry a conflicting write', async t => {
  const latest = { ...memory, detail: 'BRIEF' }
  let reads = 0
  const writes = []
  const ui = fixture(t, {
    async memory(method, body, expected) {
      if (!method) return ++reads === 1 ? memory : latest
      writes.push({ body, expected })
      throw Object.assign(new Error(), { code: 'MEMORY_CONFLICT' })
    }
  })
  ui.publish()
  await tick()
  await ui.saveSuggestion()
  assert.deepEqual(writes, [{ body: { ...latest, cohort: '2026' }, expected: latest }])
  assert.match(ui.saveMessage.value, /重新确认/)
  assert.equal(ui.suggestion.value, '2026 级')
})
