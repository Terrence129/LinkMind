"""Loopback-only OAuth + MCP fixture for replay-connectors.py. No registered app or live account."""
from base64 import urlsafe_b64encode
from hashlib import sha256
from http.client import HTTPConnection
import json
from time import monotonic, sleep
from urllib.parse import parse_qsl, urlsplit, urlencode
from uuid import uuid4


def encode(value):
    return json.dumps(value, ensure_ascii=False).encode()


class Provider:
    def __init__(self, fixture, url):
        self.issuer = fixture
        self.endpoint = fixture + '/mcp'
        self.failure = None
        self.redirect = url + '/api/connectors/oauth/callback'
        self.code, self.refresh, self.access = (str(uuid4()) for _ in range(3))
        self.grants = []
        self.sessions = {}
        self.probes = 0
        self.calls = []
        self.prompts = []
        self.key = None

    def serve(self, h):
        route = urlsplit(h.path)
        resource = self.issuer + '/.well-known/oauth-protected-resource/mcp'
        if route.path == '/mcp' and h.command == 'GET':
            h.send_response(401)
            h.send_header('WWW-Authenticate', f'Bearer resource_metadata="{resource}", scope="cases.read"')
            h.send_header('Content-Length', '0')
            h.end_headers()
        elif route.path == '/.well-known/oauth-protected-resource/mcp':
            h.reply(encode(dict(resource=self.endpoint, authorization_servers=[self.issuer])))
        elif route.path == '/.well-known/oauth-authorization-server':
            h.reply(encode(dict(issuer=self.issuer, authorization_endpoint=self.issuer+'/authorize',
                                registration_endpoint=self.issuer+'/register', token_endpoint=self.issuer+'/token',
                                authorization_response_iss_parameter_supported=True,
                                code_challenge_methods_supported=['S256'])))
        elif route.path == '/authorize':
            q = dict(parse_qsl(route.query))
            assert (q['client_id'], q['response_type'], q['resource']) == ('local-client', 'code', self.endpoint)
            assert q['scope'] == 'cases.read' and q['redirect_uri'] == self.redirect
            assert q['code_challenge_method'] == 'S256' and len(q['state']) == 43
            self.challenge = q['code_challenge']
            h.send_response(302)
            h.send_header('Location', self.redirect+'?'+urlencode(dict(code=self.code, state=q['state'], iss=self.issuer)))
            h.end_headers()
        elif route.path in ('/register', '/token', '/mcp') or route.path == '/model' and self.key:
            if h.command == 'DELETE':
                assert route.path == '/mcp'
                self.sessions.pop(h.headers['MCP-Session-Id'])
                h.reply(b'{}')
                return True
            body = h.rfile.read(int(h.headers['Content-Length']))
            if route.path == '/register':
                registration = json.loads(body)
                assert registration['redirect_uris'] == [self.redirect]
                assert registration['token_endpoint_auth_method'] == 'none'
                h.reply(encode(dict(client_id='local-client', token_endpoint_auth_method='none')))
            elif route.path == '/token':
                self.token(h, dict(parse_qsl(body.decode())))
            elif route.path == '/model':
                self.model(h, json.loads(body))
            else:
                self.mcp(h, json.loads(body))
        else:
            return False
        return True

    def token(self, h, form):
        assert form['client_id'] == 'local-client' and form['resource'] == self.endpoint
        self.grants.append(form['grant_type'])
        if form['grant_type'] == 'authorization_code':
            assert form['code'] == self.code and form['redirect_uri'] == self.redirect
            digest = sha256(form['code_verifier'].encode()).digest()
            assert urlsafe_b64encode(digest).decode().rstrip('=') == self.challenge
            # Force refresh on first discovery without waiting for token expiry.
            h.reply(encode(dict(token_type='Bearer', access_token='short-lived',
                                refresh_token=self.refresh, expires_in=5)))
        else:
            assert form['grant_type'] == 'refresh_token' and form['refresh_token'] == self.refresh
            if self.failure:
                status, error = self.failure
                body = encode(dict(error=error, error_description="private-provider-detail"))
                h.send_response(status)
                h.send_header('Content-Type','application/json')
                h.send_header('Content-Length',str(len(body)))
                h.end_headers()
                h.wfile.write(body)
                return
            # Omit the refresh token and keep exercising renewal on subsequent calls.
            h.reply(encode(dict(token_type='Bearer', access_token=self.access, expires_in=10)))

    def mcp(self, h, request):
        if not h.headers['Authorization']:
            assert request['method']=='tools/list'
            return h.send_error(401)
        assert h.headers['Authorization'] == 'Bearer ' + self.access and request['jsonrpc'] == '2.0'
        method = request['method']
        if h.headers['MCP-Protocol-Version'] == '2026-07-28':
            assert method == 'tools/list' and not h.headers['MCP-Session-Id']
            self.probes += 1
            h.send_error(400, 'Initialize first')
            return
        if method == 'initialize':
            session = str(uuid4())
            self.sessions[session] = 'new'
            data = encode(dict(jsonrpc='2.0', id=request['id'],
                               result=dict(protocolVersion='2025-06-18', capabilities={'tools':{}},
                                           serverInfo={'name':'replay','version':'1'})))
            h.send_response(200)
            h.send_header('Content-Type','application/json')
            h.send_header('MCP-Session-Id', session)
            h.send_header('Content-Length',str(len(data)))
            h.end_headers()
            h.wfile.write(data)
            return
        sid = h.headers['MCP-Session-Id']
        assert h.headers['MCP-Protocol-Version'] == '2025-06-18'
        if method == 'notifications/initialized':
            assert self.sessions[sid] == 'new'
            self.sessions[sid] = 'ready'
            h.send_response(202)
            h.send_header('Content-Length','0')
            h.end_headers()
            return
        assert self.sessions[sid] == 'ready'
        if method == 'tools/list':
            tool = dict(name='case_status', description='Read case status', annotations={'readOnlyHint':True},
                        inputSchema=dict(type='object', properties={'number':{'type':'integer'}}, required=['number']))
            h.reply(encode(dict(jsonrpc='2.0', id=request['id'], result=dict(tools=[tool]))))
            return
        assert method == 'tools/call'
        assert request['params'] == dict(name='case_status', arguments={'number':21})
        self.calls.append(request['params'])
        content = [{'type':'text','text':'controlled-case-21-open'}]
        message = encode(dict(jsonrpc='2.0',id=request['id'],result={'content':content}))
        h.reply(b': heartbeat\n\ndata: '+message+b'\n\n','text/event-stream')

    def model(self, h, request):
        self.prompts.append(request)
        if len(self.prompts) == 1:
            args = dict(id=self.key, arguments='{"number":21}', reason='读取指定工单状态')
            function = dict(name='connector_call', arguments=json.dumps(args))
            delta = dict(tool_calls=[dict(index=0,type='function',id=str(uuid4()),function=function)])
            finish = 'tool_calls'
        else:
            delta, finish = dict(content='已查看'), 'stop'
        h.reply(b'data: '+encode({'choices':[dict(delta=delta, finish_reason=finish)]})+
                b'\n\ndata: [DONE]\n\n','text/event-stream')


