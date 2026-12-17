"""Loopback replay with synthetic accounts and temporary schema. --flash-mcp opts into live DeepSeek."""
import replay_connector_mcp as helper
import json, http.cookiejar, os, socket, subprocess, sys, tempfile, time, threading, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.request import Request, build_opener, HTTPCookieProcessor, ProxyHandler
from urllib.parse import parse_qs, urlsplit
from urllib.error import HTTPError

shared=None
flash = None
if sys.argv[2:3]==["--flash-mcp"]:
    import connector_flash as flash

def uid(): return str(uuid.uuid4())
def payload(value): return json.dumps(value,ensure_ascii=False).encode()
def wait(check, timeout=20):
    deadline=time.monotonic()+timeout
    while time.monotonic()<deadline:
        result=check()
        if result: return result
        time.sleep(.12)
    raise AssertionError('Timed out waiting for '+str(check))

worker_steps=[]
turns=[]
received=[]
sent=[]
page_checks=[]
page_mode='first'
approvals=[]
executed=[]
metrics={'list':0,'active':0,'peak':0,'calls':[]}
# Two synthetic accounts using the same stateless transport. Only read tools are advertised.
workspace={
    '/calendar':dict(token=uid(),tool='list_events',
        args=dict(calendarId='team@example.org',startTime='2027-01-06T09:00:00',endTime='2027-01-06T10:00:00',timeZone='Asia/Singapore'),
        result=dict(events=[dict(id='fixture-meeting-41')])),
    '/drive':dict(token=uid(),tool='search_files',
        args=dict(query="parentId = 'project-27'",excludeContentSnippets=True),
        result=dict(files=[dict(id='fixture-file-86')]))
}
workspace_calls=[]
workspace_reads=threading.Barrier(len(workspace),timeout=5)
lock=threading.Lock()
def stateless(handler, rpc):
    assert handler.headers['MCP-Protocol-Version']=='2026-07-28'
    assert handler.headers['MCP-Session-Id'] is None
    method,params=rpc['method'],rpc['params']
    def respond(result):
        handler.reply(payload(dict(jsonrpc='2.0',id=rpc['id'],result=result)))
    assert handler.headers['Mcp-Method']==method
    assert handler.headers['Mcp-Name']==(params['name'] if method=='tools/call' else None)
    meta=params['_meta']
    assert meta['io.modelcontextprotocol/protocolVersion']=='2026-07-28'
    assert meta['io.modelcontextprotocol/clientCapabilities']['elicitation']=={'form':{}}
    if handler.path.startswith('/mcp/'):
        assert handler.headers['X-api-key']==shared['key'] and not handler.headers['Authorization']
        if flash:
            return respond(flash.mcp(shared['tools'][handler.path],method,params))
        if handler.path=='/mcp/options' and shared['denied']: return handler.send_error(403)
        if method=='tools/list':
            listing=[dict(name=name,annotations=dict(readOnlyHint=True),inputSchema=dict(type='object',properties={}))
                     for name in shared['tools'][handler.path]]
            listing.append(dict(name='unknown',inputSchema=dict(type='object',properties={})))
            return respond(dict(tools=listing))
        assert method=='tools/call'
        shared.setdefault('calls',[]).append((handler.path,params['name']))
        return respond(dict(resultType='complete',structuredContent=dict(code=shared['code'],data={'evidence':shared['answer']})))
    if handler.path in workspace:
        source=workspace[handler.path]
        assert handler.headers['Authorization']=='Bearer '+source['token']
        if method=='tools/list':
            fields={k:dict(type='boolean' if isinstance(v,bool) else 'string') for k,v in source['args'].items()}
            return respond(dict(tools=[dict(name=source['tool'],annotations=dict(readOnlyHint=True),
                inputSchema=dict(type='object',properties=fields,additionalProperties=False))]))
        assert method=='tools/call' and params['name']==source['tool'] and params['arguments']==source['args']
        workspace_calls.append(handler.path)
        workspace_reads.wait()  # Both connections must have reached the network before either returns.
        return respond(dict(resultType='complete',structuredContent=source['result']))
    if handler.path=='/many':
        if method=='tools/list':
            metrics['list']+=1
            if metrics['list']==2: return handler.send_error(503)
            time.sleep(.12)
            return respond(dict(ttlMs=30000,cacheScope='private',tools=[
                dict(name='item_'+str(i),description='Look up item',annotations=dict(readOnlyHint=True),
                     inputSchema=dict(type='object',properties={'item':{'type':'integer'}},required=['item']))
                for i in range(6)]))
        assert method=='tools/call' and params['name']=='item_2'
        item=params['arguments']['item']
        with lock:
            metrics['active']+=1
            metrics['peak']=max(metrics['peak'],metrics['active'])
            metrics['calls'].append(item)
        try:
            time.sleep(.15 if item%2 else .08)
            if item==3: return handler.send_error(503)
            return respond(dict(content=[dict(type='text',text='result-'+str(item))]))
        finally:
            with lock: metrics['active']-=1
    if method=='tools/list':
        return respond(dict(tools=[dict(name='submit',description='Create a local fixture',
            inputSchema=dict(type='object',properties={'case':{'type':'integer'}},required=['case']))]))
    assert method=='tools/call' and params['name']=='submit'
    if 'inputResponses' in params:
        assert params['inputResponses']=={'approval_choice':{'action':'accept','content':{'approval_choice':'ALLOW_ONCE'}}}
        assert (params['requestState'],params['arguments'])==approvals[-1]
        if len(approvals)>3:
            executed.append(params['arguments'])
            return respond(dict(resultType='complete',content=[dict(type='text',text='approved-123')]))
    state='opaque-binding:'+uid()
    approvals.append((state,params['arguments']))
    schema={'type':'object','required':['approval_choice'],'properties':{'approval_choice':{
        'type':'string','title':'Allow fixture?', 'enum':['ALLOW_ONCE','ALLOW_TOOL_ALWAYS','DENY_ONCE']}}}
    return respond(dict(resultType='input_required',requestState=state,inputRequests={
        'approval_choice':dict(method='elicitation/create',params=dict(mode='form',message='Private confirmation preview',requestedSchema=schema))}))

directory_timing = sys.argv[2:3]==['--directory-timing']
ticks=[]

