import test,{after} from 'node:test'
import assert from 'node:assert/strict'
import {createSSRApp, h} from 'vue'
import {renderToString} from '@vue/server-renderer'
import {createRouter,createMemoryHistory} from 'vue-router'
import {createServer} from 'vite'
import {readFile} from 'node:fs/promises'
import {fileURLToPath} from 'node:url'
const server=await createServer({root:fileURLToPath(new URL('..',import.meta.url)),server:{middlewareMode:true},appType:'custom'})
after(()=>server.close())
const {default:Page}=await server.ssrLoadModule('/src/views/RuleCheckView.vue')
const data=JSON.parse(await readFile(new URL('../../../knowledge/src/test/resources/ruleagent/contract-v3-fixtures.json',import.meta.url),'utf8'))
async function render(snapshot=null,actor={role:'USER'},extra={},session={},simulated=false,httpFixture=false){const app=createSSRApp(Page),router=createRouter({history:createMemoryHistory(),routes:[{path:'/rules',component:{render:()=>null}}]});app.use(router);await router.push('/rules');await router.isReady();app.provide('rule-task-runtime',{simulated,httpFixture,session:{state:{actor,epoch:0,identityBusy:false,...session}},client:{},workflow:{state:{snapshot,ticket:snapshot?{taskId:snapshot.taskId}:null,question:'合成问题',busy:false,polling:false,error:'',...extra},reset(){},dispose(){}}});return renderToString(app)}