_active = None


def handle(handler):
    return _active is not None and _active.serve(handler)


def check(api, fixture, url, request_id, resumed):
    global _active
    provider = _active = Provider(fixture, url)
    try:
        replay(api, provider, request_id, resumed)
    finally:
        _active = None


def replay(api, provider, request_id, resumed):
    start = api('connectors/connect', dict(name='案件查询', endpoint=provider.endpoint, account='team', auth='AUTO', requestId=request_id, resume=True))
    draft = start['connection']
    assert draft['status'] == 'DRAFT' and draft['kind'] == 'MCP', draft['status']
    path = 'connectors/'+draft['id']+'/'
    link = urlsplit(start['authorizationUrl'])
    assert link.scheme == 'http' and link.hostname == '127.0.0.1' and link.path == '/authorize'
    assert link.port == urlsplit(provider.issuer).port
    # Follow only the local authorize page, never an arbitrary redirect. Emulate the callback's same-origin POST.
    conn = HTTPConnection('127.0.0.1',link.port,timeout=5)
    try:
        conn.request('GET', link.path+'?'+link.query)
        response = conn.getresponse()
        assert response.status == 302 and response.headers['Location'].startswith(provider.redirect+'?')
        query = dict(parse_qsl(urlsplit(response.headers['Location']).query))
    finally:
        conn.close()
    callback = dict(state=query['state'],code=query['code'],issuer=query['iss'])
    def denied(which):
        try:
            api('connectors/oauth/callback', callback, which)
        except AssertionError as error:
            assert error.args[0][1] in (400,403,404,409)
        else:
            raise AssertionError('Foreign or reused OAuth state accepted')
    denied(1)
    assert not provider.grants
    api('connectors/oauth/callback', callback)
    denied(0)
    resumed(request_id)
    assert not api('connectors/requests')
    assert provider.grants == ['authorization_code','refresh_token'], provider.grants
    row = next(a for a in api('connectors')['connections'] if a['id']==draft['id'])
    assert row['status'] == 'READY' and not provider.calls, row['status']
    assert row['allowed'] == sorted(t['name'] for t in row['tools'])
    assert row['automatic'] == sorted(t['name'] for t in row['tools'] if t['readOnly'])
    assert row['tools'][0]['name'] == 'case_status' and row['tools'][0]['readOnly']
    active = api(path+'activate',dict(version=row['version'], allowed=['case_status'],
                                     automatic=['case_status']))['connection']
    assert active['status'] == 'READY'
    provider.key = active['id']+':'+str(active['version'])+':0'
    def submit():
        provider.prompts.clear()
        history = 'conversations/'+api('conversations',{})['id']
        turn = api(history+'/turns',dict(clientMessageId=str(uuid4()),text='查询工单 21',provider='DeepSeek',model='replay'))
        end = monotonic()+20
        while monotonic()<end:
            current = api(history+'/messages')
            status = next(t['state'] for t in current['turns'] if t['id']==turn['turnId'])
            if status not in ('RUNNING','QUEUED'):
                break
            sleep(.1)
        assert status == 'COMPLETED' and len(provider.prompts)==2, status
        return current

    current=submit()
    assert len(provider.calls)==1 and 'controlled-case-21-open' in json.dumps(provider.prompts[-1])
    for failure,expected,detail in [((503,'temporarily_unavailable'),'READY','稍后重试'),
                                    ((400,'invalid_grant'),'INVALID','重新认证')]:
        provider.failure=failure
        current=submit()
        receipt=json.dumps(provider.prompts[-1],ensure_ascii=False)
        row=next(a for a in api('connectors')['connections'] if a['id']==draft['id'])
        assert row['status']==expected and len(provider.calls)==1, row['status']
        assert detail in receipt and 'private-provider-detail' not in receipt, expected
        if expected=='INVALID':
            assert detail in row['error'] and not row['tools']
    print('PASS: refresh without rotation, 503 retains grants, invalid_grant disables tools, safe model receipt')
    visible = json.dumps([provider.prompts,current,api('connectors'),api('connectors/activity')])
    for secret in [provider.code,provider.refresh,provider.access,query['state']]:
        assert secret not in visible
    assert not provider.sessions and provider.probes == 1
    api(path+'disconnect',dict(version=row['version']))
    assert all(a['id']!=draft['id'] for a in api('connectors')['connections'])
    print('PASS: loopback DCR, PKCE, callback owner and replay isolation, refresh, MCP discovery, scoped SSE call, redaction, disconnect')