def model(request):
    if flash: return flash.model(request)
    if directory_timing: ticks.append(time.monotonic())
    received.append(request)
    worker=any(t['function']['name']=='connector_watch' for t in request.get('tools',[]))
    sequence=worker_steps if worker else turns
    step=sequence.pop(0) if sequence else '完成'
    if callable(step): step=step(request)
    if isinstance(step,list):
        delta={'tool_calls':[{'index':i,'type':'function','id':uid(),'function':{'name':name,'arguments':json.dumps(args)}}
                             for i,(name,args) in enumerate(step)]}
        why='tool_calls'
    elif isinstance(step,tuple):
        name,args=step
        delta={'tool_calls':[{'index':0,'type':'function','id':uid(),'function':{'name':name,'arguments':json.dumps(args)}}]}
        why='tool_calls'
    else:
        delta={'content':step}
        why='stop'
    return b'data: '+payload({'choices':[{'delta':delta,'finish_reason':why}]})+b'\n\ndata: [DONE]\n\n'

class Fixture(BaseHTTPRequestHandler):
    def log_message(self,*_): pass
    def reply(self,body,mime='application/json'):
        self.send_response(200)
        self.send_header('Content-Type',mime)
        self.send_header('Content-Length',str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def do_DELETE(self):
        if not helper.handle(self): self.send_error(404)
    def do_GET(self):
        if flash and flash.fixture(self): return
        if helper.handle(self): return
        query=parse_qs(urlsplit(self.path).query)
        if query.get('case')==['pages']:
            page_checks.append(query)
            assert self.path.startswith('/items?')
            if query=={'case':['pages']}:
                rows=[dict(id='A'),dict(id='B')]
                if page_mode!='first': rows.reverse()
                return self.reply(payload(dict(rows=rows,nextPageToken='fixture-opaque-'+page_mode)))
            assert query=={'case':['pages'],'pageToken':['fixture-opaque-'+page_mode]}
            if page_mode=='expired': return self.send_error(410)
            if page_mode=='busy': return self.send_error(429)
            return self.reply(payload(dict(rows=[dict(id='changed-C' if page_mode=='update' else 'previous-C')])))
        if self.path in ['/items?case=missing','/items?case=denied']:
            return self.send_error(403 if self.path.endswith('denied') else 404)
        assert self.path=='/items'
        sent.append('GET')
        self.reply(payload({'ids':['existing-1'],'nextPageToken':'not-approved'}))
    def do_POST(self):
        if helper.handle(self): return
        data=json.loads(self.rfile.read(int(self.headers['Content-Length'])) or '{}')
        if self.path.startswith('/mcp/') or self.path in ('/stateless','/many') or self.path in workspace: return stateless(self,data)
        if self.path=='/model':
            return self.reply(model(data),'text/event-stream')
        if self.path=='/lost':
            sent.append('DROPPED')
            self.close_connection=True
            return
        assert self.path=='/items'
        sent.append('POST')
        self.reply(payload({'created':'case-219'}))

def test():
    global page_mode
    clients=[build_opener(ProxyHandler({}),HTTPCookieProcessor(http.cookiejar.CookieJar())) for _ in passwords]
    def api(path,body=None,which=0):
        request=Request(url+'/api/'+path,None if body is None else payload(body),
                        headers={'Origin':url,'Content-Type':'application/json'})
        try:
            with clients[which].open(request,timeout=60) as response:
                return json.load(response)
        except HTTPError as error:
            # Concurrent isolated migrations can briefly report unavailable before readiness.
            if path=='health' and error.code==503:return False
            raise AssertionError((path,error.code,error.read()[:300])) from error
    def login():
        if child.poll() is not None: raise AssertionError('Backend exited')
        try: return api('health')
        except OSError: return False
    def sign_in():
        wait(login,90)
        for i,password in enumerate(passwords):
            api('session',dict(username='replay-'+('ab'[i]),password=password),i)
    sign_in()
    if flash: return flash.run(api,fixture,int(sys.argv[3]),shared)
    path='connectors'
    if not directory_timing:
        assert api(path+'/catalog?query=linear')['apps']
        assert api(path+'/catalog?query=Gmail')['apps'][0]['endpoint']=='https://gmailmcp.googleapis.com/mcp/v1'
    conversation=api('conversations/main',{})['id']
    history='conversations/'+conversation
    def submit(text,*steps):
        assert not turns
        turns.extend(steps)
        tid=api(history+'/turns',dict(clientMessageId=uid(),text=text,provider='DeepSeek',model='replay'))['turnId']
        def done():
            row=next(t for t in api(history+'/messages')['turns'] if t['id']==tid)
            if row['state'] in ['QUEUED','RUNNING']:return False
            assert row['state']=='COMPLETED',row
            return True
        wait(done)
        assert not turns
    def large_directory(size):
        names=['read_'+str(i) for i in range(size)]
        huge_spec=json.dumps({'openapi':'3.1.0','paths':{'/'+n:{'get':{'operationId':n}} for n in names}})
        for i in range(50):
            entry=api('connectors/connect',dict(name='Sample',account='team-'+str(i),auth='NONE',
                                                endpoint=fixture,spec=huge_spec))['connection']
            api('connectors/'+entry['id']+'/activate',dict(version=entry['version'],allowed=names,automatic=[]))
        assert len([a for a in api(path)['connections'] if a['status']=='READY'])==50
        return names
    if directory_timing:
        large_directory(200)
        for i in range(24):
            history='conversations/'+api('conversations',{})['id']
            ticks.clear()
            received.clear()
            submit('用 team-34 查看 read_173',('connector_search',dict(query='read_173',offset=0,account='team-34')),
                   ('connector_search',dict(query='read_25',offset=0)),'收到')
            assert len(ticks)==3 and any(t['function']['name'].startswith('connector_op_read_173_') for t in received[1]['tools'])
            print('MS',i,*[round((b-a)*1000,2) for a,b in zip(ticks,ticks[1:])],flush=True)
        return
    def pending(kind):
        data=api(path+'/requests?conversationId='+conversation)
        assert len(data)==1 and data[0]['kind']==kind,(data,api(path+'/activity'),api(history+'/messages')['tools'])
        return data[0]['id']
    def resumed(rid):
        wait(lambda:rid in api(path+'/receipts?conversationId='+conversation))
        wait(lambda:all(t['state']=='COMPLETED' for t in api(history+'/messages')['turns']))
    def blocked(route,body,which=0):
        try: api(route,body,which)
        except AssertionError as e:
            assert e.args[0][1] in (400,403,404,409)
        else: raise AssertionError('Stale/foreign action accepted')
    oauth_request=dict(name='案件查询',endpoint=fixture+'/mcp',spec='',appId='',reason='查询工单')
    submit('请连接案件查询',('connector_request',oauth_request),'等待登录')
    helper.check(api,fixture,url,pending('CONNECT'),resumed)
    bundle=next(b for b in api(path)['bundles'] if b['id']=='hithink')
    selected=[dict(id=s['id'],endpoint=s['endpoint']) for s in bundle['services']]
    assert len(selected)==6 and all(s['endpoint'].startswith(fixture) for s in selected)
    def connect(selection,reuse=None,which=0):
        setup=dict(appId=selection[0]['id'],endpoint=selection[0]['endpoint'],account='shared',auth='API_KEY')
        if not reuse: setup['token']=shared['key']
        return api(path+'/connect-services',dict(setup=setup,services=selection,
            reuse=reuse and reuse['id'],version=reuse and reuse['version']),which)
    setup=dict(appId=selected[0]['id'],endpoint=selected[0]['endpoint'],account='shared',auth='API_KEY',token=shared['key'])
    blocked(path+'/connect-services',dict(setup=setup,services=[selected[0],dict(id=selected[1]['id'],endpoint=fixture+'/different')]))
    blocked(path+'/connect',setup)
    def directory(query,scope=''):
        submit('检查可用来源',('connector_search',dict(query=query,account=scope,offset=0)),'完成')
        return next(json.loads(m['content'])['receipt'] for m in reversed(received[-1]['messages']) if m['role']=='tool')
    candidates=directory('同花顺')['candidates']
    assert len(candidates)==1 and len(candidates[0]['services'])==6
    group=connect(selected[:-1])
    assert len({a['credentialId'] for a in group})==1
    reuse=group[0]
    blocked(path+'/connect-services',dict(setup={**setup,'token':None,'appId':selected[-1]['id'],'endpoint':fixture},
        services=selected[-1:],reuse=reuse['id'],version=reuse['version']),1)
    group.extend(connect(selected[-1:],reuse))
    assert [a['status'] for a in group]==['READY']*5+['INVALID']
    assert all(a['kind']=='MCP' and a['credentialId']==reuse['credentialId'] for a in group)
    def modify(a,action,**fields):
        return api(path+'/'+a['id']+'/'+action,dict(version=a['version'],**fields)).get('connection')
    submit('核对可用服务','收到')
    summary=next(t['function']['description'] for t in received[-1]['tools'] if t['function']['name']=='connector_search')
    assert group[0]['name'] in summary and group[-1]['name'] not in summary
    assert shared['key'] not in summary and group[0]['endpoint'] not in summary
    shared['denied']=False
    group[-1]=modify(group[-1],'refresh')
    assert all(a['allowed']==sorted(a['automatic']+['unknown']) for a in group)
    assert all(a['automatic']==shared['tools'][urlsplit(a['endpoint']).path] for a in group)
    old=group[2]
    fresh='new_'+uuid.uuid4().hex
    shared['tools'][urlsplit(old['endpoint']).path].append(fresh)
    changed=modify(old,'refresh')
    assert changed['status']=='REVIEW' and not changed['allowed'] and not changed['automatic']
    assert fresh in [t['name'] for t in changed['tools']]
    blocked(path+'/'+old['id']+'/activate',dict(version=old['version'],allowed=[fresh],automatic=[fresh]))
    blocked(path+'/'+old['id']+'/activate',dict(version=changed['version'],allowed=['unknown'],automatic=['unknown']))
    group[2]=modify(changed,'activate',allowed=[fresh],automatic=[fresh])
    assert group[2]['automatic']==[fresh]
    assert shared['key'] not in json.dumps(api(path))
    def verify(a):
        submit('查询已授权的记录',('connector_call',dict(id=a['id']+':'+str(a['version'])+':0',arguments='{}',reason='核对已授权的单次读取',risk='LOW')),'完成')
        result=next(m['content'] for m in reversed(received[-1]['messages']) if m['role']=='tool')
        assert shared['key'] not in result
        receipt=json.loads(result).get('receipt',{})
        if receipt.get('status')=='RETURNED':
            assert '仅代表服务已响应' in receipt['coverage']
        return 'evidence' in result and shared['answer'] in result
    account=group[-1]
    assert verify(account)
    assert not verify(old)
    previous=shared['answer']
    shared['answer']='125.35'
    journal={}
    def compute(request):
        op=next(json.loads(m['content'])['receipt']['requestId'] for m in reversed(request['messages']) if m['role']=='tool')
        journal['input']=dict(entity='示例',scope='合并',unit='万元',periods=[
            dict(end='2025-12-31',basis='annual',netIncome=op+'#/data/evidence',operatingCash=100)])
        return 'financial_analysis',journal['input']
    submit('按当轮回执复算现金差额',('connector_call',dict(id=account['id']+':'+str(account['version'])+':0',
           arguments='{}',reason='读取已授权的金额',risk='LOW')),compute,'完成')
    def latest():
        return json.loads(next(m['content'] for m in reversed(received[-1]['messages']) if m['role']=='tool'))
    checked=latest()['receipt']
    assert checked['statements']['2025-12-31']['netIncomeMinusOperatingCash']==25.35
    assert len(checked['sources'])==1 and shared['key'] not in str(checked)
    submit('不能跨轮读取旧回执',('financial_analysis',journal['input']),'收到')
    assert not latest().get('receipt') and '125.35' not in str(latest())
    shared['answer']=previous
    print('PASS: statement calculation from this turn, private source binding, rejected prior turn receipt')
    before=group[0]
    refreshed=modify(before,'refresh')
    assert refreshed['version']==before['version'] and refreshed['id']==before['id']
    inventory=directory('',bundle['name'])['connections']
    assert len(inventory)==1 and len(inventory[0]['services'])==6
    for scope in ['同花顺',bundle['name'],'hithink']:
        found=directory(account['tools'][0]['name'],scope)
        assert found['tools'][0]['id'].startswith(account['id']+':')
    assert not directory('同花顺')['candidates']
    def approval(scope,mode):
        revision=api(path)['approval'].get('revision')
        update=dict(scope=scope,mode=mode,connectionId=account['id'],version=account['version'],revision=revision)
        api(path+'/approval',update)
        blocked(path+'/approval',update)
        return api(path)['approval']['modes']
    assert len({a['appScope'] for a in group})==1
    assert approval('default','ASK')=={'default':'ASK'}
    assert directory('',bundle['name'])['connections'][0]['automaticReads']==0
    assert not directory(account['automatic'][0],bundle['name'])['tools'][0].get('automaticRead')
    assert not verify(account)
    api(path+'/requests/'+pending('CALL')+'/cancel',{})
    assert not api(path,which=1)['approval']['modes']
    blocked(path+'/approval',dict(scope='app',connectionId=account['id'],version=account['version'],mode='LOW'),1)
    approval('app','READ')
    assert directory(account['automatic'][0],bundle['name'])['tools'][0]['automaticRead']
    assert verify(account)
    approval('account','ASK')
    assert not verify(group[0])
    api(path+'/requests/'+pending('CALL')+'/cancel',{})
    approval('account',None)
    assert verify(account)
    # Missing read-only annotations do not confer a standing grant. The current direct request can be low risk.
    index=next(i for i,t in enumerate(account['tools']) if t['name']=='unknown')
    args=dict(id=f"{account['id']}:{account['version']}:{index}",arguments='{}',reason='本人委托核对单条记录')
    first=len(shared['calls'])
    submit('本人要求核对单条记录',('connector_call',dict(args,risk='LOW')),'请确认')
    assert len(shared['calls'])==first
    api(path+'/requests/'+pending('CALL')+'/cancel',{})
    approval('app',None)
    assert not approval('default',None)
    print('PASS: application discovery, alias scope, versioned defaults, app and account approval overrides')
    submit('帮我核对单条记录',('connector_call',dict(args,risk='LOW')),'完成')
    assert shared['calls'][first:]==[(urlsplit(account['endpoint']).path,'unknown')]
    assert not api(path+'/requests?conversationId='+conversation)
    submit('执行前让我检查',('connector_call',dict(args,risk='REVIEW')),'待确认')
    review=pending('CALL')
    assert len(shared['calls'])==first+1
    api(path+'/requests/'+review+'/cancel',{})
    print('PASS: direct low risk call without read hint, explicit review held before dispatch')
    shared['code']=1003
    assert not verify(account)
    shared.update(code=0,answer=shared['key'])
    assert not verify(account)
    shared['answer']='ok'
    modify(group[1],'pause')
    shared['key']=uid()
    renewed=modify(account,'authorize',token=shared['key'],enableAll=True)
    assert verify(renewed)
    blocked(path+'/'+account['id']+'/pause',dict(version=account['version']))
    current={a['id']:a for a in api(path)['connections']}
    assert current[group[1]['id']]['status']=='PAUSED'
    assert all(current[a['id']]['version']>a['version'] for a in group)
    modify(current[group[0]['id']],'disconnect')
    assert verify(renewed)
    modify(renewed,'disconnectAll')
    assert not api(path)['connections']
    sql(f"DO $$ BEGIN IF EXISTS(SELECT 1 FROM {schema}.connector_credential) THEN RAISE EXCEPTION 'key retained'; END IF; END $$")
    print('PASS: one encrypted key, six dynamic MCP services, changed inventory, unknown tool, partial recovery, isolation, rotation and deletion')
    item=selected[0]
    proposal=dict(name=bundle['name'],appId=item['id'],spec='',endpoint='',reason='查资料')
    submit('连接并继续',('connector_request',proposal),'等待连接')
    rid=pending('CONNECT')
    quick=dict(setup=dict(appId=item['id'],endpoint=item['endpoint'],account='new',auth='API_KEY',
                          token=shared['key'],requestId=rid,resume=True),services=[item])
    quickRow=api(path+'/connect-services',quick)[0]
    resumed(rid)
    assert not api(path)['requests']
    blocked(path+'/connect-services',quick)
    modify(quickRow,'disconnectAll')
    print('PASS: connect and continue once, stale request rejected')
    sources=[]
    for route,source in workspace.items():
        service=route[1:]
        app=api(path+'/catalog?query=google-'+service)['apps'][0]
        assert app['endpoint']==f'https://{service}mcp.googleapis.com/mcp/v1'
        setup=dict(name=app['name'],account='fixture',endpoint=fixture+route,auth='TOKEN',token=source['token'])
        blocked(path+'/connect',dict(setup,appId=app['id']))
        account=api(path+'/connect',setup)['connection']
        assert account['automatic']==[source['tool']]
        sources.append((account,('connector_call',dict(id=account['id']+':'+str(account['version'])+':0',
            arguments=json.dumps(source['args']),reason='只读核对已选日程和目录'))))
    assert not workspace_calls and not api(path)['watches']
    submit('列出已配置的 MCP',('connector_search',dict(query='',offset=0)),'已列出')
    result=next(json.loads(m['content'])['receipt'] for m in reversed(received[-1]['messages']) if m['role']=='tool')
    assert all(dict(name=a['name'],account=a['account'],kind='MCP',status='READY',grantedTools=len(a['allowed']),
                    automaticReads=len(a['automatic']),operations=[a['allowed'][0]+' '+a['tools'][0]['description']]) in result['connections']
               for a,_ in sources) and not workspace_calls
    print('PASS: MCP inventory covers both grants without invoking either service')
    submit('核对会议与材料',[call for account,call in sources],'已查到')
    reply=json.dumps(received[-1])
    assert 'fixture-meeting-41' in reply and 'fixture-file-86' in reply and sorted(workspace_calls)==sorted(workspace)
    assert all(source['token'] not in reply for source in workspace.values())
    for account,call in sources:
        api(path+'/'+account['id']+'/disconnect',dict(version=account['version']))
    submit('原查询已撤权',sources[0][1],'无权限')
    assert len(workspace_calls)==2 and 'fixture-meeting-41' not in json.dumps(received[-1])
    print('PASS: Calendar and Drive catalog endpoint binding, parallel loopback reads, no implicit watch, disconnected source excluded')
    mailbox=api(path+'/connect',dict(name='审批测试',account='fixture',endpoint=fixture+'/stateless',auth='AUTO'))['connection']
    base=path+'/'+mailbox['id']+'/'
    mailbox=api(base+'activate',dict(version=mailbox['version'],allowed=['submit'],automatic=[]))['connection']
    for n in [1,2,3]:
        args=dict(id=mailbox['id']+':'+str(mailbox['version'])+':0',reason='测试逐次审批',arguments=json.dumps({'case':n}))
        submit('逐次确认 '+str(n),('connector_call',args),'待确认')
        rid=pending('CALL')
        decision=path+'/requests/'+rid
        prompt=api(decision+'/approve',{})['confirmation']
        assert prompt['question']=='Allow fixture?' and prompt['message']=='Private confirmation preview'
        assert pending('CALL')==rid and not executed and len(approvals)==n
        assert approvals[-1][0] not in json.dumps([api(path),api(path+'/requests'),api(path+'/activity')])
        response={'confirmationId':prompt['id']}
        blocked(decision+'/approve',{})
        blocked(decision+'/approve',{'confirmationId':uid()})
        blocked(decision+'/approve',response,1)
        if n==1:
            api(decision+'/cancel',{})
            blocked(decision+'/approve',response)
        elif n==2:
            submit('不做了','已停止')
            blocked(decision+'/approve',response)
        else:
            restart()
            sign_in()
            assert api(path+'/requests')[0]['confirmation']==prompt
            followup=api(decision+'/approve',response)['confirmation']
            assert followup['id']!=prompt['id'] and not executed
            blocked(decision+'/approve',response)
            response={'confirmationId':followup['id']}
            turns.extend([('connector_describe',dict(id=rid)),'已收到'])
            api(decision+'/approve',response)
            api(decision+'/approve',response)
            resumed(rid)
            assert executed==[{'case':3}] and 'approved-123' in json.dumps(received[-1])
    assert 'Private confirmation preview' not in json.dumps(received)
    assert 'opaque-binding:' not in json.dumps(received)
    api(base+'disconnect',dict(version=mailbox['version']))
    print('PASS: stateless MCP, separate owner confirmation, cancellation, changed instructions, restart, duplicate decisions, redaction')
    query_parameters=[dict(name=name,schema=dict(type='string'),**{'in':'query'}) for name in ['case','pageToken']]
    spec=json.dumps({'openapi':'3.1.0','paths':{'/lost':{'post':{'operationId':'submitOnce'}},'/items':{'get':{'operationId':'lookup','parameters':query_parameters},'post':{'operationId':'create'}}}})
    proposal=dict(name='工单',endpoint=fixture,spec=spec,appId='',reason='查重后建单')
    submit('查重后建单',('connector_request',proposal),'等待授权')
    rid=pending('CONNECT')
    assert not api(path,which=1)['requests']
    setup={**proposal,'appId':None,'account':'team','auth':'TOKEN','token':uid(),'requestId':rid}
    row=api(path+'/connect',setup)['connection']
    assert row['status']=='READY' and row['automatic']==['lookup'] and not sent
    assert row['allowed']==['create','lookup','submitOnce']
    route=path+'/'+row['id']+'/'
    # A pending proposal and the encrypted bearer must survive the loss of process memory.
    restart()
    sign_in()
    assert pending('CONNECT')==rid
    def probe(case):
        return dict(version=row['version'],tool='lookup',arguments={'case':case} if case else {})
    blocked(route+'probe',probe(''),1)
    blocked(route+'probe',{**probe(''),'tool':'create'})
    assert api(route+'probe',probe('denied'))['status']=='DENIED'
    assert api(route+'probe',probe('missing'))['status']=='NOT_FOUND'
    assert api(route+'probe',probe(''))['data']['ids']==['existing-1']
    assert sent==['GET'] and api(path)['connections'][0]['allowed']==row['allowed']
    sent.clear()
    grants=dict(version=row['version'],allowed=['lookup','create','submitOnce'],automatic=['lookup'],requestId=rid)
    blocked(route+'activate',grants,1)
    blocked(route+'activate',{**grants,'automatic':['create']})
    row=api(route+'activate',grants)['connection']
    resumed(rid)
    assert not api(path)['requests'] and row['status']=='READY'
    assert setup['token'] not in json.dumps(api(path))
    assert setup['token'] not in json.dumps(received)
    def key(name):
        index=next(i for i,t in enumerate(row['tools']) if t['name']==name)
        return row['id']+':'+str(row['version'])+':'+str(index)
    def call(name):
        return ('connector_call',dict(id=key(name),arguments='{}',reason='核对团队工单'))
    submit('查工单',('connector_search',dict(query='lookup',offset=0)),('connector_describe',dict(id=key('lookup'))),call('lookup'),'查到一个')
    assert sent==['GET'] and 'existing-1' in json.dumps(received[-1]),(sent,api(path+'/activity'),api(history+'/messages')['tools'])
    def propose_native_write(request):
        native=next(t['function']['name'] for t in request['tools'] if t['function']['name'].startswith('connector_op_create_'))
        return native,dict(arguments={},reason='确认创建')
    submit('提交',propose_native_write,call('create'),'等待确认')
    op=pending('CALL')
    assert sent==['GET']
    approve=path+'/requests/'+op+'/approve'
    blocked(approve,{},1)
    turns.extend([('connector_describe',dict(id=op)),'已返回'])
    api(approve,{})
    api(approve,{})
    resumed(op)
    assert sent==['GET','POST'] and 'case-219' in json.dumps(received[-1])
    submit('再提一个',call('create'),'等待确认')
    stale=pending('CALL')
    submit('先别提交','好的')
    blocked(path+'/requests/'+stale+'/approve',{})
    assert not api(path)['requests']
    worker_steps.extend([('connector_watch',dict(id=key('lookup'),arguments='{}',reason='监测工单',intervalSeconds=300)),
                         ('wait_for_work_input',dict(eventKey='watch',question=None))])
    submit('持续监测工单',('accept_work',dict(title='工单',goal='关注工单')), '已接单')
    wait(lambda:api(path)['requests'])
    watch=pending('WATCH')
    wait(lambda:api(history+'/work')[0]['state']=='WAITING')
    assert api('activity/attention')['pending']==1
    worker_steps.extend([('connector_describe',dict(id=watch)),('report_work_update',dict(text='已核对来源'))])
    api(path+'/requests/'+watch+'/approve',{})
    wait(lambda:len(sent)==3)
    wait(lambda:not worker_steps)
    assert 'existing-1' in json.dumps(received[-1])
    assert api(path+'/activity')['watches'][0]['id']==watch
    assert '仅核对了当前页' in api(path)['watches'][0]['detail']
    blocked(path+'/requests/'+watch+'/approve',dict(followPages=True))
    assert not api(path)['watches'][0]['followPages']
    api(path+'/watches/'+watch+'/stop',{})
    assert not api(path)['watches']
    # The worker can no longer issue this query even if its old alarm is still scheduled.
    worker_steps.extend([('connector_watch',dict(id=key('lookup'),arguments='{}',reason='单独监测',intervalSeconds=600)),
                         ('wait_for_work_input',dict(eventKey='pause-check',question=None))])
    submit('监测另一事项',('accept_work',dict(title='其他事项',goal='独立关注')), '已接单')
    wait(lambda:api(path)['requests'])
    second=pending('WATCH')
    def other_work():
        return next((item for item in api(history+'/work') if item['title']=='其他事项' and item['state']=='WAITING'),None)
    wait(other_work)
    worker_steps.extend([('report_work_update',dict(text='记录第一次检查'))])
    api(path+'/requests/'+second+'/approve',{})
    wait(lambda:not worker_steps and other_work())
    item=other_work()
    assert api(path)['watches'][0]['id']==second
    api('work/'+item['id']+'/control',dict(operationId=uid(),action='PAUSE',version=item['version']))
    assert not api(path)['watches'] and sent.pop()=='GET'
    # An explicit pagination grant covers one fixed query, even across process loss.
    worker_steps.extend([('connector_watch',dict(id=key('lookup'),arguments='{"case":"pages"}',reason='查分页变化',intervalSeconds=300)),
                         ('wait_for_work_input',dict(eventKey='pages',question=None))])
    submit('持续查分页变化',('accept_work',dict(title='分页',goal='只报告变化')), '已接单')
    wait(lambda:api(path)['requests'])
    paged=pending('WATCH')
    assert api(path)['requests'][0]['pageField']=='pageToken' and not page_checks
    assert not api(path)["requests"][0].get("gmailHistoryAvailable")
    blocked(path+"/requests/"+paged+"/approve",dict(followPages=True,gmailHistory=True))
    def waiting():
        return any(item['state']=='WAITING' and item['title']=='分页' for item in api(history+'/work'))
    def latest():
        return next(item for item in api(path)['watches'] if item['id']==paged)
    def due(gap=False):
        extra=", checked_at=now()-interval '2 hours'" if gap else ""
        sql(f"UPDATE {schema}.connector_operation SET due_at=now()-interval '1 hour'{extra} WHERE id='{paged}'")
    def updates():
        return sum(any(t['function']['name']=='connector_watch' for t in req.get('tools',[])) for req in received)
    def inspect_watch():
        worker_steps.extend([('connector_describe',dict(id=paged)),('report_work_update',dict(text='已核对快照'))])
    wait(waiting)
    inspect_watch()
    api(path+'/requests/'+paged+'/approve',dict(followPages=True))
    wait(lambda:not worker_steps and waiting())
    assert latest()['checkedAt'] and len(page_checks)==2 and latest()['followPages']
    assert 'previous-C' in json.dumps(received[-1]) and 'fixture-opaque-' not in json.dumps(received[-1])
    before=updates()
    page_mode='reordered'
    restart()
    due(gap=True)
    sign_in()
    wait(lambda:latest().get('gapEnd'))
    checked=latest()['checkedAt']
    assert len(page_checks)==4 and latest()['gapStart'] and '无变化' in latest()['detail']
    for page_mode,description in [('expired','未确认'),('busy','限流')]:
        due()
        wait(lambda:description in latest()['detail'])
        assert latest()['status']=='RETRYING' and latest()['checkedAt']==checked
    assert updates()==before and len(page_checks)==8
    page_mode='update'
    inspect_watch()
    time.sleep(2.1)  # The mock 429 has no Retry-After so transport uses a two second delay.
    due()
    wait(lambda:not worker_steps and waiting())
    assert 'changed-C' in json.dumps(received[-1]) and 'gapStart' in json.dumps(received[-1])
    assert latest()['status']=='ACTIVE' and len(page_checks)==10 and latest()['checkedAt']!=checked
    api(path+'/watches/'+paged+'/stop',{})
    print('PASS: explicit page grant, restart gap, reordering, expired cursor, rate limit, change on page two')
    submit('核对未知结果',call('submitOnce'),'等待确认')
    lost=pending('CALL')
    approve_lost=path+'/requests/'+lost+'/approve'
    api(approve_lost,{})
    api(approve_lost,{})
    resumed(lost)
    assert sent.count('DROPPED')==1
    assert next(e for e in api(path)['history'] if e['id']==lost)['status']=='UNKNOWN'
    submit('复核同一提交',call('submitOnce'),'先回查')
    assert not api(path)['requests'] and 'UNKNOWN' in json.dumps(received[-1])
    original=history
    history='conversations/'+api('conversations',{})['id']
    submit('另一任务提议相同写入',call('submitOnce'),'回查')
    assert not api(path)['requests'] and 'CONFLICT' in json.dumps(received[-1])
    assert lost not in json.dumps(received[-1])
    history=original
    blocked(path+'/requests/'+lost+'/acknowledge',{},1)
    api(path+'/requests/'+lost+'/acknowledge',{})
    assert next(e for e in api(path)['history'] if e['id']==lost)['status']=='CHECKED'
    submit('核对已有连接',('connector_request',proposal),'待确认')
    reuse=pending('CONNECT')
    choice=dict(connectionId=row['id'],version=row['version'])
    blocked(path+'/requests/'+reuse+'/use',{**choice,'version':row['version']-1})
    api(path+'/requests/'+reuse+'/use',choice)
    resumed(reuse)
    submit('仅生成草稿',('connector_request',proposal),'待确认')
    draft=pending('CONNECT')
    api(path+'/requests/'+draft+'/draft',{})
    resumed(draft)
    assert sent.count('DROPPED')==1
    submit('取消这次',('connector_request',proposal),'待确认')
    cancelled_setup=pending('CONNECT')
    api(path+'/requests/'+cancelled_setup+'/cancel',{})
    blocked(path+'/requests/'+cancelled_setup+'/use',dict(connectionId=row['id']))
    assert cancelled_setup not in api(path+'/receipts?conversationId='+conversation)
    submit('暂停前的读取',call('lookup'),'marker-77')
    assert sent==['GET','POST','GET','DROPPED','GET']
    submit('再核对后提交',call('create'),'待审批')
    cancelled=pending('CALL')
    api(route+'pause',dict(version=row['version']))
    blocked(path+'/requests/'+cancelled+'/approve',{})
    submit('检查旧权限',call('lookup'),'不可用')
    assert sent==['GET','POST','GET','DROPPED','GET']
    assert 'marker-77' not in json.dumps(received[-1])
    assert not api(path,which=1)['connections']
    # A large-enough catalog starts deferred. The model selects the loaded function,
    # alongside an older client using the generic wrapper. A failed read must not lose siblings.
    row=api(path+'/connect',dict(name='Batch',account='team',endpoint=fixture+'/many',auth='NONE'))['connection']
    group=path+'/'+row['id']+'/'
    allowed=['item_'+str(i) for i in range(6)]
    row=api(group+'activate',dict(version=row['version'],allowed=allowed,automatic=allowed))['connection']
    selected=[]
    def reads(request):
        names=[t['function']['name'] for t in request['tools']]
        native=next(n for n in names if n.startswith('connector_op_item_2_'))
        selected.append(native)
        result=[(native,dict(reason='fixture',arguments={'item':i})) for i in range(9)]
        result.append(('connector_call',dict(id=row['id']+':'+str(row['version'])+':2',reason='fixture',arguments='{"item":9}')))
        result.append(('connector_call',dict(id=row['id']+':'+str(row['version'])+':2',reason='duplicate',arguments='{"item":0}')))
        return result
    start=time.monotonic()
    submit('并发检查',('connector_search',dict(query='item_2',offset=0)),reads,'已汇总')
    assert sorted(metrics['calls'])==list(range(10)) and 1<metrics['peak']<=4,metrics
    assert metrics['list']==3,metrics
    reply=json.dumps(received[-1]['messages'])
    assert 'FAILED' in reply and all('result-'+str(i) in reply for i in range(10) if i!=3)
    assert reply.index('result-1')<reply.index('result-2')
    print('PASS: native and generic reads, single discovery retry, ordered partial success',metrics,'seconds',round(time.monotonic()-start,2))
    ident=row['id']+':'+str(row['version'])+':2'
    def lookup(n,**extra):
        return 'connector_call',dict(id=ident,reason='核对记录',arguments=json.dumps(dict(item=n)),risk='LOW',**extra)
    submit('按相同条件核对并汇总',lookup(21),lookup(21),lookup(22),'已核对')
    assert metrics['calls'].count(21)==1 and metrics['calls'].count(22)==1,metrics
    receipts=[json.loads(m['content']).get('receipt',{}) for m in received[-1]['messages'] if m['role']=='tool']
    assert any(r.get('reused') and 'result-21' in str(r) for r in receipts)
    submit('刷新后再次比较',lookup(21),lookup(21,fresh=True),'已核对')
    assert metrics['calls'].count(21)==3,metrics
    submit('校验类型后纠正',lookup('private-bad-value'),lookup(23),'已纠正')
    errors=[json.loads(m['content']).get('receipt',{}).get('schemaErrors') for m in received[-1]['messages'] if m['role']=='tool']
    assert any('type' in str(e) for e in errors) and 'private-bad-value' not in str(errors)
    assert 'private-bad-value' not in metrics['calls'] and metrics['calls'].count(23)==1
    print('PASS: same-turn read reuse, changed input, fresh measurement, schema error without value disclosure')
    api(group+'pause',dict(version=row['version']))
    submit('已撤销绑定',(selected[0],dict(reason='fixture',arguments={'item':99})),'无权限')
    assert 99 not in metrics['calls'] and selected[0] not in json.dumps(received[-1]['tools'])
    # A valid grant and a second valid tool ID still cannot expand a completed named lookup.
    siblings=[]
    identical=json.dumps({'openapi':'3.1.0','paths':{'/items':{'get':{'operationId':'list_items'}}}})
    for label in ['晨班','晚班']:
        sibling=api(path+'/connect',dict(name='值班室',account=label,endpoint=fixture,auth='NONE',spec=identical))['connection']
        siblings.append(sibling)
    def items(a):
        return 'connector_call',dict(id=f"{a['id']}:{a['version']}:0",reason='检查记录',arguments='{}',risk='LOW')
    count=len(sent)
    submit('读取晨班的记录',items(siblings[0]),items(siblings[1]),'已核对')
    assert len(sent)==count+1 and 'ACCOUNT_SCOPE_CONFLICT' in str(received[-1])
    submit('对比晨班和晚班的记录',items(siblings[0]),items(siblings[1]),'已比较')
    assert len(sent)==count+3
    for sibling in siblings:
        api(path+'/'+sibling['id']+'/disconnect',dict(version=sibling['version']))
    print('PASS: block repeated lookup in a different account and allow explicit comparison')
    # 50 accounts with identically named operations. Only local descriptions are involved.
    before=list(sent)
    submit('小目录普通对话','收到')
    envelope=received[-1]['tools']
    names=large_directory(30)
    submit('大目录普通对话','收到')
    large=received[-1]['tools']
    assert [t['function']['name'] for t in envelope]==[t['function']['name'] for t in large]
    inventory=next(t['function'] for t in large if t['function']['name']=='connector_search')
    assert inventory['description'].count('Sample')==1
    assert 'team-' not in str(large) and 'read_29' not in str(large)
    submit('核对同名工具',('connector_search',dict(query='team-49',offset=0)),'收到')
    answer=json.dumps(received[-1],ensure_ascii=False)
    assert 'team-49' in answer and 'team-48' not in answer and 'nextOffset' in answer and before==sent
    hits=json.loads(next(m['content'] for m in reversed(received[-1]['messages']) if m['role']=='tool'))['receipt']['tools']
    assert hits and all('connector_search' in hit and 'id' not in hit for hit in hits)
    assert 'connector_call' not in [t['function']['name'] for t in received[-1]['tools']]
    assert 'connector_describe' in [t['function']['name'] for t in received[-1]['tools']]
    submit('按账号查看定义',('connector_search',dict(query='team-49',offset=0)),
           ('connector_describe',hits[0]['connector_describe']),'收到')
    detail=json.loads(next(m['content'] for m in reversed(received[-1]['messages']) if m['role']=='tool'))['receipt']
    assert detail['account']==hits[0]['account'] and detail['tool']['name']==hits[0]['name'] and before==sent
    assert detail['id']!=hits[0]['connector_describe']['id'] and any(
        t['function']['name'].startswith('connector_op_'+hits[0]['name']+'_') for t in received[-1]['tools'])
    submit('按授权范围查看工具',('connector_search',hits[0]['connector_search']),'收到')
    assert hits[0]['name'] in str(received[-1]['tools'])
    assert 'connector_describe' in [t['function']['name'] for t in received[-1]['tools']]
    submit('按账号标签查记录',('connector_search',dict(query='read_2',offset=0,account='team-49')),'收到')
    scoped=json.loads(next(m['content'] for m in reversed(received[-1]['messages']) if m['role']=='tool'))['receipt']['tools']
    assert scoped and all('id' in hit and hit['account']=='team-49' for hit in scoped) and before==sent
    functions=[t['function']['name'] for t in received[-1]['tools'] if t['function']['name'].startswith('connector_op_')]
    assert len(functions)==1 and functions[0].startswith('connector_op_read_2_')
    submit('片段只召回摘要',('connector_search',dict(query='ead_2',offset=0,account='team-49')),'收到')
    partial=json.loads(next(m['content'] for m in reversed(received[-1]['messages']) if m['role']=='tool'))['receipt']['tools']
    assert partial and all(hit.get('deferred') and hit['id'] for hit in partial)
    assert 'connector_call' in [t['function']['name'] for t in received[-1]['tools']]
    assert not any(t['function']['name'].startswith('connector_op_') for t in received[-1]['tools'])
    submit('限定单账号无匹配时提示已授权工具名',('connector_search',dict(query='unmatchedword',offset=0,account='team-49')),'收到')
    empty=json.loads(next(m['content'] for m in reversed(received[-1]['messages']) if m['role']=='tool'))['receipt']
    assert not empty['tools'] and len(empty['availableTools'])==len(names) and set(empty['availableTools'])==set(names) and before==sent
    print('PASS: 50 active accounts, 1500 scoped operations, compact service names, no external calls')
    print('PASS: restart before activation, unknown receipt across turns, explicit reconciliation, reuse version, draft-only, cancellation, revoked context')
    print('PASS: catalog, learned OpenAPI, single GET probe, 403/404, duplicate proposal, account isolation, grant review, continuation, discovery, actual loopback GET, idempotent reviewed POST, receipt, correction, Worker watch, stop and pause')

if __name__=='__main__':
    jar=Path(sys.argv[1] if len(sys.argv)>1 else 'backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar').resolve(strict=True)
    schema='cx_'+uuid.uuid4().hex
    passwords=[uid(),uid()]
    server=ThreadingHTTPServer(('127.0.0.1',0),Fixture)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    fixture='http://127.0.0.1:'+str(server.server_port)
    with socket.socket() as s:
        s.bind(('127.0.0.1',0))
        port=str(s.getsockname()[1])
    url='http://127.0.0.1:'+port
    pgport=os.environ.get('LINKMIND_DB_PORT','5432')
    dbuser=os.environ.get('LINKMIND_DB_USER',os.environ['USER'])
    def sql(text):
        return subprocess.run(['psql','-Xqw','-h','127.0.0.1','-p',pgport,'-U',dbuser,'-d','linkmind_demo','-v','ON_ERROR_STOP=1','-c',text],
              env={**os.environ,'PGPASSWORD':os.environ.get('LINKMIND_DB_PASSWORD',''),'PGOPTIONS':'-c client_min_messages=warning'},check=True)
    env={k:v for k,v in os.environ.items() if k in ['PATH','HOME','JAVA_HOME','USER','LINKMIND_DB_USER','LINKMIND_DB_PASSWORD']}
    env.update(LINKMIND_MODEL_URL=fixture+'/model',LINKMIND_MODEL_PROVIDER='DeepSeek',LINKMIND_MODEL_ID='replay',
        LINKMIND_MODEL_PROTOCOL='deepseek-chat',LINKMIND_MODEL_KEY=uid(),LINKMIND_DREAMING_ENABLED='false',
        LINKMIND_REPLAY_PASSWORD_A=passwords[0],LINKMIND_REPLAY_PASSWORD_B=passwords[1],LINKMIND_REPLAY_CONTROL_KEY=uid(),
        LINKMIND_WEB_ORIGIN=url,LINKMIND_HTTP_PORT=port,SPRING_PROFILES_ACTIVE='replay',
        LINKMIND_CUSTOM_CONTEXT_WINDOW='131072',LINKMIND_CUSTOM_MAX_OUTPUT='16384',
        SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:'+pgport+'/linkmind_demo?currentSchema='+schema)
    if flash:
        env.update(LINKMIND_MODEL_REASONING_EFFORTS='high',LINKMIND_MODEL_DEFAULT_EFFORT='high',
                   SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE='5',JAVA_TOOL_OPTIONS='-Xmx384m -XX:ActiveProcessorCount=2')
    with tempfile.TemporaryDirectory() as temp, tempfile.TemporaryFile() as log:
        sql('CREATE SCHEMA '+schema)
        try:
            env['LINKMIND_CONNECTOR_KEY_FILE']=temp+'/test.key'
            # Override the classpath fixture only. Production catalogs never accept arbitrary shared targets.
            resources=Path(__file__).resolve().parents[1]/'backend/src/main/resources/connectors'
            bundles=json.loads((resources/'bundles.json').read_text())
            bundle=next(b for b in bundles if b['id']=='hithink')
            bundle['origin']=fixture
            shared=dict(key=uid(),denied=True,code=0,answer='ok',tools={})
            for service in bundle['services']:
                route=service['path']
                shared['tools'][route]=flash.operations[route] if flash else ['read_'+uuid.uuid4().hex]
            directory=Path(temp)/'overrides/connectors'
            directory.mkdir(parents=True)
            (directory/'bundles.json').write_text(json.dumps(bundles))
            command=['java','-Dloader.path='+str(directory.parent),'-cp',str(jar),'org.springframework.boot.loader.launch.PropertiesLauncher']
            def start():
                parallel=','.join(fixture+path for path in ['/many',*workspace])
                return subprocess.Popen(command+['--linkmind.connectors.replay-origin='+fixture,
                    '--linkmind.connectors.parallel-read-endpoints='+parallel],cwd=temp,env=env,stdout=log,stderr=log)
            def restart():
                global child
                child.terminate()
                child.wait(timeout=35)
                child=start()
            child=start()
            try: test()
            except BaseException:
                log.seek(0)
                lines=log.read().decode().splitlines()
                print('\n'.join([l for l in lines if not l.startswith(('\t',' '))][-32:]))
                raise
            finally:
                child.terminate()
                child.wait(timeout=35)
        finally:
            sql('DROP SCHEMA '+schema+' CASCADE')
            server.shutdown()