test('inaccessible restored task explains failure even when no conversation remains',async()=>{
  const html=await render(null,{role:'USER'},{question:'',error:'本次登录无法恢复这条查证，请重新提问。',recent:[]})
  assert.match(html,/本次登录无法恢复这条查证，请重新提问。/)
  assert.match(html, /data-testid="question-home"/)
  assert.doesNotMatch(html, /data-testid="follow-up"/)
  assert.match(html,/role="alert"/)
})
test('fixed simulation scope is visible before login and does not claim general answers',async()=>{
  const html=await render(null,null,{},{},true)
  assert.match(html,/工程模拟：仅支持下方固定问题，不调用在线模型/)
  assert.match(html,/我这门选修课没过，能不能重修？/)
  const welcome = await render(null, { role: 'USER' }, { question: '' }, {}, true)
  assert.equal(welcome.match(/example-prompt-chip/g)?.length, 1)
  assert.match(welcome, /example-prompt-chip[^>]*>[^<]*我这门选修课没过，能不能重修？/)
  assert.doesNotMatch(welcome, /公共选修课有什么学分要求？/)
  assert.doesNotMatch(await render(null,null),/工程模拟：仅支持下方固定问题/)
})
test('HTTP fixture is disclosed before login and never represented as live model success',async()=>{
  assert.match(await render(null,null,{},{},false,true),/本机 HTTP FIXTURE 验收：身份、规则和答案均为合成测试数据，模型调用为零/)
  assert.doesNotMatch(await render(null,null),/本机 HTTP FIXTURE 验收/)
})
test('student login and navigation expose rules only',async()=>{const html=await render(null,null);assert.match(html,/登录规则查证/);assert.match(html,/href="\/rules"/);assert.doesNotMatch(html,/学分实验|通用助手实验|href="\/campus/)} )
for (const { name, value } of data.snapshots) test(`student presents shared ${name}`, async () => {
  const html = await render(value)
  for (const item of value.result?.items || []) {
    for (const claim of item.claims) assert.ok(html.includes(claim.text))
    for (const issue of item.issues) {
      // 只有活跃澄清表单接管该提示，恢复到 ACTIVE 的上一轮说明仍须可见。
      const visible = name !== 'partial-and-clarification' || issue.kind !== 'CLARIFICATION'
      assert.equal(html.includes(issue.message), visible, issue.message)
      assert.equal(html.includes(issue.nextStep), visible, issue.nextStep)
    }
  }
  assert.doesNotMatch(html, /<details[^>]*open/)
  if (value.result?.claims?.length) assert.ok(html.indexOf('能确认') < html.indexOf('依据'))
})
test('partial answers, processing failure, missing data and replay have separate labels',async()=>{const labels={'partial-and-processing-failure':'处理未完成','honest-data-gap':'资料缺口','honest-unsupported-demand':'资料缺口','replay-not-covered':'回放未覆盖','resume-can-retain-previous-result':'需要补充条件'};for(const [name,label]of Object.entries(labels))assert.match(await render(data.snapshots.find(x=>x.name===name).value),new RegExp(label))})
test('active clarification hides only the clarification issue in a mixed result', async () => {
  const snapshot = structuredClone(data.snapshots.find(row => row.name === 'partial-and-clarification').value)
  const issues = snapshot.result.items.find(item => item.issues.length).issues
  const clarification = issues.find(issue => issue.kind === 'CLARIFICATION')
  const otherKinds = ['DATA_GAP', 'PROCESSING_FAILURE', 'SCOPE_LIMIT', 'CONFLICT', 'REPLAY_MISS']
  for (const kind of otherKinds) {
    issues.push({ ...clarification, id: kind, kind, message: `合成提示 ${kind}`, nextStep: `合成下一步 ${kind}` })
  }
  const html = await render(snapshot)
  assert.match(html, /data-testid="clarification-form"/)
  assert.doesNotMatch(html, /需要补充条件/)
  assert.ok(!html.includes(clarification.message))
  assert.ok(!html.includes(clarification.nextStep))
  for (const kind of otherKinds) {
    assert.ok(html.includes(`合成提示 ${kind}`))
    assert.ok(html.includes(`合成下一步 ${kind}`))
  }
})
test('identity uncertainty and task receipt uncertainty provide explicit recovery',async()=>{assert.match(await render(null,{role:'USER'},{pending:{action:'CREATE'},error:'受理结果尚未确认'}),/查询原请求/);assert.match(await render(null,{role:'USER'},{ticket:{taskId:'x'},error:'任务查询未确认'}),/继续查询/);assert.doesNotMatch(await render(null,{role:'MAINTAINER'}),/<textarea/)} )
test('rules are escaped and only related evidence is rendered after explanations',async()=>{const s=structuredClone(data.snapshots[0].value);s.result.items[0].claims[0].text='<script>evil()</script>';const html=await render(s);assert.match(html,/&lt;script&gt;/);assert.doesNotMatch(html,/<script>/);assert.ok(html.indexOf('能确认')<html.indexOf('查证详情'))})

test('another window changing identity is explained and restores no old result',async()=>{
  // 其他窗口退出/换身份后本窗口只剩登录态与说明，不能停留在此前的任务或已发布结论上。
  const html=await render(null,null,{},{reason:'IDENTITY_CHANGED_ELSEWHERE'})
  assert.match(html,/登录状态已在其他窗口变更，请重新登录。/)
  assert.doesNotMatch(html,/本次问题：/)
  assert.doesNotMatch(html,/decision-title/)
})

test('frozen T05 processing reasons and five simulated attempts preserve safe partial content',async()=>{
  const {validateRuleAgentSnapshot}=await import('../src/api/rule-agent-contract.js')
  for(const reason of ['QUESTION_UNDERSTANDING_UNRESOLVED','ANSWER_COVERAGE_INCOMPLETE']){
    const value=structuredClone(data.snapshots.find(x=>x.name==='partial-and-processing-failure').value)
    const issue=value.result.items.flatMap(q=>q.issues).find(i=>i.kind==='PROCESSING_FAILURE')
    issue.reasonCode=reason;issue.message='合成处理未完成';issue.nextStep='核对缺口后继续查证'
    value.execution.modelAttemptCount=5
    validateRuleAgentSnapshot(value)
    const html=await render(value)
    assert.match(html,/处理未完成/);assert.match(html,/核对缺口后继续查证/);assert.doesNotMatch(html,/资料缺口/)
    for(const claim of value.result.items.flatMap(q=>q.claims))assert.ok(html.includes(claim.text))
  }
})


test('minimal student home centers one prompt and avoids a permanent evidence panel', async () => {
  const html = await render(null, { role: 'USER' }, { question: '' })
  // 首页按 V3：一句话主张 + 直接提问的输入框 + 输入框内的自然语言提示 + 两条例题与更多入口。
  assert.match(html, /想查哪条校园规章？/)
  assert.match(html, /直接提问，结论附原文出处。/)
  assert.match(html, /aria-controls="chat-sidebar"/)
  assert.match(html, /aria-controls="chat-sidebar" aria-expanded="false"/)
  assert.doesNotMatch(html, /自然语言提问即可/)
  assert.match(html, /试试这样问/)
  assert.equal((html.match(/<button[^>]*example-prompt-chip[^>]*>/g) || []).filter(tag => !tag.includes('display:none')).length, 2)
  assert.match(html, /更多示例/)
  assert.match(html, /class="composer composer--hero"/)
  assert.doesNotMatch(html, /original-panel/)
  assert.doesNotMatch(html, /Trace|toolStepCount|modelAttemptCount|PROCESSING_FAILURE/)
})

test('answer renders one merged collapsed evidence fold and keeps original hidden until requested', async () => {
  const snapshot = data.snapshots.find(row => row.name === 'complete').value
  const html = await render(snapshot, { role: 'USER' })
  assert.match(html, /能确认的内容/)
  // 批次 B2：合并旧「本次使用的资料」与「证据详情」为单一「依据与原文」，移除重复解释抽屉。
  assert.doesNotMatch(html, /data-testid="fold-explanation"/)
  assert.doesNotMatch(html, /data-testid="fold-sources"/)
  assert.match(html, /data-testid="fold-evidence"/)
  const summary = html.match(/data-testid="fold-evidence"><summary[^>]*>([\s\S]*?)<\/summary>/)?.[1]
  assert.match(summary, /查证详情/)
  assert.match(summary, /收起详情/)
  assert.doesNotMatch(summary, /svg|查看原文|与原文/)
  assert.match(html, /data-testid="evidence-audit"/)
  assert.match(html, /校验详情/)
  assert.doesNotMatch(html, /evidence-panel--selected/)
  assert.doesNotMatch(html, /<details[^>]*\sopen/)
  assert.doesNotMatch(html, /class="original-panel"/)
})

test('non-claim sources remain discoverable without implying support for a claim', async () => {
  const html = await render(data.snapshots.find(row => row.name === 'conflict-only-blocks-related-item').value)
  assert.match(html, /查证详情与原文/)
  assert.equal(html.match(/data-testid="inline-ref"/g)?.length, 1)
  assert.equal(html.match(/data-testid="open-original"/g)?.length, 3)
  assert.match(html, /与其他依据冲突/)
})

test('zero-evidence results omit empty evidence folds while keeping no-claim and gap next-step', async () => {
  for (const name of ['honest-data-gap', 'honest-unsupported-demand']) {
    const html = await render(data.snapshots.find(row => row.name === name).value, { role: 'USER' })
    assert.match(html, /data-testid="no-claim"/)
    assert.match(html, /资料缺口/)
    assert.match(html, /class="issue-next-step"/)
    assert.doesNotMatch(html, /data-testid="fold-/)
  }
})

test('terminal answers expose enum-only feedback without free-text inputs', async () => {
  const snapshot = data.snapshots.find(row => row.name === 'complete').value
  const html = await render(snapshot, { role: 'USER' })
  assert.match(html, /data-testid="answer-feedback"/)
  assert.match(html, /data-testid="feedback-helpful"[^>]*>[\s\S]*?lucide-thumbs-up[\s\S]*?<\/svg>[\s\S]*?有帮助/)
  assert.match(html, /data-testid="feedback-inaccurate"[^>]*>[\s\S]*?lucide-flag[\s\S]*?<\/svg>[\s\S]*?报错/)
  const section = html.match(/<section[^>]*data-testid="answer-feedback"[^>]*>[\s\S]*?<\/section>/)?.[0]
  assert.ok(section, '缺少回答反馈区')
  assert.match(section, /这条查证结果有帮助吗？/)
  assert.doesNotMatch(section, /<textarea|<input/)
  assert.doesNotMatch(section, /[↑↗⌄]/)
  // 原因选择器默认收起；只有用户点“报错”后才展开，SSR 首屏不应出现提交控件。
  assert.doesNotMatch(section, /data-testid="feedback-reasons"/)
  assert.doesNotMatch(section, /data-testid="feedback-submit"/)
})

test('feedback is absent while active, waiting for clarification or withdrawn', async () => {
  const active = data.snapshots.find(row => row.name === 'cancel-request-is-not-termination').value
  assert.doesNotMatch(await render(active, { role: 'USER' }), /data-testid="answer-feedback"/)
  const waiting = data.snapshots.find(row => row.name === 'partial-and-clarification').value
  assert.doesNotMatch(await render(waiting, { role: 'USER' }), /data-testid="answer-feedback"/)
  const complete = data.snapshots.find(row => row.name === 'complete').value
  assert.doesNotMatch(await render(complete, { role: 'USER' }, { evidenceUnavailable: true }), /data-testid="answer-feedback"/)
})

test('submitted feedback collapses to a concise confirmation', async () => {
  const snapshot = data.snapshots.find(row => row.name === 'complete').value
  const helpful = await render(snapshot, { role: 'USER' }, { feedbackStatus: 'submitted', feedbackRating: 'HELPFUL' })
  assert.match(helpful, /data-testid="feedback-submitted"/)
  assert.match(helpful, /已收到反馈（有帮助）/)
  assert.doesNotMatch(helpful, /data-testid="feedback-helpful"/)
  const inaccurate = await render(snapshot, { role: 'USER' }, { feedbackStatus: 'submitted', feedbackRating: 'INACCURATE', feedbackReason: 'OTHER' })
  assert.match(inaccurate, /已收到反馈（已报错）/)
  assert.doesNotMatch(inaccurate, /data-testid="feedback-inaccurate"/)
})

test('header exposes new-question only in conversation and keeps the identity panel closed by default', async () => {
  const home = await render(null, { role: 'USER' }, { question: '' })
  assert.doesNotMatch(home, /data-testid="new-question"/)
  assert.match(home, /class="sidebar-account"[\s\S]*?aria-label="账号信息：学生查证身份"[\s\S]*?<\/dialog>/)
  assert.equal(home.split('data-testid="identity-button"').length - 1, 1)
  const locked = await render(null, { role: 'USER' }, { question: '' }, { identityBusy: true })
  assert.match(locked, /data-testid="identity-button"[^>]*disabled/)
  const conversation = await render(data.snapshots.find(x => x.name === 'complete').value)
  assert.match(conversation, /data-testid="new-question"[^>]*aria-label="新提问"[^>]*><svg[^>]*lucide-square-pen/)
  // 身份入口默认收起：退出动作只应在用户主动打开面板后出现，不常驻顶部。
  assert.doesNotMatch(conversation, /退出登录/)
  const busy = await render(null, { role: 'USER' }, { pending: { action: 'CREATE' } })
  assert.match(busy, /data-testid="new-question"[^>]*disabled[^>]*><svg[^>]*lucide-square-pen/)
})

test('conversation keeps composer in a bottom dock and scrolls only the answer area', async () => {
  const complete = await render(data.snapshots.find(x => x.name === 'complete').value)
  assert.match(complete, /class="conversation-scroll"/)
  assert.match(complete, /class="composer-bottom"/)
  assert.match(complete, /class="composer composer--bottom"/)
  assert.match(complete, /id="follow-up-note" class="visually-hidden"/)
  assert.match(complete, /新问题将独立查证，不会自动沿用上一题条件。/)
  const waitingSnapshot = data.snapshots.find(x => x.name === 'partial-and-clarification').value
  const waiting = await render(waitingSnapshot)
  assert.match(waiting, /data-testid="clarification-form"/)
  assert.match(waiting, /改问其他问题/)
  assert.doesNotMatch(waiting, /class="composer-bottom"|id="question-next"|class="composer-note"/)
  assert.match(waiting, /仅供参考，以学校正式认定为准/)
  const withoutCondition = structuredClone(waitingSnapshot)
  for (const item of withoutCondition.result.items) item.clarification = []
  const fallback = await render(withoutCondition)
  assert.match(fallback, /<textarea[^>]*id="question-next"[^>]*\sdisabled(?:=""|\s|>)/)
  assert.match(fallback, /需要补充条件/)
})

test('task context describes checks in Chinese without implying adoption or exposing the tool payload', async () => {
  const { default: TaskContext } = await server.ssrLoadModule('/src/components/rule-check/TaskContext.vue')
  const skills = [
    { name: 'exam-retake', version: '2.0.0', description: '补考与重修' },
    { name: 'elective-credit', version: '2.0.0', description: '公选课学分' }
  ]
  const renderContext = (skill, extra) => renderToString(createSSRApp(TaskContext, {
    context: { skill, version: '2.0.0', suggestions: {}, ...extra }, skills
  }))
  for (const extra of [{}, { checks: [] }]) {
    const html = await renderContext('exam-retake', extra)
    assert.match(html, /独立查证 · 匹配技能 补考与重修/)
    assert.doesNotMatch(html, /task-checks|补查/)
  }
  const exam = await renderContext('exam-retake', { checks: [
    { tool: 'retake-rules', status: 'ADDED' }, { tool: 'graduation-credits', status: 'NO_NEW_EVIDENCE' }
  ] })
  assert.match(exam, /aria-label="本轮补查"/)
  assert.match(exam, /补查了补考与重修规定，找到新的候选条文。.*补查了毕业学分要求，未新增候选条文。/)
  const elective = await renderContext('elective-credit', { checks: [
    { tool: 'elective-credits', status: 'UNAVAILABLE' }, { tool: 'graduation-credits', status: 'CONFLICT' }
  ] })
  assert.match(elective, /暂时无法补查公选课学分要求。.*补查了毕业学分要求，条文版本有冲突。/)
  const xref = await renderToString(createSSRApp(TaskContext, {
    context: {
      suggestions: {},
      checks: [
        { tool: 'cross-ref-follow', status: 'ADDED', sourceClause: '第七条', targetClause: '第四十一条' },
        { tool: 'cross-ref-follow', status: 'UNRESOLVED_EXTERNAL', sourceClause: '第二十六条', targetClause: '《仲恺农业工程学院学生考试规则》' }
      ]
    },
    skills
  }))
  assert.match(xref, /aria-label="本轮补查"/)
  assert.match(xref, /跟查了关联条款（第七条 → 第四十一条），找到新的候选条文。.*未检索库外引用（第二十六条 → 《仲恺农业工程学院学生考试规则》），当前已审核库未收录。/)
  assert.doesNotMatch(exam + elective + xref,
    /retake-rules|graduation-credits|elective-credits|cross-ref-follow|ADDED|NO_NEW_EVIDENCE|UNAVAILABLE|CONFLICT|UNRESOLVED_EXTERNAL|AMBIGUOUS|REF_CROSS_VERSION|已采纳|已查全/)
})

test('follow-up is explicit and its composer explains what will be carried over', async () => {
  const { default: Options } = await server.ssrLoadModule('/src/components/rule-check/QuestionOptions.vue')
  const { default: Composer } = await server.ssrLoadModule('/src/components/rule-check/RuleComposer.vue')
  const renderOptions = canFollowUp => renderToString(createSSRApp(Options, { skills: [], canFollowUp, followUp: false }))
  assert.doesNotMatch(await renderOptions(false), /追问上题/)
  const enabled = await renderOptions(true)
  assert.match(enabled, /data-testid="follow-up"[^>]*aria-describedby="follow-up-note"/)
  assert.match(enabled, /追问上题/)
  assert.doesNotMatch(enabled, /\schecked/)
  const joined = await renderToString(createSSRApp(Composer, { question: '', terminal: true, followUp: true }))
  assert.match(joined, /id="follow-up-note"/)
  assert.match(joined, /只沿用上题可识别的主题和明确条件，以本题为准，不沿用证据。/)
  assert.doesNotMatch(joined, /新问题将独立查证/)
})

test('evidence gaps carry a warm next-step accent while processing failure stays distinct', async () => {
  const gap = await render(data.snapshots.find(x => x.name === 'honest-data-gap').value)
  assert.match(gap, /class="[^"]*issue--gap[^"]*"/)
  assert.match(gap, /class="issue-next-step"/)
  const failure = await render(data.snapshots.find(x => x.name === 'partial-and-processing-failure').value)
  assert.match(failure, /class="[^"]*issue--failure[^"]*"/)
  assert.doesNotMatch(failure, /issue--gap/)
  assert.match(failure, /处理未完成/)
  assert.doesNotMatch(failure, /资料缺口/)
})

test('the evidence fold carries revision, span and checksum inside collapsed audit details without claiming verification', async () => {
  const html = await render(data.snapshots.find(x => x.name === 'complete').value)
  const fold = html.indexOf('data-testid="fold-evidence"')
  assert.ok(fold > -1, '缺少依据与原文折叠区')
  const audit = html.match(/<details[^>]*data-testid="evidence-audit"[^>]*>[\s\S]*?<\/details>/)?.[0]
  assert.ok(audit, '缺少默认折叠的校验详情')
  assert.doesNotMatch(audit, /<details[^>]*\sopen/)
  // 位置信息由服务端字符跨度给出；不出现后端没有的“段落”“已核验”“适用范围”“原件地址”。
  assert.match(audit, /原文位置/)
  assert.match(audit, /字符/)
  assert.match(audit, /校验摘要/)
  assert.match(audit, /摘录由服务端按字符跨度校验后发布/)
  assert.doesNotMatch(html, /已核验/)
  assert.doesNotMatch(html, /第\d+段|第 \d+ 段/)
  assert.doesNotMatch(html, /适用范围[:：]/)
  assert.doesNotMatch(html, /查看原件/)
})

test('inline citations only reference CLAIM evidence and open the matching detail', async () => {
  const snapshot = data.snapshots.find(x => x.name === 'complete').value
  const html = await render(snapshot, { role: 'USER' })
  const citations = html.match(/data-testid="inline-ref"/g) || []
  const claimEvidence = snapshot.result.evidenceRelations.filter(relation => relation.role === 'CLAIM').length
  // 行内引用数量必须等于 CLAIM 用途关系的数量；SCOPE/CONFLICT 证据不得伪装成“支持本结论”。
  assert.equal(citations.length, claimEvidence)
  assert.match(html, /依据 1/)
})

test('conclusion-first: the published claim doubles as the answer title and is not repeated', async () => {
  const snapshot = data.snapshots.find(x => x.name === 'complete').value
  const claim = snapshot.result.items.find(item => item.claims.length).claims[0]
  const html = await render(snapshot, { role: 'USER' })
  const title = html.indexOf('data-testid="answer-title"')
  assert.ok(title > -1)
  assert.ok(html.indexOf(claim.text) > title, '结论句应出现在标题位置')
  const heading = html.match(/<h2 class="answer-title">([\s\S]*?)<\/h2>/)?.[1]
  assert.ok(heading, '缺少语义结论标题')
  assert.equal(heading.match(/<span data-testid="answer-title">([^<]+)<\/span>/)?.[1], claim.text)
  assert.match(heading.replace(/<!--.*?-->/g, ''), /<\/span>\u2060<button[^>]*data-testid="inline-ref"/)
  // 同一句话只出现一次：标题已承载首条结论。
  assert.equal(html.split(claim.text).length - 1, 1)
})

test('no conditions or issues omits the condition strip without fabricating explanations', async () => {
  // 造一个既无 claim.when 也无 issue 的快照：前端不编造解释，也不渲染空条件条或旧解释抽屉。
  const snapshot = structuredClone(data.snapshots.find(x => x.name === 'complete').value)
  for (const item of snapshot.result.items) {
    item.issues = []
    for (const claim of item.claims) claim.when = {}
  }
  const html = await render(snapshot, { role: 'USER' })
  assert.doesNotMatch(html, /data-testid="answer-conditions"/)
  assert.doesNotMatch(html, /data-testid="fold-explanation"/)
})

test('each condition follows its own claim and adjacent equal conditions are shown once', async () => {
  const snapshot = structuredClone(data.snapshots.find(row => row.name === 'complete').value)
  const item = snapshot.result.items[0]
  const lead = item.claims[0]
  lead.when = { courseType: 'PUBLIC', grade: '2025' }
  item.claims.push(
    { ...lead, id: 'c-duplicate', text: '第二条主张', when: { grade: '2025', courseType: 'PUBLIC' } },
    { ...lead, id: 'c-distinct', text: '第三条主张', when: { courseType: 'PROFESSIONAL', grade: '2025' } }
  )
  const html = await render(snapshot)
  const tags = [...html.matchAll(/data-testid="condition-tag">([^<]+)</g)].map(match => match[1])
  assert.ok(html.indexOf(lead.text) < html.indexOf(tags[0]))
  assert.ok(html.indexOf(tags[0]) < html.indexOf('第二条主张'))
  assert.ok(html.indexOf('第三条主张') < html.indexOf(tags[1]))
  assert.deepEqual(tags, [
    '课程类型：公共选修课；年级：2025',
    '课程类型：专业选修课；年级：2025'
  ])
  assert.equal(html.split('课程类型：公共选修课；年级：2025').length - 1, 1)
  assert.equal(html.split('课程类型：专业选修课；年级：2025').length - 1, 1)
})

test('a repeated claim id in another question retains its own text, conditions and reference', async () => {
  const snapshot = structuredClone(data.snapshots.find(row => row.name === 'complete').value)
  const item = structuredClone(snapshot.result.items[0])
  item.id = 'another'
  item.claims[0].text = '另一子问题的结论'
  item.claims[0].when = { courseType: 'PROFESSIONAL' }
  snapshot.result.items.push(item)
  snapshot.result.evidence.push({ ...snapshot.result.evidence[0], id: 'another-source' })
  snapshot.result.evidenceRelations.push({ ...snapshot.result.evidenceRelations[0], subquestionId: item.id, evidenceId: 'another-source' })
  const html = await render(snapshot)
  assert.match(html.replace(/<!--.*?-->/g, ''), /另一子问题的结论[^<]*<button[^>]*aria-label="依据 2：核对原文"[\s\S]*?适用于专业选修课。/)
})

test('original panel is mounted only while the workflow holds an original token', async () => {
  const snapshot = data.snapshots.find(row => row.name === 'complete').value
  const html = await render(snapshot, { role: 'USER' }, {
    originalToken: snapshot.result.evidence[0].originalToken,
    originalError: '原文查询未确认，请稍后重试。'
  })
  assert.match(html, /data-testid="original-panel"/)
  assert.match(html, /data-testid="retry-original"/)
  assert.doesNotMatch(await render(snapshot), /data-testid="original-panel"/)
})

test('clarification renders its confirm action inside the scrolling message area', async () => {
  // 澄清面板必须落在消息滚动区内、且未选择前确认按钮是禁用的，
  // 否则窄屏首屏只剩选项（按钮被裁到滚动区外），用户会以为流程走不下去。
  const html = await render(data.snapshots.find(x => x.name === 'partial-and-clarification').value)
  const scroller = html.indexOf('class="conversation-scroll"')
  const form = html.indexOf('class="clarification-form"')
  const confirm = html.search(/<button[^>]*data-testid="submit-clarification"[^>]*\sdisabled(?:=""|(?=\s|>))[^>]*>(?:<svg[\s\S]*?<\/svg>)?\s*确认并继续\s*<\/button>/)
  assert.ok(scroller > -1, '缺少消息滚动区')
  assert.ok(form > scroller, '澄清面板应位于消息滚动区内')
  assert.ok(confirm > form, '未选择条件时确认按钮应存在且禁用，并位于澄清面板内')
  assert.match(html, /class="clarification-radio-input"[^>]*type="radio"/)
  assert.match(html, /class="clarification-radio-ring"/)
})

test('stuck receipt offers an explicit stop-waiting exit beside query-original', async () => {
  const html = await render(null, { role: 'USER' }, { pending: { action: 'CREATE' }, error: '受理结果尚未确认' })
  assert.match(html, /查询原请求/)
  assert.match(html, /不再等待本次结果/)
})

test('abandoned receipt keeps a read-only query entry and no longer blocks the composer', async () => {
  const html = await render(null, { role: 'USER' }, { abandonedRequest: { action: 'CREATE', clientRequestId: 'k1' }, question: '原始问题', error: '已停止等待' })
  assert.match(html, /查询原请求/)
  assert.doesNotMatch(html, /<textarea[^>]*\sdisabled(?:=""|\s|>)/)
})

test('evidence-change recheck offers the preserved question in conversation', async () => {
  // openOriginal 资格/版本变化：会话保留，警示面板给出「用原问题重新查证」，不再要求重输。
  const html = await render(null, { role: 'USER' }, { evidenceUnavailable: true, lastQuestion: '原始问题', question: '原始问题', ticket: null, error: '依据资格或版本已变化' })
  assert.match(html, /用原问题重新查证/)
})

test('withdraw-to-home still explains recheck and keeps the composer enabled', async () => {
  // refresh 资格撤回（reset 后回首页）：警示保留、输入框可用；原问题文本由会话内面板路径保留。
  const html = await render(null, { role: 'USER' }, { evidenceUnavailable: true, lastQuestion: '原始问题', question: '', ticket: null, error: '任务或依据已过期或不可访问，旧结果已撤回，请重新查证。' })
  assert.match(html, /请重新查证/)
  assert.doesNotMatch(html, /<textarea[^>]*\sdisabled(?:=""|\s|>)/)
})

const { default: OriginalPanel } = await server.ssrLoadModule('/src/components/rule-check/RuleOriginal.vue')
test('original failure shows a retry aimed at the original text, not the task query', async () => {
  const app = createSSRApp(OriginalPanel, { state: { originalBusy: false, original: null, evidenceUnavailable: false, originalError: '原文查询未确认，请稍后重试。' }, originalParts: { before: '', quote: '', after: '' }, originalLink: null })
  const html = await renderToString(app)
  assert.match(html, /原文查询未确认/)
  assert.match(html, /重试原文/)
})

test('original eligibility change keeps the withdraw message without a retry button', async () => {
  const app = createSSRApp(OriginalPanel, { state: { originalBusy: false, original: null, evidenceUnavailable: true, originalError: '' }, originalParts: { before: '', quote: '', after: '' }, originalLink: null })
  const html = await renderToString(app)
  assert.match(html, /原文资格或版本已变化/)
  assert.doesNotMatch(html, /重试原文/)
})

test('original panel collapses unknown items by default and preserves safe link attributes', async () => {
  const snapshot = data.snapshots.find(row => row.name === 'complete').value
  const e = snapshot.result.evidence[0]
  const safeOriginal = {
    sourceId: e.sourceId, chunkId: e.chunkId,
    title: '学生手册（2025版）',
    revision: e.revision,
    sourceLocator: '第三章 第十二条',
    sectionTitle: '选课要求',
    pageNumberKind: 'RECORDED_SOURCE_PAGE',
    recordedPageNumber: 12,
    contextText: e.quote + '后文',
    contextStartInclusive: e.startInclusive,
    quoteStartInclusive: e.startInclusive,
    quoteEndExclusive: e.endExclusive,
    safeSourceUrl: 'https://rules.zhku.edu.cn/manual.pdf',
    unknownItems: ['记录页码的物理页与印刷页映射尚未核实']
  }
  const safeHtml = await render(snapshot, { role: 'USER' }, {
    originalToken: snapshot.result.evidence[0].originalToken,
    original: safeOriginal
  })
  assert.ok(safeHtml.includes('data-testid="original-mark">' + e.quote + '</mark>'))
  assert.doesNotMatch(safeHtml, /data-testid="evidence-quote"/)
  const mismatch = await render(snapshot, { role: 'USER' }, {
    originalToken: e.originalToken, original: { ...safeOriginal, contextText: '错误原文' }
  })
  assert.match(mismatch, /data-testid="retry-original"/)
  assert.doesNotMatch(mismatch, /错误原文|data-testid="original-mark"/)
  assert.match(safeHtml, /data-testid="original-page">第 12 页<\/dd>/)
  assert.match(safeHtml, /rel="noopener noreferrer"/)
  assert.match(safeHtml, /referrerpolicy="no-referrer"/)
  assert.match(safeHtml, /data-testid="original-notes"/)
  assert.match(safeHtml, /记录页码的物理页与印刷页映射尚未核实/)
  assert.doesNotMatch(safeHtml, /<details[^>]*\sopen/)

  const unsafeHtml = await render(snapshot, { role: 'USER' }, {
    originalToken: snapshot.result.evidence[0].originalToken,
    original: { ...safeOriginal, safeSourceUrl: 'javascript:alert(1)' }
  })
  assert.doesNotMatch(unsafeHtml, /data-testid="original-link"/)

  const longMetaHtml = await render(snapshot, { role: 'USER' }, {
    originalToken: snapshot.result.evidence[0].originalToken,
    original: { ...safeOriginal, sectionTitle: '超长条款标题'.repeat(12) }
  })
  assert.match(longMetaHtml, /data-testid="original-meta-full"/)
  assert.doesNotMatch(longMetaHtml, /<details[^>]*\sopen/)
})

test('waiting task with withdrawn evidence avoids pointing to a missing clarification form', async () => {
  const waiting = data.snapshots.find(row => row.name === 'partial-and-clarification').value
  const html = await render(waiting, { role: 'USER' }, { evidenceUnavailable: true, lastQuestion: '原始问题' })
  assert.match(html, /用原问题重新查证/)
  assert.match(html, /旧结果已暂停展示/)
  assert.doesNotMatch(html, /请先完成上方澄清/)
})

test('active task shows honest waiting and stop action without fake progress or confidence', async () => {
  const active = data.snapshots.find(row => row.name === 'cancel-request-is-not-termination').value
  const html = await render(active, { role: 'USER' }, { cancelRequested: false })
  assert.match(html, /正在查证相关规则…/)
  assert.match(html, /停止本次查证/)
  assert.match(html, /data-testid="cancel-task"/)
  assert.doesNotMatch(html, /<progress|置信度|\d+%|已等待|通常需几秒/)
  const stopping = await render(active, { role: 'USER' }, { cancelRequested: true })
  assert.match(stopping, /已收到停止请求，正在确认本轮状态…/)
  assert.doesNotMatch(stopping, /已等待|通常需几秒/)
})

test('chat keeps one history entry point even when records exist', async () => {
  assert.doesNotMatch(await render(), /data-testid="recent-tasks"/)
  const html = await render(null, { role: 'USER' }, {
    busy: true,
    recent: [{ taskId: 'a', preview: '题目摘要' }, { taskId: 'b' }],
  })
  assert.doesNotMatch(html, /data-testid="recent-trigger"/)
  assert.match(html, /aria-label="打开侧栏"/)
  // 闭合的移动侧栏也不能提前渲染问题摘要。
  assert.doesNotMatch(html, /题目摘要|本次登录仅在此标签页暂存/)
})

test('recent previews are memory-only and disappear on withdrawal, reload and identity change', async () => {
  const { createControlledSession } = await import('../src/state/controlled-session.js')
  const { createTaskHistory } = await import('../src/state/rule-task-history.js')
  const { createRuleTaskWorkflow } = await import('../src/state/rule-task-workflow.js')
  const snapshot = data.snapshots.find(row => row.name === 'complete').value
  const { taskId, runId, turnId, version } = snapshot
  const actor = { userId: taskId, role: 'USER' }
  const session = createControlledSession()
  session.state.actor = actor
  const storage = new Map()
  const history = createTaskHistory({ storage: () => ({
    getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key),
  }) })
  let expired = false
  const client = {
    cancelResults() {},
    create: async () => ({ taskId, runId, turnId, version, duplicate: false }),
    snapshot: async () => { if (expired) throw { status: 409 }; return snapshot },
  }
  const makeFlow = (identity = session) => createRuleTaskWorkflow({ client, session: identity, history, schedule: () => 1, unschedule() {} })
  const flow = makeFlow()
  const question = '🔎abcdefghijklmnopq'
  await flow.start('  ' + question + '  ')
  assert.equal(flow.state.recent[0].preview, question)
  assert.doesNotMatch([...storage.values()][0], /🔎|abcdefghij|question|preview|originalToken/)
  flow.dispose()
  const returned = makeFlow()
  await returned.restoreLatest()
  assert.equal(returned.state.recent[0].preview, question)
  const restoredHtml = await render(snapshot, actor, {
    question: returned.state.question, ticket: returned.state.ticket, recent: returned.state.recent
  })
  assert.ok(restoredHtml.includes(`data-testid="question-heading" title="${question}">${question}</p>`))
  const reloadedSession = createControlledSession()
  reloadedSession.state.actor = actor
  const reloaded = makeFlow(reloadedSession)
  await reloaded.restoreLatest()
  assert.equal(reloaded.state.recent[0].preview, undefined)
  reloaded.dispose()
  expired = true
  await returned.refresh()
  assert.deepEqual(returned.state.recent, [])
  expired = false
  await returned.start(question)
  session.clear('AUTH_EXPIRED')
  session.state.actor = actor
  await returned.restoreLatest()
  assert.equal(returned.state.recent[0].preview, undefined)
  returned.dispose()
})

async function renderPrimitive(name, props = {}, slots) {
  const { default: Primitive } = await server.ssrLoadModule(`/src/components/ui/${name}.vue`)
  return renderToString(createSSRApp({ render: () => h(Primitive, props, slots) }))
}

test('UI buttons default to type button, keep native attributes and honor class overrides', async () => {
  const html = await renderPrimitive('UiButton', {
    class: ['h-10', { 'w-full': true }], disabled: true, 'aria-label': '合成动作', variant: 'secondary', size: 'sm',
  }, () => '操作')
  assert.match(html, /^<button[^>]*type="button"/)
  assert.match(html, /aria-label="合成动作"/)
  assert.match(html, /\sdisabled(?: |>)|\sdisabled=""/)
  assert.match(html, /border-solid border-default/)
  assert.match(html, /h-10 w-full/)
  assert.doesNotMatch(html, /h-\[34px\]/)
  assert.match(await renderPrimitive('UiButton', { type: 'submit', label: '提交' }), /type="submit">提交<\/button>/)
})

test('UI form controls preserve native attributes and SSR values', async () => {
  const input = await renderPrimitive('UiInput', {
    id: 'synthetic-input', type: 'password', autocomplete: 'current-password', required: true, maxlength: 32, modelValue: 'fixture',
  })
  assert.match(input, /^<input[^>]*id="synthetic-input"/)
  assert.match(input, /type="password"/)
  assert.match(input, /autocomplete="current-password"/)
  assert.match(input, /required[^>]*maxlength="32"/)
  assert.match(input, /value="fixture"/)
  const textarea = await renderPrimitive('UiTextarea', { id: 'synthetic-textarea', rows: 2, value: '<合成>', disabled: true })
  assert.match(textarea, /^<textarea[^>]*id="synthetic-textarea"[^>]*rows="2"[^>]*disabled[^>]*>&lt;合成&gt;<\/textarea>/)
})

test('UI badge and notice expose variants, status semantics, icon and action slot', async () => {
  const badge = await renderPrimitive('UiBadge', { variant: 'warn' }, () => '等待')
  assert.match(badge, /^<span[^>]*rounded-full[^>]*bg-status-warn-bg[^>]*>.*等待/)
  const info = await renderPrimitive('UiNotice', {}, () => '说明')
  assert.match(info, /role="status"/)
  const danger = await renderPrimitive('UiNotice', { variant: 'danger' }, {
    default: () => '操作未完成',
    action: () => h('button', { type: 'button' }, '重试'),
  })
  assert.match(danger, /role="alert"/)
  assert.match(danger, /<svg[^>]*class="lucide[^>]*aria-hidden="true"/)
  assert.match(danger, /<button type="button">重试<\/button>/)
})

test('UI disclosure renders direct native summary and honors open', async () => {
  const html = await renderPrimitive('UiDisclosure', { open: true, id: 'details-fixture' }, {
    summary: () => '详情', default: () => h('p', '合成内容'),
  })
  assert.match(html, /^<details[^>]*open[^>]*><summary/)
  assert.match(html, /id="details-fixture"/)
  assert.match(html, /<svg[^>]*lucide-chevron-down[^>]*aria-hidden="true"/)
  assert.match(html, /<\/summary>.*合成内容.*<\/details>$/)
})

test('UI popover SSR uses a single native trigger with controlled ARIA state', async () => {
  const { default: UiButton } = await server.ssrLoadModule('/src/components/ui/UiButton.vue')
  for (const open of [false, true]) {
    const html = await renderPrimitive('UiPopover', { open }, {
      trigger: () => h(UiButton, { id: 'popover-trigger', label: '打开详情' }),
      default: () => '仅在客户端挂载浮层',
    })
    assert.equal((html.match(/<button\b/g) || []).length, 1)
    assert.match(html, new RegExp(`<button[^>]*id="popover-trigger"[^>]*aria-haspopup="dialog"[^>]*aria-expanded="${open}"[^>]*>打开详情</button>`))
    assert.doesNotMatch(html, /仅在客户端挂载浮层/)
  }
})

test('workbench, composer and original panel use Lucide SVG icons, native disclosures and unified login input sizing', async () => {
  const { default: AccountPage } = await server.ssrLoadModule('/src/views/RuleAccount.vue')
  const loginApp = createSSRApp(AccountPage)
  const loginRouter = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: { render: () => null }, meta: { accountMode: 'login' } },
      { path: '/register', component: { render: () => null }, meta: { accountMode: 'register' } },
      { path: '/rules', component: { render: () => null } },
    ]
  })
  loginApp.use(loginRouter)
  await loginRouter.push('/login')
  await loginRouter.isReady()
  const loginHtml = await renderToString(loginApp)
  assert.match(loginHtml, /<input[^>]*id="account-username"[^>]*text-base/)
  assert.match(loginHtml, /<input[^>]*id="account-password"[^>]*text-base/)

  const homeHtml = await render(null, { role: 'USER' }, { question: '' })
  assert.match(homeHtml, /data-testid="submit-question"[^>]*><svg[^>]*lucide-arrow-up/)
  assert.doesNotMatch(homeHtml, />↑</)

  const snapshot = data.snapshots.find(row => row.name === 'complete').value
  const e = snapshot.result.evidence[0]
  const safeOriginal = {
    sourceId: e.sourceId, chunkId: e.chunkId,
    title: '学生手册（2025版）',
    revision: e.revision,
    sourceLocator: '第三章 第十二条',
    sectionTitle: '选课要求',
    pageNumberKind: 'RECORDED_SOURCE_PAGE',
    recordedPageNumber: 12,
    contextText: e.quote + '后文',
    contextStartInclusive: e.startInclusive,
    quoteStartInclusive: e.startInclusive,
    quoteEndExclusive: e.endExclusive,
    safeSourceUrl: 'https://rules.zhku.edu.cn/manual.pdf',
    unknownItems: ['页码映射待核实']
  }
  const fullHtml = await render(snapshot, { role: 'USER' }, {
    originalToken: snapshot.result.evidence[0].originalToken,
    original: safeOriginal
  })
  assert.match(fullHtml, /<details[^>]*data-testid="fold-evidence"[^>]*><summary/)
  assert.match(fullHtml, /<details[^>]*data-testid="evidence-audit"[^>]*><summary/)
  assert.match(fullHtml, /<details[^>]*data-testid="original-notes"[^>]*><summary/)
  assert.match(fullHtml, /data-testid="open-original"[^>]*>在原文中定位<svg[^>]*lucide-arrow-up-right/)
  assert.match(fullHtml, /data-testid="close-original"[^>]*><svg[^>]*lucide-x/)
  assert.match(fullHtml, /data-testid="original-link"[^>]*><svg[^>]*lucide-external-link/)
  assert.match(fullHtml, /data-testid="submit-next"[^>]*><svg[^>]*lucide-arrow-up/)
  assert.doesNotMatch(fullHtml, /[↑↗⌄]/)
})

