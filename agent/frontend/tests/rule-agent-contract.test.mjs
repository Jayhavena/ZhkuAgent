import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
const data=JSON.parse(await readFile(new URL('../../../knowledge/src/test/resources/ruleagent/contract-v3-fixtures.json',import.meta.url),'utf8'))
const contract=()=>import('../src/api/rule-agent-contract.js')
for(const row of data.snapshots)test(`shared snapshot: ${row.name}`,async()=>{
  const {validateRuleAgentSnapshot}=await contract()
  assert.equal(validateRuleAgentSnapshot(row.value),row.value)
})
for(const row of data.invalid.filter(x=>x.method==='readSnapshot'))test(`reject snapshot: ${row.name}`,async()=>{
  const {validateRuleAgentSnapshot}=await contract()
  assert.throws(()=>validateRuleAgentSnapshot(row.value),{name:'RuleAgentContractError'})
})
test('old reply cannot be silently upgraded to the new task schema',async()=>{
  const {validateRuleAgentSnapshot}=await contract()
  assert.throws(()=>validateRuleAgentSnapshot({status:'INSUFFICIENT_EVIDENCE',unknownItems:['回放未命中']}),{name:'RuleAgentContractError'})
})

test('five calls fit the closeout budget and six remain invalid',async()=>{
  const {validateRuleAgentSnapshot}=await contract()
  const snapshot=structuredClone(data.snapshots[0].value)
  snapshot.execution.modelAttemptCount=5
  assert.equal(validateRuleAgentSnapshot(snapshot),snapshot)
  snapshot.execution.modelAttemptCount=6
  assert.throws(()=>validateRuleAgentSnapshot(snapshot),{name:'RuleAgentContractError'})
})
test('mixed revisions require distinct sources and an explicit envelope marker',async()=>{
  const {validateRuleAgentSnapshot}=await contract()
  const s=structuredClone(data.snapshots.find(row=>row.name==='complete').value)
  const r=s.result, first=r.evidence[0]
  const second={...first,id:'e2',revision:'notice-v1',sourceId:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
    chunkId:'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',originalToken:'cccccccc-cccc-4ccc-8ccc-cccccccccccc'}
  r.evidence.push(second)
  r.evidenceRelations.push({...r.evidenceRelations[0],evidenceId:second.id})
  assert.throws(()=>validateRuleAgentSnapshot(s))
  r.referenceRevision='MIXED'
  assert.equal(validateRuleAgentSnapshot(s),s)
  second.sourceId=first.sourceId
  assert.throws(()=>validateRuleAgentSnapshot(s))
  second.revision=first.revision
  assert.throws(()=>validateRuleAgentSnapshot(s))
})

test('only unresolved conflicts can compare distinct chunks of one source across revisions',async()=>{
  const {validateRuleAgentSnapshot}=await contract()
  const s=structuredClone(data.snapshots.find(row=>row.name==='conflict-only-blocks-related-item').value)
  const r=s.result, [claim,,older]=r.evidence
  r.referenceRevision='MIXED'
  claim.sourceId='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
  claim.chunkId='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
  older.revision='older'
  assert.throws(()=>validateRuleAgentSnapshot(s))
  older.chunkId='cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  assert.equal(validateRuleAgentSnapshot(s),s)
  r.evidenceRelations.push({...r.evidenceRelations[0],evidenceId:older.id})
  assert.throws(()=>validateRuleAgentSnapshot(s))
})
