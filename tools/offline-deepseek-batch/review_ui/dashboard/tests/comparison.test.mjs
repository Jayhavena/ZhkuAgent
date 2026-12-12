import {test} from 'node:test'
import assert from 'node:assert/strict'
import {initialPair,filterRows,percent} from '../src/model.js'

test('默认配对跳过跨题集、未完成和工程回放',()=>{
  const runs=['new','other','old','replay','running'].map(id=>({
    id, dataset:id==='replay'?'replay':id==='other'?'dev':'frozen',status:id==='running'?'RUNNING':'COMPLETE'
  }))
  assert.deepEqual(initialPair(runs,'other','new'),{before:'old',after:'new'})
  assert.deepEqual(initialPair(runs,'old'),{before:'old',after:'new'})
})
test('问题、风险标签、主题与裁决可同时筛选',()=>{
  const list=[{question:'课程',tags:['MISSING_EXCEPTION'],topic:'选修',verdict:'FAIL'}, {question:'课程',topic:'必修',verdict:'PASS'}]
  assert.deepEqual(filterRows(list,'missing','FAIL','选修'),[list[0]])
  assert.equal(percent(null),'—')
  assert.equal(percent(0),'0%')
})