test('HTTP 429 quota and rate limit messages render cleanly without misleading recovery buttons', async () => {
  for (const message of ['今日提问次数已达上限，请明天再试。', '提交过于频繁，请稍后再试。']) {
    const html = await render(null, { role: 'USER' }, {
      question: '选修课学分要求？',
      ticket: null,
      pending: null,
      busy: false,
      error: message
    })
    assert.match(html, new RegExp(`role="alert"[^>]*>.*${message}`))
    assert.doesNotMatch(html, /查询原请求/)
    assert.doesNotMatch(html, /继续查询/)
    const inputMatch = html.match(/<textarea[^>]*data-testid="question-next"[^>]*>/)
    assert.ok(inputMatch)
    assert.doesNotMatch(inputMatch[0], /\sdisabled(?:=|\s|>)/)
  }
})


test('520px rules protect header, touch targets and both bottom safe areas', async () => {
  const { parse } = await import('postcss')
  const css = parse(await readFile(new URL('../src/styles/rule-check.css', import.meta.url), 'utf8'))
  const mobile = new Map()
  css.walkAtRules('media', media => {
    if (media.params !== '(max-width: 520px)') return
    media.walkRules(rule => {
      for (const selector of rule.selectors) {
        const declarations = mobile.get(selector) || {}
        rule.walkDecls(({ prop, value }) => { declarations[prop] = value })
        mobile.set(selector, declarations)
      }
    })
  })
  const style = selector => mobile.get('.rule-app ' + selector)
  assert.equal(style('.brand-copy small').display, 'none')
  assert.equal(style('.header-button')['white-space'], 'nowrap')
  // 手机端顶栏「新提问」为纯图标按钮，绝不能隐藏其 SVG 导致按钮隐身。
  assert.equal(style('.new-question-button svg'), undefined)
  for (const selector of ['.header-button', '.progress-bar button', '.feedback-actions button',
    '.feedback-submit', '.evidence-locate', '.original-close']) {
    assert.equal(style(selector)['min-height'], '44px', selector)
  }
  assert.equal(style('.feedback-actions').gap, '8px')
  assert.equal(style('.feedback-reason')['min-height'], '40px')
  assert.equal(style('.feedback-reason').padding, '6px 12px')
  assert.equal(style('.feedback-submit').width, '100%')
  assert.equal(style('.feedback-submit')['margin-left'], '0')
  const send = style('.composer--bottom .send-button')
  assert.deepEqual([send.width, send.height], ['44px', '44px'])
  const safeArea = /calc\(\d+px \+ env\(safe-area-inset-bottom, 0px\)\)/
  assert.match(style('.original-panel').padding, safeArea)
  assert.match(mobile.get('body.rule-check-page .rule-app.rule-app--conversation')['padding-bottom'], safeArea)
})

