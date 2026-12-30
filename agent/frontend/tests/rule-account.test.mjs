import test from 'node:test'
import assert from 'node:assert/strict'
import { createRuleCheckClient, PREFIX } from '../src/api/rule-check.js'
import { createControlledSession } from '../src/state/controlled-session.js'
import { createRuleAuthGuard, safeRuleReturn } from '../src/router/rule-auth.js'
const actor = { userId:'22222222-2222-4222-8222-222222222222', role:'USER', authRevision:1, username:'student', accountStatus:'ACTIVE', createdAt:'2026-01-01T00:00:00Z' }
const json = data => new Response(JSON.stringify(data), { status:200 })

test('registration and password use v2 JSON and CSRF; remember-me is explicit', async () => {
  const calls=[], session=createControlledSession()
  const client=createRuleCheckClient({session,fetchImpl:async(url,options)=>{
    calls.push({url,options})
    if(url.endsWith('/csrf')) return json({headerName:'X-CSRF-TOKEN',token:'csrf'})
    if(url.endsWith('/me')) return json(actor)
    return new Response(null,{status:204})
  }})
  await client.register('student','secret','secret')
  const registration=calls.find(x=>x.url.endsWith('/register'))
  assert.equal(registration.url,PREFIX+'/auth/register'); assert.equal(registration.options.headers['X-CSRF-TOKEN'],'csrf')
  assert.deepEqual(JSON.parse(registration.options.body),{username:'student',password:'secret',confirmPassword:'secret'})
  await client.login('student','secret',true)
  assert.equal(new URLSearchParams(calls.find(x=>x.url.endsWith('/login')).options.body).get('remember-me'),'true')
  assert.deepEqual(session.state.actor,actor)
  await client.changePassword('secret','new-secret','new-secret')
  const change=calls.find(x=>x.url.endsWith('/password'))
  assert.equal(change.options.method,'PUT'); assert.deepEqual(JSON.parse(change.options.body),{currentPassword:'secret',newPassword:'new-secret',confirmPassword:'new-secret'})
  assert.equal(session.state.actor,null)
})
test('account details must belong to the current identity and stale results are rejected', async () => {
  const session = createControlledSession(); session.state.actor = actor
  let release
  const client = createRuleCheckClient({ session, fetchImpl: () => new Promise(resolve => { release = resolve }) })
  const pending = client.account()
  session.clear('IDENTITY_CHANGED_ELSEWHERE')
  release(json({ userId: actor.userId, loginName: 'student' }))
  await assert.rejects(pending, { code: 'STALE_RESPONSE' })
  session.state.actor = actor
  const mismatch = createRuleCheckClient({ session, fetchImpl: async () => json({ userId: '33333333-3333-4333-8333-333333333333', loginName: 'other' }) })
  await assert.rejects(mismatch.account(), { code: 'BAD_RESPONSE' })
})
test('password response loss invalidates identity', async () => {
  const session = createControlledSession(); session.state.actor = actor
  session.csrf = { headerName: 'X-CSRF-TOKEN', token: 'csrf' }
  const client = createRuleCheckClient({ session, fetchImpl: async () => { throw new Error('network') } })
  await assert.rejects(client.changePassword('old', 'new', 'new'), { code: 'NETWORK_UNAVAILABLE' })
  assert.equal(session.state.actor, null)
})
test('guard restores cookie identity and retains rule location; rejects unsafe returns',async()=>{
  const session=createControlledSession(), to={meta:{requiresRuleAuth:true},fullPath:'/rules?q=1#answer'}
  const guard=createRuleAuthGuard({session,client:{me:async()=>{session.state.actor=actor}}})
  assert.equal(await guard(to),undefined);assert.equal(session.state.actor.username,'student')
  session.clear()
  const fail=createRuleAuthGuard({session,client:{me:async()=>{throw Object.assign(new Error(),{status:401})}}})
  assert.deepEqual(await fail(to),{path:'/login',query:{return:'/rules?q=1#answer'}})
  const unavailable = createRuleAuthGuard({ session, client: { async me() { throw { status: 503, code: 'IDENTITY_UNAVAILABLE' } } } })
  assert.deepEqual(await unavailable(to), { path: '/login', query: { return: '/rules?q=1#answer', identityBusy: '1' } })
  assert.equal(session.state.actor, null)
  for(const value of ['//evil.test','/rules.evil','/rules\\evil','https://evil.test']) assert.equal(safeRuleReturn(value),'/rules')
})

