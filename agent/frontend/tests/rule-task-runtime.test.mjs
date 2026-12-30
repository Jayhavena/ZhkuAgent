import test, { after } from 'node:test'
import assert from 'node:assert/strict'
import { createSSRApp, createRenderer, h, nextTick, reactive, ssrContextKey } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { createRouter, createMemoryHistory } from 'vue-router'
import { createServer } from 'vite'
import { fileURLToPath } from 'node:url'
import { PREFIX } from '../src/api/rule-check.js'

const ID = '22222222-2222-4222-8222-222222222222'
const server = await createServer({
  root: fileURLToPath(new URL('..', import.meta.url)),
  server: { middlewareMode: true },
  appType: 'custom'
})
after(() => server.close())

const { default: Page } = await server.ssrLoadModule('/src/views/RuleCheckView.vue')
const { createRuleTaskClient } = await server.ssrLoadModule('/src/api/rule-task.js')
const { ruleCheckSession } = await server.ssrLoadModule('/src/state/rule-check-session.js')
const { createControlledSession } = await server.ssrLoadModule('/src/state/controlled-session.js')
const { createRuleTaskWorkflow } = await server.ssrLoadModule('/src/state/rule-task-workflow.js')

function mountRuleCheckView(runtime = null) {
  return mountSetup(Page, {}, runtime)
}

function mountSetup(component, props, runtime = null) {
  const host = createRenderer({
    createElement: () => ({}),
    createText: () => ({}),
    createComment: () => ({}),
    insert() {},
    remove() {},
    setText() {},
    setElementText() {},
    patchProp() {},
    parentNode: () => null,
    nextSibling: () => null
  })
  const child = { ...component, render: () => null }
  const app = host.createApp({ render: () => h(child, { ...props }) })
  app.provide(ssrContextKey, { modules: new Set() })
  if (runtime) app.provide('rule-task-runtime', runtime)
  app.mount({})
  return { app, setup: app._instance.subTree.component.setupState }
}

const tick = () => new Promise(resolve => setImmediate(resolve))

test('createRuleTaskClient does not expose removed runtimeInfo endpoint', () => {
  const client = createRuleTaskClient({
    session: createControlledSession(),
    fetchImpl: async () => new Response('{}', { status: 200 })
  })
  assert.equal('runtimeInfo' in client, false)
})

test('student page mount checks /auth/me without requesting /tasks/runtime or setting modeError', async () => {
  const originalFetch = globalThis.fetch
  const seenUrls = []
  ruleCheckSession.clear()
  ruleCheckSession.csrf = null
  try {
    globalThis.fetch = async url => {
      const target = String(url)
      seenUrls.push(target)
      if (target.includes('/tasks/runtime')) {
        throw new Error('student page must not request blocked /tasks/runtime')
      }
      if (target.endsWith('/memory')) {
        return Response.json({ cohort: '2025', educationLevel: 'UNDERGRADUATE', detail: 'DETAILED' })
      }
      if (target.endsWith('/skills')) {
        return Response.json({ skills: [{ name: 'exam-retake', version: '2.0.0', description: '补考与重修' }] })
      }
      if (target.endsWith('/auth/me')) {
        return new Response(JSON.stringify({ userId: ID, role: 'USER', authRevision: 0 }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' }
        })
      }
      throw new Error(`unexpected fetch url: ${target}`)
    }

    const { app, setup } = mountRuleCheckView(null)
    for (let i = 0; i < 50 && setup.authChecking; i++) {
      await tick()
    }
    assert.equal(setup.authChecking, false)
    assert.equal('modeError' in setup, false)
    assert.equal('hostInfo' in setup, false)
    assert.deepEqual(seenUrls, ['/auth/me', '/memory', '/skills'].map(path => PREFIX + path))
    await tick()
    assert.equal(setup.memory.cohort, '2025')
    assert.equal(setup.skills[0].name, 'exam-retake')
    ruleCheckSession.clear()
    assert.equal(setup.memory, null)
    assert.deepEqual(setup.skills, [])
    assert.equal(seenUrls.some(url => url.includes('/tasks/runtime')), false)
    app.unmount()
  } finally {
    globalThis.fetch = originalFetch
    ruleCheckSession.clear()
    ruleCheckSession.csrf = null
  }
})