test('strict table and list syntax stays inside one published claim and preserves numeric strings', async () => {
  const snapshot = structuredClone(data.snapshots.find(x => x.name === 'complete').value)
  snapshot.result.items[0].claims[0].text = [
    '## 办理说明', '1. **核对**材料', '2. 确认时间', '', '- 注意期限', '- 以通知为准', '',
    '| 场次 | 时长（分钟） | 备注 |', '| --- | ---: | :---: |', '| A | 09.50 | |', '| B | -12 | 未知 |'
  ].join('\n')
  const html = await render(snapshot)
  assert.match(html, /<h4>.*办理说明.*<\/h4>/)
  assert.match(html, /<ol>.*<strong>核对<\/strong>.*<\/ol>.*<ul>.*<\/ul>/)
  assert.equal(html.match(/scope="col"/g).length, 3)
  assert.match(html, /<td style="text-align:center;">09.50<\/td><td style="text-align:center;"><\/td>/)
  assert.match(html, /-12<\/td>.*未知<\/td>/)
  assert.equal(html.match(/data-testid="inline-ref"/g).length, 1)
  assert.ok(html.indexOf('</table>') < html.indexOf('data-testid="inline-ref"'))
})

test('ambiguous syntax stays literal, including mismatched columns and nonsequential steps', async () => {
  const { answerBlocks } = await import('../src/components/rule-check/answer-blocks.js')
  for (const text of ['A | B\n1 | 2', '| A | B |\n| --- | --- |\n| 1 | 2 | 3 |',
    '| | B |\n| --- | --- |\n| 1 | 2 |', '| A | B |\n| --- | --- |\n| 1 |',
    '1. 甲\n3. 乙', '02. 甲\n03. 乙', '<b>甲</b>', '[登录](javascript:alert(1))']) {
    assert.deepEqual(answerBlocks(text), [{ kind: 'plain', text }])
  }
})

