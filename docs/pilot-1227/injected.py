"""默认学生构建 + 全合成 v2 接口，不连接后端。"""
from playwright.sync_api import sync_playwright
import json,pathlib,re
base='http://127.0.0.1:54173'
data=json.loads(pathlib.Path('knowledge/src/test/resources/ruleagent/contract-v3-fixtures.json').read_text())
samples={x['name']:x['value'] for x in data['snapshots']}
uid=samples['complete']['taskId']
ticket=dict(taskId=uid,turnId=uid,runId=uid,version=1,duplicate=False)
def run(browser,case,width):
    p=browser.new_page(viewport=dict(width=width,height=844))
    p.set_default_timeout(6000)
    test=p.get_by_test_id
    calls=[]
    def handler(route):
        req=route.request
        if not req.url.startswith(base+'/'):return route.abort()
        if '/api/' not in req.url:return route.continue_()
        path=req.url.split('/v2/')[-1]
        def reply(x,s=200):return route.fulfill(status=s,json=x)
        if path=='auth/me':return reply(dict(userId=uid,role='USER',authRevision=0))
        if path=='auth/csrf':return reply(dict(headerName='X-CSRF-TOKEN',token='fixture'))
        if path=='tasks/capabilities':return reply(dict(schemaVersion=3,asynchronous=True))
        if path=='tasks':
            calls.append('create')
            if case in ['TASK_RATE_LIMITED','ACTOR_DAILY_QUOTA_EXCEEDED']:return reply(dict(code=case),429)
            return reply(ticket,202)
        if path.endswith('/cancel'):
            calls.append('cancel')
            return reply(ticket,202)
        if path=='tasks/'+uid:
            calls.append('snapshot')
            if case=='stop':
                if 'cancel' not in calls:
                    s=dict(samples['cancel-request-is-not-termination'],runState='RUNNING')
                    return reply(s)
                idx=len(calls)-calls.index('cancel')-1
                return reply(samples['cancel-request-is-not-termination' if idx==1 else 'cancelled-with-safe-partial-content'])
            return reply(samples['complete'])
        if '/originals/' in path:
            calls.append('original')
            return reply({},409)
        return reply({},404)
    p.route('**/*',handler)
    try:
        p.goto(base+'/rules')
        test('question-home').fill('我这门选修课没过，能不能重修？')
        test('submit-question').click()
        if case=='stop':
            test('cancel-task').click()
            p.get_by_text('已收到停止请求',exact=False).wait_for()
            assert test('cancel-task').is_disabled()
            test('cancel-task').wait_for(state='hidden')
            assert '停止' in p.locator('body').inner_text()
            assert calls.count('cancel')==1
        elif case=='withdraw':
            test('answer-title').wait_for()
            test('fold-evidence').locator('summary').first.click()
            test('open-original').first.click()
            p.get_by_text('上一轮结果已暂停展示').wait_for()
            assert not test('evidence-quote').count() and not test('original-text').count()
        else:
            p.get_by_text('提交过于频繁' if case=='TASK_RATE_LIMITED' else '今日提问次数',exact=False).first.wait_for()
            assert not test('recover-request').count() and not test('refresh-task').count()
        before=calls.copy()
        p.wait_for_timeout(1700)
        assert before==calls and calls.count('create')==1
        print(width,case,'PASS',calls,flush=True)
    except Exception as e:
        print(width,case,'FAIL',type(e).__name__,calls,p.locator('body').inner_text()[:120],flush=True)
        return False
    finally:p.close()
    return True
with sync_playwright() as pw:
    b=pw.chromium.launch(executable_path='/usr/bin/chromium')
    print('Chromium',b.version)
    results=[run(b,c,w) for w in [390,1366] for c in ['TASK_RATE_LIMITED','ACTOR_DAILY_QUOTA_EXCEEDED','withdraw','stop']]
    b.close()
    assert all(results)