test('fetchRegisterPolicy validates contract and register forwards optional inviteCode & surfaces INVALID_INVITE_CODE', async () => {
  const calls = [], session = createControlledSession()
  const client = createRuleCheckClient({
    session,
    fetchImpl: async (url, options) => {
      calls.push({ url, options })
      if (url.endsWith('/register-policy')) return json({ inviteCodeRequired: true, minPasswordLength: 8 })
      if (url.endsWith('/csrf')) return json({ headerName: 'X-CSRF-TOKEN', token: 'csrf' })
      if (url.endsWith('/register')) {
        const body = JSON.parse(options.body)
        if (body.inviteCode !== 'zhku-2026') {
          return new Response(JSON.stringify({ code: 'INVALID_INVITE_CODE' }), { status: 403 })
        }
        return new Response(JSON.stringify({ userId: actor.userId, username: body.username }), { status: 201 })
      }
      return new Response(null, { status: 404 })
    }
  })

  const policy = await client.fetchRegisterPolicy()
  assert.deepEqual(policy, { inviteCodeRequired: true, minPasswordLength: 8 })
  assert.equal(calls[0].url, PREFIX + '/auth/register-policy')

  await assert.rejects(
    client.register('student-a', 'pass1234', 'pass1234', 'wrong-code'),
    { code: 'INVALID_INVITE_CODE', status: 403 }
  )

  const ok = await client.register('student-a', 'pass1234', 'pass1234', ' zhku-2026 ')
  assert.equal(ok.username, 'student-a')
  const okReq = calls.filter(c => c.url.endsWith('/register')).at(-1)
  assert.deepEqual(JSON.parse(okReq.options.body), {
    username: 'student-a',
    password: 'pass1234',
    confirmPassword: 'pass1234',
    inviteCode: 'zhku-2026'
  })

  // 非法策略载荷必须被前端契约拦截。
  const badClient = createRuleCheckClient({
    session: createControlledSession(),
    fetchImpl: async () => json({ inviteCodeRequired: true, minPasswordLength: 7 })
  })
  await assert.rejects(badClient.fetchRegisterPolicy(), { code: 'BAD_RESPONSE' })
})

test('RuleAccount.vue exposes policy hints, conditional invite input, and INVALID_INVITE_CODE translation', async () => {
  const { readFileSync } = await import('node:fs')
  const source = readFileSync(new URL('../src/views/RuleAccount.vue', import.meta.url), 'utf8')
  assert.match(source, /fetchRegisterPolicy/)
  assert.match(source, /id="register-invite-code"/)
  assert.match(source, /registerPolicy\.inviteCodeRequired/)
  assert.match(source, /registerPolicy\.minPasswordLength/)
  assert.match(source, /INVALID_INVITE_CODE/)
  assert.match(source, /账号须以小写字母开头/)
  assert.match(source, /–64 位英文、数字或常见符号/)
  assert.match(source, /UiPasswordInput/)
})

test('student auth consolidates into single /login page with UiPasswordInput and redirects from /rules', async () => {
  const { existsSync, readFileSync } = await import('node:fs')
  assert.equal(existsSync(new URL('../src/components/rule-check/RuleLogin.vue', import.meta.url)), false)
  const rulesSource = readFileSync(new URL('../src/views/RuleCheckView.vue', import.meta.url), 'utf8')
  const accountSource = readFileSync(new URL('../src/views/RuleAccount.vue', import.meta.url), 'utf8')
  const pwdSource = readFileSync(new URL('../src/components/ui/UiPasswordInput.vue', import.meta.url), 'utf8')
  assert.match(rulesSource, /path:\s*'\/login'/)
  assert.doesNotMatch(rulesSource, /RuleLogin/)
  assert.doesNotMatch(accountSource, /minlength="16"/)
  assert.match(pwdSource, /type="button"/)
  assert.match(pwdSource, /if \(!value\) visible\.value = false/)
})

