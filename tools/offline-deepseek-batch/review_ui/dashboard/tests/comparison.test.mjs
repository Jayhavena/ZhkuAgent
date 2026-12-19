import {test} from 'node:test'
import assert from 'node:assert/strict'
import {initialPair,filterRows,percent,rateCounts,budgetBody,funnelStepNames,funnelChartOption,genSubNames,ciText,paretoPoints,paretoChartOption} from '../src/model.js'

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

test('两种分母和续跑预算独立展示',()=>{
  assert.deepEqual(rateCounts({pass:2,fail:1,unknown:1,totalCount:7,judgedCount:4,pendingCount:2,errorCount:1}),
    ['2/7 · 失败 1 · 无法判断 1','2/4 · 待评 2 · 异常 1'])
  assert.deepEqual(budgetBody(8,90,''),{maxCalls:8,seconds:90,maxTokens:null})
  assert.equal(budgetBody(5,60,400).maxTokens,400)
})

test('四组合并批次不可与组明细配对，C 和 D 可直接对照',()=>{
  const groups=['C','D'].map(id=>({id,dataset:'experiment',mode:'online',status:'COMPLETE'}))
  const batch={...groups[0],id:'parent',matrix:true}
  assert.deepEqual(initialPair([batch,...groups],'parent','D'),{before:'C',after:'D'})
})

test('五步归因漏斗图配置与明细筛选',()=>{
  assert.equal(Object.keys(funnelStepNames).length, 5)
  const funnel = {
    attributedTotal: 4,
    steps: [
      { id: 'RETRIEVAL_MISS', order: 1, label: '首检漏召回', count: 1 },
      { id: 'RERANK_OR_CUTOFF_DROP', order: 2, label: '重排/截尾误裁', count: 0 },
      { id: 'SKILL_OR_TOOL_ERROR', order: 3, label: '漏补查/错选工具', count: 1 },
      { id: 'CONDITION_OR_CLARIFICATION', order: 4, label: '条件与澄清失误', count: 0 },
      { id: 'GENERATION_OR_VERIFICATION', order: 5, label: '生成总结失真', count: 2 }
    ]
  }
  const opt = funnelChartOption(funnel)
  assert.equal(opt.yAxis.data.length, 5)
  assert.equal(opt.yAxis.data[0], funnelStepNames.GENERATION_OR_VERIFICATION)
  assert.equal(opt.series[0].data[0].value, 2)
  const rows = [
    { caseId: 'c1', question: 'Q1', verdict: 'FAIL', topic: '选修', funnelStep: 'RETRIEVAL_MISS' },
    { caseId: 'c2', question: 'Q2', verdict: 'FAIL', topic: '选修', funnelStep: 'GENERATION_OR_VERIFICATION' }
  ]
  assert.deepEqual(filterRows(rows, '', 'FAIL', '', 'RETRIEVAL_MISS'), [rows[0]])
  assert.deepEqual(filterRows(rows, '漏召回', '', ''), [rows[0]])
})

test('Pareto 前沿、Wilson CI 文本与二级归因标签',()=>{
  assert.equal(ciText({low:0.399,high:0.601}), '95% CI [39.9%, 60.1%]')
  assert.equal(ciText(null), '')
  assert.ok(genSubNames.MISSING_EXCEPTION_OR_PROVISO)
  const pts = paretoPoints({
    A:{total:10,passed:4,meanTokens:5100},
    C:{total:10,passed:5,meanTokens:4900},
    D:{total:10,passed:4,meanTokens:5400}
  })
  const byName = Object.fromEntries(pts.map(p=>[p.name,p]))
  assert.equal(byName.C.isParetoOptimal, true)
  assert.equal(byName.D.isParetoOptimal, false)
  assert.deepEqual(byName.D.dominatedBy, ['A', 'C'])
  const opt = paretoChartOption(pts)
  assert.equal(opt.series[0].data.length, 1)
  assert.equal(opt.series[1].data.length, 2)
})
