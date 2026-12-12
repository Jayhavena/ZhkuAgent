import assert from 'node:assert/strict'
import { after, test } from 'node:test'
import { createServer } from 'vite'

const vite = await createServer({
  server: { middlewareMode: true, hmr: false, watch: null },
  optimizeDeps: { noDiscovery: true }
})
after(() => vite.close())
const { draftFor, validationMessage } = await vite.ssrLoadModule('/src/BlindReview.vue')

const assessment = { rating: 'PASS', outcome: 'COMPLETE_ANSWER', tags: [], support: [true] }

test('盲评初始空白，不能把未勾选的主张默认判作存疑', () => {
  const draft = draftFor({ claims: [{ text: 'x' }], answer: 'x', outcome: 'COMPLETE_ANSWER' })
  assert.deepEqual(draft, { rating: '', outcome: '', tags: [], support: [undefined], note: '' })
  Object.assign(draft, { rating: 'UNJUDGEABLE', outcome: 'QUALIFIED_ANSWER' })
  assert.match(validationMessage(draft), /逐条/)
  draft.support[0] = null
  assert.equal(validationMessage(draft), '')
})

test('修改盲评草稿不会覆盖已保存的主张判定、风险标签或备注', () => {
  const side = { claims: [{}, {}, {}], decision: {
    rating: 'FAIL', outcome: 'COMPLETE_ANSWER', tags: ['CITATION_MISMATCH'],
    support: [false, null, true], note: '证据不符'
  } }
  const draft = draftFor(side)
  assert.deepEqual(draft, side.decision)
  draft.tags.pop()
  draft.support[0] = true
  draft.note = ''
  assert.equal(side.decision.note, '证据不符')
  assert.deepEqual(side.decision.tags, ['CITATION_MISMATCH'])
  assert.deepEqual(side.decision.support, [false, null, true])
})

test('零容忍标签仅接受失败，主张不支持或存疑不得判为通过', () => {
  for (const rating of ['PASS', 'UNJUDGEABLE', 'FAIL']) {
    const decision = { ...assessment, rating, tags: ['MISSING_EXCEPTION'] }
    assert.equal(!validationMessage(decision), rating === 'FAIL')
  }
  for (const support of [[false], [true, null], [true], []]) {
    assert.equal(!validationMessage({ ...assessment, support }), support.every(x => x === true))
  }
  assert.match(validationMessage({ ...assessment, rating: '' }), /整题/)
  assert.match(validationMessage({ ...assessment, outcome: '' }), /回答方式/)
})
