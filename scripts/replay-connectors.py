"""Offline connector replay. Only loopback, a fresh temporary schema in linkmind_demo, synthetic accounts."""
import replay_connector_mcp as helper
import json, http.cookiejar, os, socket, subprocess, sys, tempfile, time, threading, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.request import Request, build_opener, HTTPCookieProcessor, ProxyHandler
from urllib.error import HTTPError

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
def model(request):
    received.append(request)
    worker=any(t['function']['name']=='connector_watch' for t in request.get('tools',[]))
    sequence=worker_steps if worker else turns
    step=sequence.pop(0) if sequence else '完成'
    if isinstance(step,tuple):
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
        if helper.handle(self): return
        if self.path in ['/items?case=missing','/items?case=denied']:
            return self.send_error(403 if self.path.endswith('denied') else 404)
        assert self.path=='/items'
        sent.append('GET')
        self.reply(payload({'ids':['existing-1']}))
    def do_POST(self):
        if helper.handle(self): return
        data=json.loads(self.rfile.read(int(self.headers['Content-Length'])) or '{}')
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
    clients=[build_opener(ProxyHandler({}),HTTPCookieProcessor(http.cookiejar.CookieJar())) for _ in passwords]
    def api(path,body=None,which=0):
        request=Request(url+'/api/'+path,None if body is None else payload(body),
                        headers={'Origin':url,'Content-Type':'application/json'})
        try:
            with clients[which].open(request,timeout=20) as response:
                return json.load(response)
        except HTTPError as error:
            raise AssertionError((path,error.code,error.read()[:300])) from error
    def login():
        if child.poll() is not None: raise AssertionError('Backend exited')
        try: return api('session/options')
        except OSError: return False
    def sign_in():
        wait(login,45)
        for i,password in enumerate(passwords):
            api('session',dict(username='replay-'+('ab'[i]),password=password),i)
    sign_in()
    helper.check(api,fixture,url)
    path='connectors'
    assert api(path+'/catalog?query=linear')['apps']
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
    spec=json.dumps({'openapi':'3.1.0','paths':{'/lost':{'post':{'operationId':'submitOnce'}},'/items':{'get':{'operationId':'lookup','parameters':[dict(name='case',schema=dict(type='string'),**{'in':'query'})]},'post':{'operationId':'create'}}}})
    proposal=dict(name='工单',endpoint=fixture,spec=spec,appId='',reason='查重后建单')
    submit('查重后建单',('connector_request',proposal),'等待授权')
    rid=pending('CONNECT')
    assert not api(path,which=1)['requests']
    setup={**proposal,'appId':None,'account':'team','auth':'TOKEN','token':uid(),'requestId':rid}
    row=api(path+'/connect',setup)['connection']
    assert row['status']=='REVIEW' and not sent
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
    assert sent==['GET'] and not api(path)['connections'][0]['allowed']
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
    submit('提交',call('create'),call('create'),'等待确认')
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
    # 50 accounts with identically named operations. Only local descriptions are involved.
    before=list(sent)
    submit('小目录普通对话','收到')
    envelope=received[-1]['tools']
    names=['read_'+str(i) for i in range(30)]
    schema=json.dumps({'openapi':'3.1.0','paths':{'/'+n:{'get':{'operationId':n}} for n in names}})
    for i in range(50):
        entry=api('connectors/connect',dict(name='Sample',account='team-'+str(i),auth='NONE',
                                            endpoint=fixture,spec=schema))['connection']
        api('connectors/'+entry['id']+'/activate',dict(version=entry['version'],allowed=names,automatic=[]))
    assert len([a for a in api(path)['connections'] if a['status']=='READY'])==50
    submit('大目录普通对话','收到')
    assert envelope==received[-1]['tools']
    submit('核对同名工具',('connector_search',dict(query='team-49',offset=0)),'收到')
    answer=json.dumps(received[-1],ensure_ascii=False)
    assert 'team-49' in answer and 'team-48' not in answer and 'nextOffset' in answer and before==sent
    print('PASS: 50 active accounts, 1500 scoped operations, unchanged model definitions, no external calls')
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
    with tempfile.TemporaryDirectory() as temp, tempfile.TemporaryFile() as log:
        sql('CREATE SCHEMA '+schema)
        try:
            env['LINKMIND_CONNECTOR_KEY_FILE']=temp+'/test.key'
            def start():
                return subprocess.Popen(['java','-jar',str(jar),'--linkmind.connectors.replay-origin='+fixture],cwd=temp,env=env,stdout=log,stderr=log)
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