test('changing identity during a profile confirmation cannot submit suggestions from the old session', async () => {
  const originalFetch = globalThis.fetch
  const profile = { cohort: '2025', educationLevel: 'UPGRADE', detail: 'DETAILED' }
  let release, reads = 0, writes = 0
  ruleCheckSession.clear()
  let page
  try {
    globalThis.fetch = async (url, init) => {
      if (url.endsWith('/auth/me')) return Response.json({ userId: ID, role: 'USER', authRevision: 0 })
      if (url.endsWith('/skills')) return Response.json({ skills: [] })
      if (url === PREFIX + '/tasks/' + ID + '/context?includeChecks=true') return Response.json({ suggestions: { cohort: '2026' } })
      if (init.method === 'PUT') writes++
      if (url.endsWith('/memory') && ++reads === 2) return new Promise(resolve => { release = resolve })
      return Response.json(profile)
    }
    page = mountRuleCheckView()
    const { setup } = page
    await tick()
    setup.state.ticket = { taskId: ID }
    setup.state.snapshot = { taskId: ID, taskStatus: 'RESOLVED', terminated: true, execution: { mode: 'ONLINE' } }
    await tick()
    assert.equal(setup.suggestion, '2026 级')
    setup.followUp = true
    const pending = setup.saveSuggestion()
    ruleCheckSession.clear('IDENTITY_CHANGED_ELSEWHERE')
    assert.equal(setup.taskContext, null)
    assert.equal(setup.followUp, false)
    assert.equal(setup.suggestion, '')
    assert.equal(setup.memory, null)
    release(Response.json(profile))
    await pending
    assert.equal(writes, 0)
    assert.equal(setup.saveMessage, '')
  } finally {
    page?.app.unmount()
    globalThis.fetch = originalFetch
    ruleCheckSession.clear()
  }
})

test('login and checkLogin skip /tasks/runtime and render sample questions without modeError banner', async () => {
  const seenUrls = []
  let csrfSeq = 0
  const session = createControlledSession()
  const client = createRuleTaskClient({
    session,
    fetchImpl: async url => {
      const target = String(url)
      seenUrls.push(target)
      if (target.includes('/tasks/runtime')) {
        throw new Error('login/checkLogin must not request blocked /tasks/runtime')
      }
      if (target.endsWith('/auth/csrf')) {
        return new Response(JSON.stringify({ headerName: 'X-CSRF-TOKEN', token: `csrf-${++csrfSeq}` }), { status: 200 })
      }
      if (target.endsWith('/auth/login')) {
        return new Response(JSON.stringify({}), { status: 200 })
      }
      if (target.endsWith('/auth/me')) {
        return new Response(JSON.stringify({ userId: ID, role: 'USER', authRevision: 0 }), { status: 200 })
      }
      throw new Error(`unexpected fetch url: ${target}`)
    }
  })
  const workflow = createRuleTaskWorkflow({ client, session, history: { list: () => [], remember() {}, forget() {}, clear() {} } })
  const { app, setup } = mountRuleCheckView({ session, client, workflow })
  await client.login('student', 'secret-password-16', true)
  await setup.checkLogin()
  assert.deepEqual(
    seenUrls,
    ['/auth/csrf', '/auth/login', '/auth/csrf', '/auth/me', '/auth/me'].map(path => PREFIX + path)
  )
  assert.equal(seenUrls.some(url => url.includes('/tasks/runtime')), false)
  app.unmount()

  const ssrApp = createSSRApp(Page)
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/rules', component: { render: () => null } }]
  })
  ssrApp.use(router)
  await router.push('/rules')
  await router.isReady()
  ssrApp.provide('rule-task-runtime', {
    simulated: false,
    httpFixture: false,
    session: { state: reactive({ actor: { userId: ID, role: 'USER', authRevision: 0 }, epoch: 0, identityBusy: false }) },
    client,
    workflow
  })
  const html = await renderToString(ssrApp)
  assert.match(html, /公共选修课有什么学分要求？/)
  assert.match(html, /期末生病来不及考，缓考怎么申请？/)
  assert.match(html, /缺课超过三分之一会被取消考试资格吗？/)
  assert.match(html, /挂科重修或受过处分，会影响拿学位证吗？/)
  assert.equal(html.match(/example-prompt-chip/g)?.length, 4)
  assert.doesNotMatch(html, /我这门选修课没过，能不能重修？/)
  assert.doesNotMatch(html, /暂时无法确认当前服务的执行模式/)
  workflow.dispose()
})


test('elapsed wait survives handoff to polling and resets on cancel, completion and unmount', async t => {
  const { default: Answer } = await server.ssrLoadModule('/src/components/rule-check/RuleAnswer.vue')
  t.mock.timers.enable({ apis: ['Date', 'setInterval'] })
  const state = reactive({ busy: true, cancelRequested: false })
  const props = reactive({ state, active: false })
  const { app, setup } = mountSetup(Answer, props)
  const clock = t.mock.timers
  assert.equal(setup.elapsedSeconds, 0)
  clock.tick(999)
  assert.equal(setup.elapsedSeconds, 0)
  clock.tick(1)
  assert.equal(setup.elapsedSeconds, 1)
  state.busy = false
  props.active = true
  await nextTick()
  clock.tick(3000)
  assert.equal(setup.elapsedSeconds, 4)

  state.cancelRequested = true
  await nextTick()
  clock.tick(2000)
  assert.equal(setup.elapsedSeconds, 0)
  props.active = false
  state.cancelRequested = false
  await nextTick()
  state.busy = true
  await nextTick()
  clock.tick(1000)
  assert.equal(setup.elapsedSeconds, 1)
  state.busy = false
  await nextTick()
  clock.tick(2000)
  assert.equal(setup.elapsedSeconds, 0)
  state.busy = true
  await nextTick()
  clock.tick(1000)
  assert.equal(setup.elapsedSeconds, 1)
  app.unmount()
  clock.tick(2000)
  assert.equal(setup.elapsedSeconds, 0)
})