test('claim URLs and markup cannot mint an external action or fetch third-party resources', async () => {
  const snapshot = structuredClone(data.snapshots.find(x => x.name === 'complete').value)
  const claim = snapshot.result.items[0].claims[0]
  claim.text = 'https://rules.zhku.edu.cn/manual.pdf'
  const html = await render(snapshot)
  assert.match(html, /网址未核实/)
  assert.ok(html.includes(claim.text))
  assert.doesNotMatch(html, /href="https:|data-testid="original-link"/)
  for (const text of ['<img src="https://example.invalid/a">', '[官网](javascript:alert(1))', 'data:text/html,<svg onload="alert(1)">']) {
    claim.text = text
    const escaped = await render(snapshot)
    assert.doesNotMatch(escaped, /<img |<svg onload|href="(?:data:|javascript:|https:)/)
  }
})

test('a gap stays before the next item even when the first claim belongs to that later item', async () => {
  const snapshot = structuredClone(data.snapshots.find(x => x.name === 'partial-and-data-gap').value)
  const [confirmed, missing] = snapshot.result.items
  snapshot.result.items.reverse()
  const html = await render(snapshot)
  const message = html.indexOf(missing.issues[0].message)
  const next = html.indexOf(missing.issues[0].nextStep)
  const claim = html.indexOf(confirmed.claims[0].text)
  assert.ok(message >= 0 && message < next && next < claim && claim < html.indexOf('data-testid="inline-ref"'))
  assert.equal(html.match(/class="answer-item"/g).length, 2)
})

test('long unverified URLs stay isolated in a non-clickable monospace disclosure and userinfo URLs stay literal', async () => {
  const snapshot = structuredClone(data.snapshots.find(x => x.name === 'complete').value)
  const claim = snapshot.result.items[0].claims[0]
  claim.text = 'https://jwc.zhku.edu.cn/documents/2025/undergraduate-credit-rules-very-long-appendix-path.pdf?version=20250902&from=portal'
  const html = await render(snapshot)
  assert.match(html, /class="unverified-address"/)
  assert.match(html, /<bdi>jwc\.zhku\.edu\.cn<\/bdi> · 网址未核实/)
  assert.match(html, /class="unverified-address-url"/)
  assert.doesNotMatch(html, /href="https:|data-testid="original-link"/)
  claim.text = 'https://user:pass@evil.example/login'
  const userinfo = await render(snapshot)
  assert.doesNotMatch(userinfo, /class="unverified-address"|href="https:/)
  assert.ok(userinfo.includes(claim.text))
})

test('ambiguous pipe syntax mixed with heading falls back to plain literal text while valid tables keep scroll wrapper', async () => {
  const { answerBlocks } = await import('../src/components/rule-check/answer-blocks.js')
  const mixed = '## 说明\n方案A | 必修 4 学分\n方案B | 选修 2 学分'
  assert.deepEqual(answerBlocks(mixed), [{ kind: 'plain', text: mixed }])
  const snapshot = structuredClone(data.snapshots.find(x => x.name === 'complete').value)
  snapshot.result.items[0].claims[0].text = '| 课程类别 | 最低学分（分） | 适用范围 |\n| --- | ---: | --- |\n| 通识必修 | 32.0 | 全校本科生 |'
  const html = await render(snapshot)
  assert.match(html, /class="answer-table-wrap"/)
  assert.match(html, /class="answer-table-frame"/)
  assert.match(html, /role="region"/)
  assert.match(html, /<th scope="col" style="text-align:left;">课程类别<\/th>/)
  assert.match(html, /<th scope="col" style="text-align:center;">最低学分（分）<\/th>/)
  assert.match(html, /<th scope="col" style="text-align:left;">适用范围<\/th>/)
  assert.match(html, /<td style="text-align:left;">通识必修<\/td>/)
  assert.match(html, /<td style="text-align:center;">32.0<\/td>/)
  assert.match(html, /<td style="text-align:left;">全校本科生<\/td>/)
})

test('original panel keeps full title tooltip and concise host label even for long titles', async () => {
  const snapshot = structuredClone(data.snapshots.find(x => x.name === 'complete').value)
  const e = snapshot.result.evidence[0]
  const longTitle = '仲恺农业工程学院本科生学籍管理规定（2025年修订版，含考核与修读细则汇编，完整原件标题测试）'
  const loc = {
    citationId: e.id, sourceId: e.sourceId, chunkId: e.chunkId, revision: e.revision,
    title: longTitle, sourceLocator: '第三章', recordedPageNumber: 12,
    pageNumberKind: 'RECORDED_SOURCE_PAGE', sectionTitle: '第十七条',
    contextText: e.quote, contextStartInclusive: e.startInclusive,
    quoteStartInclusive: e.startInclusive, quoteEndExclusive: e.endExclusive,
    safeSourceUrl: 'https://jwc.zhku.edu.cn/rules/2025.pdf', unknownItems: []
  }
  const html = await render(snapshot, { role: 'USER' }, {
    originalToken: e.originalToken,
    original: loc
  })
  assert.ok(html.includes(`title="${longTitle}"`))
  assert.match(html, /class="original-link-title"/)
  assert.match(html, /<small>jwc\.zhku\.edu\.cn<\/small>/)
  assert.match(html, /rel="noopener noreferrer"/)
  assert.match(html, /referrerpolicy="no-referrer"/)
})

