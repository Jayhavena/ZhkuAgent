import { validMemory, validSkill } from '../state/student-memory.js'
import { ruleCheckSession, broadcastRuleLogin } from '../state/rule-check-session.js'
export const PREFIX = '/api/zhku/controlled-preview/v2'
export class RuleCheckError extends Error {
  constructor(code, status = 0) { super(code); this.code = code; this.status = status }
}
const id = value => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value)
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const unicode = value => {
  for (let i = 0; i < value.length; i++) {
    const unit = value.charCodeAt(i)
    if (unit >= 0xd800 && unit <= 0xdbff) {
      const next = value.charCodeAt(++i); if (!(next >= 0xdc00 && next <= 0xdfff)) return false
    } else if (unit >= 0xdc00 && unit <= 0xdfff) return false
  }
  return true
}
const text = (value, limit = 2048, blank = false) => typeof value === 'string' && value.length <= limit && (blank || value.trim()) && unicode(value)
const splits = (value, offset) => offset > 0 && offset < value.length && /[\ud800-\udbff]/.test(value[offset - 1]) && /[\udc00-\udfff]/.test(value[offset])
const list = (value, check, limit = 64) => Array.isArray(value) && value.length <= limit && value.every(check)
const claims = value => object(value) && Object.keys(value).length <= 16 && Object.entries(value).every(([key, value]) => text(key, 64) && text(value, 128, true))
const span = (start, end, value) => Number.isSafeInteger(start) && start >= 0 && Number.isSafeInteger(end) && end > start && end - start === value.length
const condition = value => object(value) && text(value.key, 64) && text(value.question) && list(value.allowedValues, v => text(v, 128), 32) && value.allowedValues.length > 0
const citation = value => object(value) && text(value.citationId, 128) && id(value.sourceId) && id(value.chunkId) && value.revision === '2025.9.2'
  && text(value.text, 4096) && span(value.startInclusive, value.endExclusive, value.text) && id(value.originalToken)
const fact = value => object(value) && text(value.id, 128) && text(value.text, 8192) && claims(value.when)
  && list(value.citations, citation, 32) && value.citations.length > 0
function reply(value) {
  if (!object(value) || value.referenceRevision !== '2025.9.2' || !text(value.knowledgeScope, 128) || value.conditionSource !== 'USER_DECLARED'
    || !claims(value.confirmedConditions) || !list(value.confirmedFacts, fact, 32) || !list(value.clarificationQuestions, condition, 16)
    || value.supportingReferences !== undefined && !list(value.supportingReferences, citation, 5)
    || !list(value.unknownItems, v => text(v)) || !list(value.conflicts, c => object(c) && text(c.issue) && list(c.sides, fact, 32) && c.sides.length >= 2, 16)) return false
  const { confirmedFacts: facts, unknownItems: unknown, clarificationQuestions: questions, conflicts } = value
  if (value.status !== 'INSUFFICIENT_EVIDENCE' && (!object(value.scope) || !text(value.scope.ruleId, 128)
    || !text(value.scope.questionScope, 8192) || !list(value.scope.declaredConditions, condition, 16) || !object(value.scope.factPreconditions))) return false
  if (value.status === 'NEED_CLARIFICATION') {
    // 当前协议逐轮只问一个会影响判断的条件；不把多项歧义问题自动猜成声明。
    return questions.length === 1 && conflicts.length === 0 && id(value.clarificationToken)
  }
  if (value.clarificationToken != null || questions.length) return false
  switch (value.status) {
    case 'ANSWERED': return facts.length > 0 && !unknown.length && !conflicts.length
    case 'PARTIALLY_ANSWERED': return facts.length > 0 && unknown.length > 0 && !conflicts.length
    case 'INSUFFICIENT_EVIDENCE': return !facts.length && unknown.length > 0 && !conflicts.length && value.scope == null
    case 'CONFLICTING_EVIDENCE': return !facts.length && conflicts.length > 0
    default: return false
  }
}
function located(value, revision = '2025.9.2') {
  if (!object(value) || !text(value.citationId, 128) || !id(value.sourceId) || !id(value.chunkId) || value.revision !== revision
    || !text(value.contextText, 8192) || !Number.isSafeInteger(value.contextStartInclusive) || value.contextStartInclusive < 0
    || !Number.isSafeInteger(value.quoteStartInclusive) || !Number.isSafeInteger(value.quoteEndExclusive)
    || value.quoteStartInclusive < value.contextStartInclusive || value.quoteEndExclusive <= value.quoteStartInclusive
    || value.quoteEndExclusive - value.contextStartInclusive > value.contextText.length || !list(value.unknownItems, v => text(v))) return false
  if (splits(value.contextText, value.quoteStartInclusive - value.contextStartInclusive)
    || splits(value.contextText, value.quoteEndExclusive - value.contextStartInclusive)) return false
  if (![ ['title', 300], ['sourceLocator', 500], ['sectionTitle', 2048] ].every(([key, limit]) => value[key] == null || text(value[key], limit))) return false
  if (value.pageNumberKind === 'UNKNOWN' ? value.recordedPageNumber != null
    : value.pageNumberKind !== 'RECORDED_SOURCE_PAGE' || !Number.isSafeInteger(value.recordedPageNumber) || value.recordedPageNumber < 1) return false
  if (value.safeSourceUrl != null) {
    try {
      if (!text(value.safeSourceUrl, 2048)) return false
      const url = new URL(value.safeSourceUrl)
      if (url.protocol !== 'https:' || url.username || url.password || url.port && url.port !== '443') return false
    } catch { return false }
  }
  return true
}
export function createRuleCheckClient({ session = ruleCheckSession, fetchImpl = (...args) => fetch(...args), timeoutMs = 10000 } = {}) {
  if (!Number.isSafeInteger(timeoutMs) || timeoutMs <= 0 || timeoutMs > 60000) throw new RuleCheckError('INVALID_TIMEOUT')
  let round = 0
  const resultRequests = new Set()
  const current = (epoch, expectedRound) => {
    if (session.state.epoch !== epoch || expectedRound != null && expectedRound !== round) throw new RuleCheckError('STALE_RESPONSE')
  }
  const cancelResults = () => { round++; for (const controller of resultRequests) controller.abort(); resultRequests.clear() }
  async function request(method, path, body, { token = session.csrf, form = false, expectedRound, onResponse } = {}) {
    const scope = session.acquire()
    if (expectedRound != null) resultRequests.add(scope.controller)
    const timer = setTimeout(() => scope.controller.abort(), timeoutMs)
    let ownRevocationEpoch = null
    try {
      current(scope.epoch, expectedRound)
      const headers = { Accept: 'application/json' }
      if (method !== 'GET') {
        if (!text(token?.headerName, 128) || !text(token?.token, 512)) throw new RuleCheckError('CSRF_UNAVAILABLE')
        headers[token.headerName] = token.token
        headers['Content-Type'] = form ? 'application/x-www-form-urlencoded;charset=UTF-8' : 'application/json; charset=UTF-8'
      }
      const response = await fetchImpl(PREFIX + path, { method, headers, credentials: 'same-origin', cache: 'no-store', signal: scope.controller.signal,
        ...(body === undefined ? {} : { body: form ? body : JSON.stringify(body) }) })
      current(scope.epoch, expectedRound)
      if (scope.controller.signal.aborted) throw new RuleCheckError('NETWORK_UNAVAILABLE')
      if (response.status === 401) {
        // HTTP身份失效不依赖错误正文可解析；先排除旧轮，空正文/代理HTML也要清当前主体。
        session.clear('AUTH_EXPIRED'); ownRevocationEpoch = session.state.epoch
        throw new RuleCheckError('AUTH_REVOKED', 401)
      }
      let data = null
      if (response.status !== 204) {
        try { data = await response.json() } catch { current(scope.epoch, expectedRound); throw new RuleCheckError('BAD_RESPONSE', response.status) }
      }
      // Abort并不保证物理请求结束；旧身份/旧问题的成功和401都必须在改状态前丢弃。
      current(scope.epoch, expectedRound)
      if (scope.controller.signal.aborted) throw new RuleCheckError('NETWORK_UNAVAILABLE')
      if (!response.ok) {
        const code = typeof data?.code === 'string' && /^[A-Z_]{1,80}$/.test(data.code) ? data.code : `HTTP_${response.status}`
        throw new RuleCheckError(code, response.status)
      }
      if (response.status !== 204 && !object(data)) throw new RuleCheckError('BAD_RESPONSE', response.status)
      if (typeof onResponse === 'function') onResponse(response)
      return data
    } catch (error) {
      // 当前401主动清身份会换代，不应把自己的登录提示误判成迟到响应；新身份仍不接收旧错误。
      if (error instanceof RuleCheckError && error.status === 401 && ownRevocationEpoch === session.state.epoch) throw error
      current(scope.epoch, expectedRound)
      if (error instanceof RuleCheckError) throw error
      throw new RuleCheckError('NETWORK_UNAVAILABLE')
    } finally { clearTimeout(timer); resultRequests.delete(scope.controller); scope.release() }
  }
  async function fetchCsrf(expectedRound) {
    const epoch = session.state.epoch, value = await request('GET', '/auth/csrf', undefined, { expectedRound })
    // 查证的前置CSRF也属于本题；不能在轮次检查前写token或清新问题的身份。
    current(epoch, expectedRound)
    if (!text(value?.headerName, 128) || !text(value?.token, 512)) throw new RuleCheckError('BAD_RESPONSE')
    session.csrf = value; return value
  }
  const csrf = () => fetchCsrf()
  async function write(path, body, options = {}) {
    const epoch = session.state.epoch, token = session.csrf || await fetchCsrf(options.expectedRound)
    current(epoch, options.expectedRound); return request('POST', path, body, { ...options, token })
  }
  async function readActor() {
    const epoch = session.state.epoch, actor = await request('GET', '/auth/me')
    current(epoch)
    if (!id(actor?.userId) || !['USER', 'MAINTAINER'].includes(actor.role) || !Number.isSafeInteger(actor.authRevision) || actor.authRevision < 0) throw new RuleCheckError('BAD_RESPONSE')
    const old = session.state.actor
    if (old && (old.userId !== actor.userId || old.role !== actor.role || old.authRevision !== actor.authRevision)) session.clear('IDENTITY_CHANGED')
    session.state.actor = actor; session.state.checked = true; return actor
  }
  async function me() {
    // 退出后同epoch的迟到身份查询会复活旧显示；公开读与登录/退出转换不能交叠。
    if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
    return readActor()
  }
  return {
    csrf, me, cancelResults,
    async memory(method = 'GET', body, expected) {
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      if (!['GET', 'PUT', 'DELETE'].includes(method) || (method === 'PUT' && !validMemory(body))) throw new RuleCheckError('INVALID_MEMORY')
      if (expected !== undefined) {
        if (method !== 'PUT' || !validMemory(expected)) throw new RuleCheckError('INVALID_MEMORY')
        body = { ...body, expected }
      }
      const epoch = session.state.epoch
      const token = method === 'GET' ? undefined : session.csrf || await csrf()
      current(epoch)
      const value = await request(method, '/memory', body, { token })
      if (!validMemory(value)) throw new RuleCheckError('BAD_RESPONSE')
      return value
    },
    async skills() {
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      const result = await request('GET', '/skills')
      if (!list(result?.skills, s => validSkill(s?.name, s?.version) && text(s.description, 1024))) throw new RuleCheckError('BAD_RESPONSE')
      return result.skills
    },
    async account() {
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      const epoch = session.state.epoch, actorId = session.state.actor?.userId
      const value = await request('GET', '/auth/account')
      current(epoch)
      if (!actorId || value.userId !== actorId || !text(value.loginName, 32)) throw new RuleCheckError('BAD_RESPONSE')
      return value
    },
    async taskRequest(method, path, body, options = {}) {
      if (!/^\/tasks(?:\/|$)/.test(path) || !["GET", "POST"].includes(method)) throw new RuleCheckError("INVALID_TASK_REQUEST")
      if (session.state.identityBusy) throw new RuleCheckError("AUTH_TRANSITION")
      const reqOptions = { expectedRound: round, ...(typeof options?.onResponse === 'function' ? { onResponse: options.onResponse } : {}) }
      return method === "POST" ? write(path, body, reqOptions) : request("GET", path, undefined, reqOptions)
    },
    async sessionRequest(method, path, body) {
      if (!/^\/sessions(?:\/|\?|$)/.test(path) || !['GET', 'POST', 'PATCH', 'DELETE'].includes(method)) {
        throw new RuleCheckError('INVALID_SESSION_REQUEST')
      }
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      if (method === 'GET') return request('GET', path)
      const epoch = session.state.epoch
      const token = session.csrf || await csrf()
      current(epoch)
      return request(method, path, body, { token })
    },
    async taskOriginal(taskId, token, evidence) {
      if (!id(taskId) || !id(token)) throw new RuleCheckError("INVALID_ORIGINAL_TOKEN")
      const value = await request("GET", `/tasks/${taskId}/originals/${token}`, undefined, { expectedRound: round })
      if (!evidence || evidence.originalToken !== token || !text(evidence.revision, 128)
        || !located(value, evidence.revision) || value.citationId !== evidence.id
        || value.sourceId !== evidence.sourceId || value.chunkId !== evidence.chunkId
        || value.quoteStartInclusive !== evidence.startInclusive || value.quoteEndExclusive !== evidence.endExclusive
        || value.contextText.slice(value.quoteStartInclusive - value.contextStartInclusive,
          value.quoteEndExclusive - value.contextStartInclusive) !== evidence.quote) throw new RuleCheckError("BAD_RESPONSE")
      return value
    },
    async sessionOriginal(sessionId, taskId, token, evidence) {
      if (!id(sessionId) || !id(taskId) || !id(token)) throw new RuleCheckError('INVALID_ORIGINAL_TOKEN')
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      const value = await request('GET', `/sessions/${sessionId}/items/${taskId}/originals/${token}`, undefined, { expectedRound: round })
      if (!evidence || evidence.originalToken !== token || !text(evidence.revision, 128)
        || !located(value, evidence.revision) || value.citationId !== evidence.id
        || value.sourceId !== evidence.sourceId || value.chunkId !== evidence.chunkId
        || value.quoteStartInclusive !== evidence.startInclusive || value.quoteEndExclusive !== evidence.endExclusive
        || value.contextText.slice(value.quoteStartInclusive - value.contextStartInclusive,
          value.quoteEndExclusive - value.contextStartInclusive) !== evidence.quote) throw new RuleCheckError('BAD_RESPONSE')
      return value
    },
    async fetchRegisterPolicy() {
      const value = await request('GET', '/auth/register-policy')
      if (typeof value?.inviteCodeRequired !== 'boolean'
        || !Number.isSafeInteger(value.minPasswordLength)
        || value.minPasswordLength < 8 || value.minPasswordLength > 64) {
        throw new RuleCheckError('BAD_RESPONSE')
      }
      return { inviteCodeRequired: value.inviteCodeRequired, minPasswordLength: value.minPasswordLength }
    },
    async register(username, password, confirmPassword, inviteCode) {
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      session.state.identityBusy = true
      try {
        const epoch = session.state.epoch, token = session.csrf || await csrf()
        current(epoch)
        const trimmedInvite = typeof inviteCode === 'string' ? inviteCode.trim() : ''
        const payload = { username, password, confirmPassword, ...(trimmedInvite ? { inviteCode: trimmedInvite } : {}) }
        return await request('POST', '/auth/register', payload, { token })
      } finally { session.state.identityBusy = false }
    },
    async changePassword(currentPassword, newPassword, confirmPassword) {
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      session.state.identityBusy = true
      try {
        const epoch = session.state.epoch, token = session.csrf || await csrf()
        current(epoch)
        const result = await request('PUT', '/auth/password', { currentPassword, newPassword, confirmPassword }, { token })
        // 修改密码可能使现有会话失效，立即清除旧身份和结果，避免继续展示过期数据。
        session.clear('AUTH_EXPIRED'); cancelResults()
        return result
      } catch (error) {
        // 响应丢失不等于改密失败；旧身份及其他窗口的内容都不能继续被信任。
        if (error.code === 'NETWORK_UNAVAILABLE' || error.code === 'BAD_RESPONSE') { session.clear('AUTH_EXPIRED'); cancelResults() }
        throw error
      } finally { session.state.identityBusy = false }
    },
    async login(username, password, rememberMe = false) {
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      session.state.identityBusy = true
      try {
        session.clear(); cancelResults(); const epoch = session.state.epoch
        const token = await csrf(); current(epoch)
        try {
          await request('POST', '/auth/login', new URLSearchParams({ username, password, 'remember-me': String(rememberMe) }).toString(), { form: true, token })
        } finally {
          // 即使响应丢失，服务端也可能已经更换 Cookie；其他窗口不能保留旧主体。
          if (session === ruleCheckSession) broadcastRuleLogin()
        }
        current(epoch); session.csrf = null; await csrf(); return await readActor()
      } finally { session.state.identityBusy = false }
    },
    async logout() {
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      session.state.identityBusy = true
      try {
        const token = session.csrf; session.clear('LOGOUT'); cancelResults()
        await request('POST', '/auth/logout', undefined, { token: token || await csrf() })
      } catch (error) { session.clear('LOGOUT_UNCONFIRMED'); throw error }
      finally { session.state.identityBusy = false }
    },
    async check(question, confirmedConditions, clarificationToken) {
      if (!text(question, 2048) || !claims(confirmedConditions) || clarificationToken != null && !id(clarificationToken)) throw new RuleCheckError('INVALID_RULE_CHECK_REQUEST')
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      cancelResults(); const expectedRound = round
      const body = { question, confirmedConditions, ...(clarificationToken == null ? {} : { clarificationToken }) }
      const value = await write('/rule-check', body, { expectedRound })
      if (!reply(value)) throw new RuleCheckError('BAD_RESPONSE')
      // HTTP字段按后端合同核对，再投影为页面条件列表；不能用自行造的前端夹具替代接口对接。
      return { ...value, scope: value.scope == null ? null : { ...value.scope, conditions: value.scope.declaredConditions } }
    },
    async original(token) {
      if (!id(token)) throw new RuleCheckError('INVALID_ORIGINAL_TOKEN')
      if (session.state.identityBusy) throw new RuleCheckError('AUTH_TRANSITION')
      const value = await request('GET', `/rule-check/originals/${token}`, undefined, { expectedRound: round })
      if (!located(value)) throw new RuleCheckError('BAD_RESPONSE')
      return value
    }
  }
}
export const ruleCheckClient = createRuleCheckClient()
export const fetchRegisterPolicy = () => ruleCheckClient.fetchRegisterPolicy()
export function ruleCheckErrorMessage(error) {
  if (error.code === 'NETWORK_UNAVAILABLE' || error.code === 'BAD_RESPONSE') return '本次查证结果未确认，请主动重新查证。'
  if (error.code === 'AUTH_TRANSITION') return '正在切换登录状态，请稍后操作。'
  if (error.status === 401) return '登录已失效，请重新登录。'
  if (error.status === 403) return '当前账号或登录状态无法查证，请重新登录。'
  if (error.status === 404 || error.status === 409) return '引用或资料已变化、过期或被新问题替代，请重新查证。'
  if (error.status === 400 || error.code === 'INVALID_RULE_CHECK_REQUEST') return '请填写问题，并只确认本轮要求的条件。'
  if (error.status === 429) return '查证过于频繁，请稍后再试。'
  return '暂时无法查证，请稍后再试。'
}
