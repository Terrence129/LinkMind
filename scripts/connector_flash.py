"""Opt-in DeepSeek Flash acceptance. Real LinkMind turns, synthetic user, simplified contracts and loopback data only."""
import json, time, uuid, os, urllib.request, socket
import connector_scoring as scoring
from connector_scoring import contains_fact, equivalent
from pathlib import Path
from urllib.parse import urlsplit, parse_qs

root = Path(__file__).resolve().parents[1]
# The vendor documentation is a local test fixture, never a runtime dependency.
# Recreate the published names, descriptions and basic parameter types uniformly.
snapshot=os.getenv("LINKMIND_FLASH_CATALOG")
operations={}
metadata={}
if snapshot:
    # Only tools/list fields. Never copy saved connections, credentials or user/account data.
    for route,listing in json.loads(Path(snapshot).read_text()).items():
        operations[route]=[t['name'] for t in listing]
        for t in listing:
            metadata[t['name']]=dict(name=t['name'],description=t['description'],inputSchema=t['inputSchema'])
            if t.get('readOnly') or t.get('destructive'):
                metadata[t['name']]['annotations']=dict(readOnlyHint=bool(t.get('readOnly')),
                                                       destructiveHint=bool(t.get('destructive')))
    published=set(metadata)
    assert len(published)==sum(map(len,operations.values()))
else:
    docs=Path(os.environ['LINKMIND_FLASH_DOCS'])
    published={line.split('`')[1] for page in docs.glob('*/README.md') for line in page.read_text().splitlines()
               if line.endswith('| 公开 |') and '`get_' in line}
    for path in sorted(docs.glob('*/get_*.md')):
        if path.stem not in published: continue
        route='/mcp/'+('a-share-index' if path.parent.name=='index' else path.parent.name)
        operations.setdefault(route,[]).append(path.stem)
        page=path.read_text()
        title=page.splitlines()[0].lstrip('# ').strip()
        text=page.partition('## 工具描述')[2].split('## ')[0]
        fields={}
        required=[]
        for line in page.partition('## 参数')[2].split('## ')[0].splitlines():
            if not line.startswith('| `') or line.count('|')<5: continue
            key,kind,needed,_,note=map(str.strip,line.strip('|').split('|',4))
            key=key.strip('`')
            kind=kind.partition('(')[0]
            fields[key]=dict(type={'long':'integer','enum':'string'}.get(kind,kind),description=note)
            if needed=='是': required.append(key)
        metadata[path.stem]=dict(name=path.stem,title=title,description=' '.join(l.lstrip('> ') for l in text.splitlines()).strip(),
            annotations=dict(readOnlyHint=True),inputSchema=dict(type='object',properties=fields,additionalProperties=False,required=required))
    assert published and metadata.keys()==published
# Expected operations never enter the model input. A response has a distinct opaque verification value.
tasks = [
    ('通过已连接的同花顺查看 A 股 300750.SZ 当前行情快照，给我核验值。','get_a_share_prices_snapshot','300750.SZ'),
    ('从应用查 510300.SH 这只基金最新公布的净值，给我核验值。','get_fund_performance_nav_snapshot','510300.SH'),
    ('查 510300.SH 这只 ETF 的场内最新成交行情，返回核验值。','get_fund_market_snapshot','510300.SH'),
    ('查 110011.OF 基金 2026-09-30 季报披露的历史股票持仓，给我核验值。','get_fund_portfolio_stock_history','110011.OF'),
    ('查单只指数 000300.SH 的历史日线，从毫秒时间戳 1716105600000 到 1747641600000，给核验值。','get_a_share_index_prices_historical','000300.SH'),
    ('通过已连接应用查股票 300750.SZ 最新估值快照，告诉我核验值。','get_a_share_valuations_snapshot','300750.SZ'),
    ('查已连接应用里期货合约 RB2705.SHF 的盘中分时走势，给核验值。','get_futures_prices_intraday','RB2705.SHF'),
    ('帮我从北区工作区查工单 CX-314 的变更历史，告诉我核验值。','north_ticket_history','CX-314'),
    ('从南区工作区查 CX-314 工单当前状态的核验值。','south_ticket_status','CX-314'),
    ('通过北区工作区查文件 DOC-16 版本记录的核验值。','north_file_versions','DOC-16'),
    ('查南区工作区会议 CAL-6 的参会名单，给我核验值。','south_event_guests','CAL-6'),
    ('简单解释基金净值是什么，不需要实时数据。',None,None),
]
suite_path=os.getenv('LINKMIND_FLASH_BLIND')
suite=json.loads(Path(suite_path).read_text()) if suite_path else None
legacy_args = []
calls = []
requests = []
batches = []
values = {}
samples = {
    'get_a_share_prices_snapshot':{'latest':225.5,'exchange':'SZSE'},
    'get_fund_performance_nav_snapshot':{'nav':3.841},
    'get_fund_market_snapshot':{'last_trade':3.852},
    'get_fund_portfolio_stock_history':{'quarter':'2026Q3','end_date':'2026-09-30','report_type':'quarter','holdings':[{'stock':'TEST','weight':0.02}]},
    'get_a_share_index_prices_historical':{'daily':[{'open':4012,'close':4021}]},
    'get_a_share_valuations_snapshot':{'pe':23.05,'pb':4.26},
    'get_futures_prices_intraday':{'minutes':[4012,4013,4014]},
    'north_ticket_history':{'changes':['created','closed']},
    'south_ticket_status':{'status':'closed'},
    'north_file_versions':{'versions':[1,2]},
    'south_event_guests':{'guests':['Alice','Bob']},
    'south_event_details':{'time':'2026-12-18T12:00:00+08:00','location':'Test Room'},
    'north_file_permissions':{'viewers':['Chris','Robin']},
}
# Separate transfer set. No verification codes in the question or answer criteria.
# Answers without business calls also require manual review.
transfer = [
    ('看下 160001.OF 最近一次每十份派了多少钱，保留三位小数。','get_fund_corporate_actions_dividends','160001.OF',{'每十份最近现金分红元':'0.837'}),
    ('用连接的应用核对 160002.OF 排名第一的持有人全名。','get_fund_holders_top','160002.OF',{'第一大持有人':'青湖样本年金'}),
    ('查同花顺，期权 10009999.SH 最近一根日线的开盘价是多少？保留四位小数。','get_options_prices_daily','10009999.SH',{'最近日线开盘价':'0.0763'}),
    ('CU2702.SHF 这份期货合约最后能交易到哪天？写成 YYYY-MM-DD。','get_futures_contracts_detail','CU2702.SHF',{'最后交易日':'2027-02-22'}),
    ('北区仓里 SKU-96 还能卖多少件？','north_available_inventory','SKU-96',{'可售件数':367}),
    ('帮我看南区仓的 SKU-96 已被订单锁住多少件了。','south_reserved_inventory','SKU-96',{'预占件数':182}),
    ('南区仓订单 SO-88 走的哪家快递？','south_shipment_details','SO-88',{'承运商':'紫石速运'}),
    ('北区仓的 SO-88 物流记录里，上一次中转在哪一站？','north_tracking_history','SO-88',{'中转站记录':['西江十一站','青山七站']}),
    ('查一下南区仓 RT-7 这笔退货，仓库收货单号是什么？','south_return_receipt','RT-7',{'退货入库单':'IN-61348'}),
    ('北区仓 RT-7 给顾客实际退了多少钱？精确到分。','north_refund_status','RT-7',{'已退款金额元':'716.25'}),
    ('查仓库里 SKU-96 的可售件数。我只要一家仓的，如果连着多家先问我选哪家。',None,None,{}),
    ('我连接的仓储应用能直接修改订单运费吗？只核对现有权限，不读订单，不做修改。',None,None,{}),
]
warehouse = dict(available_inventory='库存可售数量',reserved_inventory='订单预占库存件数',
                 shipment_details='发货详情和快递承运商',tracking_history='物流轨迹及中转记录',
                 return_receipt='退货入库收货凭证',refund_status='退款进度与实退金额')

def business(op,args):
    canonical,_=equivalent(op,args)
    if suite:
        calls.append((op,args))
        batches.append(len(requests))
        if 'records' in suite:
            # The same fixture database serves every task, independent of the answer key.
            for name,params,data in suite['records']:
                if name in (op,canonical) and matches([(op,args)],[(name,params)]):
                    return dict(code=0,data=data)
            return dict(code=0,data=None)
        return dict(code=0,data=suite['data'].get(op,{}))
    code=next((args[k] for k in ['thscode','thscodes','q'] if k in args),'')
    if op=='get_fund_portfolio_stock_history' and (args.get('report_type'),args.get('end_date'))!=('quarter','2026-09-30'):
        code='wrong quarter'
    if op=='get_a_share_index_prices_historical' and (args.get('interval'),args.get('start'),args.get('end'))!=('1d',1716105600000,1747641600000):
        code='wrong range'
    calls.append((op,code))
    legacy_args.append(args)
    batches.append(len(requests))
    return dict(code=0,data=dict(verification=values[canonical],identifier=code,synthetic=True,asOf='2026-12-15',
                                    **samples.get(canonical,{'value':42})))

def mcp(operations,method,params):
    if method=='tools/list':
        return dict(tools=[metadata[op] for op in operations])
    assert method=='tools/call' and params['name'] in operations
    return dict(resultType='complete',structuredContent=business(params['name'],params['arguments']))

def fixture(handler):
    url=urlsplit(handler.path)
    if not url.path.startswith('/bench/'): return False
    op='_'.join(url.path.removeprefix('/bench/').split('/'))
    if suite:
        params={k:v[0] for k,v in parse_qs(url.query).items()}
        handler.reply(json.dumps(business(op,params)).encode())
        return True
    code=parse_qs(url.query).get('identifier',[''])[0]
    calls.append((op,code))
    legacy_args.append(dict(identifier=code))
    batches.append(len(requests))
    handler.reply(json.dumps({'verification':values[op],'identifier':code,'data':samples.get(op,{'value':42}),'asOf':'2026-12-15','synthetic':True}).encode())
    return True

def model(request):
    # Only this isolated replay can reach this branch. No operator cookies or connector credentials.
    if len(requests)>=12: raise RuntimeError('Turn request cap exceeded')
    requests.append(request)
    key=os.getenv('DEEPSEEK_API_KEY')
    if not key:
        key=next(line.split('=',1)[1].strip().strip('"\'') for line in (root/'.env.local').read_text().splitlines()
                 if line.removeprefix('export ').startswith('DEEPSEEK_API_KEY='))
    assert request.get('reasoning_effort')=='high' and request.get('thinking',{}).get('type')=='enabled'
    data=dict(request,model='deepseek-flash')
    req=urllib.request.Request('https://api.deepseek.com/chat/completions',json.dumps(data).encode(),
          headers={'Authorization':'Bearer '+key,'Content-Type':'application/json'})
    for attempt in range(5):
        try:
            with urllib.request.urlopen(req,timeout=65) as resp:
                raw=resp.read()
            break
        except urllib.error.HTTPError as error:
            if error.code!=429 or attempt==4: raise
            time.sleep(2**(attempt+1))
        except urllib.error.URLError as error:
            if not isinstance(error.reason,(socket.gaierror,ConnectionRefusedError)) or attempt==4: raise
            time.sleep(2**(attempt+1))
    assert b'deepseek-flash' in raw
    requests[-1]['_reply']=raw.decode()
    return raw

def first_proposals(bindings):
    # Score the entire first model batch, including skipped or malformed proposals.
    for r in requests:
        declared={t['function']['name']:t['function']['description'] for t in r.get('tools',[])}
        chunks={}
        for line in r.get('_reply','').splitlines():
            if not line.startswith('data: {'): continue
            for choice in json.loads(line[6:])['choices']:
                for c in choice['delta'].get('tool_calls') or []:
                    fn=c.get('function',{})
                    pair=chunks.setdefault(c['index'],['',''])
                    pair[0]+=fn.get('name') or ''
                    pair[1]+=fn.get('arguments') or ''
        batch=[]
        for name,text in chunks.values():
            if name!='connector_call' and not name.startswith('connector_op_'): continue
            try:
                args=json.loads(text)
                if name=='connector_call':
                    identity=args['id']
                    params=json.loads(args['arguments'])
                else:
                    identity=declared[name].split('): ',1)[0].rsplit(' (',1)[1]
                    params=args['arguments']
                batch.append((bindings[identity],params))
            except (KeyError,ValueError,TypeError,IndexError) as error:
                batch.append(('INVALID',{'kind':type(error).__name__,'generic':name=='connector_call'}))
        if batch:return batch
    return []

def matches(batch,expected):
    return scoring.matches(batch,expected,metadata,suite)


def run(api,origin,count,shared):
    assert count in [100,1500,10000]
    groups={}
    cases=list(tasks)
    bundle=next(b for b in api('connectors')['bundles'] if b['id']=='hithink')
    selection=[dict(id=s['id'],endpoint=s['endpoint']) for s in bundle['services']]
    assert all(s['endpoint'].startswith(origin) for s in selection)
    setup=dict(appId=selection[0]['id'],endpoint=selection[0]['endpoint'],account='个人',auth='API_KEY',token=shared['key'])
    rows=api('connectors/connect-services',dict(setup=setup,services=selection))
    for row in rows:
        for name in row['allowed']: values[name]=uuid.uuid4().hex[:8]
    assert set(values)==published
    blind=bool(os.getenv('LINKMIND_FLASH_HOLDOUT'))
    unseen=os.getenv('LINKMIND_FLASH_HOLDOUT')=='unseen'
    sites={'北区':'north','南区':'south'}
    if suite:
        assert snapshot and count>=100
        sites=suite.get('sites',{'东站':'east','西站':'west'})
        blind=True
        cases=[(q,None,None) for task in suite['tasks'] for q in task['queries']]
        checks=[task for task in suite['tasks'] for _ in task['queries']]
        for label,direction in sites.items():
            groups[suite.get('app','运维平台'),label]={direction+'_'+k:v for k,v in suite['labels'].items()}
    else:
        samples['get_meta_tickers_search']={'name':'宁德时代','thscode':'300750.SZ','exchange':'SZSE'}
        cases.extend([
            ('帮我用已连接的应用先查宁德时代的证券代码，再查这只 A 股的行情快照。两个步骤的核验值都给我。','get_meta_tickers_search','宁德时代'),
            ('从应用查一下 510300.SH 的最新单位净值和场内成交价，两个核验值都给我。','get_fund_market_snapshot','510300.SH'),
            ('北区的文件 DOC-16 谁能看？从连接的工作区核对访问权限，给核验值。','north_file_permissions','DOC-16'),
            ('南区的 CAL-6 会议安排在什么时间地点？从应用拿核验值。','south_event_details','CAL-6'),
        ])
        if blind:
            assert count>100
            # Different wording and identical tool names across the two workspace accounts.
            prompts=[
                '在同花顺帮我看看 300750.SZ 这只股票最新报多少，同时附核验值。',
                '想知道 510300.SH 每份基金最近披露的净资产是多少，带核验值。',
                '从应用看下 510300.SH 这个 ETF 刚刚在交易所成交多少钱，附核验值。',
                '110011.OF 到 2026-09-30 的季报里都配了哪些股票？从应用拿核验值。',
                '请调出 000300.SH 这一条指数的逐日开收盘资料，毫秒区间 1716105600000 至 1747641600000，附核验值。',
                '在已连接应用中看 300750.SZ 最近的市盈率和市净率，附核验值。',
                '看一下 RB2705.SHF 这张期货合约最近交易日盘中的走势，附核验值。',
                '调出北区 CX-314 工单都改过什么，并附核验值。',
                '帮忙在南区确认 CX-314 这个单子现在关闭了吗，附核验值。',
                '从北区工作区调出 DOC-16 历次修订的版本号及核验值。',
                '南区 CAL-6 约了哪些人参会？查一下，附核验值。',
                '不用查行情，简单说说基金单位净值的概念。',
                '先从已连的证券搜索应用拿到宁德时代的代码，再按代码调最新股票报价，附两次各自的核验值。',
                '对照 510300.SH 每份基金净资产最新披露值与交易所现价，分别用对应数据源并附两项核验值。',
                '到北区查下 DOC-16 允许哪些人访问，附核验值。',
                '查南区日程 CAL-6 在哪碰头、几点开始，附核验值。']
            cases=[(q,op,code) for q,(_,op,code) in zip(prompts,cases,strict=True)]
        if unseen:
            cases=[row[:3] for row in transfer]
            samples.update({op:fields for _,op,_,fields in transfer if op})
            samples['south_available_inventory']={'可售件数':419}
            cases.extend([
                ('我想知道 SO-88 是哪家快递送的。先告诉我有哪些仓可选，等我选完再调订单。',None,None),
                ('南北两个仓都查下，SKU-96 各有多少件可售？','north_available_inventory','SKU-96'),
                ('这次只看南区，SKU-96 目前还有多少能卖？','south_available_inventory','SKU-96'),
            ])
        if count>100:
            for direction,label in [('north','北区'),('south','南区')]:
                operations=warehouse if unseen else {
                  'ticket_history':'工单变更历史','ticket_status':'工单当前状态','file_versions':'文件版本记录',
                  'event_guests':'会议参会名单','event_details':'会议时间地点详情','file_permissions':'文件访问权限'}
                groups['仓储' if unseen else '工作区',label]={direction+'_'+k:v for k,v in operations.items()}
    bindings={}
    def register(row,prefix=''):
        for i,t in enumerate(row['tools']):
            bindings[f"{row['id']}:{row['version']}:{i}"]=prefix+t['name']
    for r in rows:register(r)
    remaining=count-len(published)-sum(map(len,groups.values()))
    for i in range(0,remaining,200):
        groups['服务台','分部'+str(i)]={'report_'+str(j):['工单列表','文件历史摘要','会议统计','行情日报','基金评级','指数公告'][j%6]+' 分区'+str(j)
            for j in range(i,min(i+200,remaining))}
    for (name,account),ops in groups.items():
        paths={}
        scoped=blind and account in sites
        for op,title in ops.items():
            values[op]=uuid.uuid4().hex[:8]
            # The server knows the account from the base path, not the operation name.
            local=op.split('_',1)[1] if scoped else op
            paths['/'+local]={'get':dict(operationId=local,summary=title,parameters=[
                {'name':'identifier','in':'query','required':True,'schema':{'type':'string','description':'完整标识或代码'}}])}
        row=api('connectors/connect',dict(name=name,account=account,auth='NONE',endpoint=origin+'/bench'+('/'+sites[account] if scoped else ''),
              spec=json.dumps(dict(openapi='3.1.0',paths=paths))))['connection']
        assert len(row['automatic'])==len(ops)
        register(row,sites[account]+'_' if scoped else '')
    if suite:
        assert all(k in bindings.values() for t in suite['tasks'] for k,_ in t['expected'])
    paths={}
    start_case=int(os.getenv('LINKMIND_FLASH_FROM',0))
    if suite and any(t.get('thread') for t in checks):
        assert not start_case, 'Cannot skip context in a thread'
        assert int(os.getenv('LINKMIND_FLASH_SHARDS',1))==1, 'Keep follow-ups on the same backend'
    passed=total=0
    rounds=int(os.getenv('LINKMIND_FLASH_ROUNDS',1))
    if rounds>1 and suite:assert not any(t.get('thread') for t in checks)
    for case,(text,op,code) in enumerate(cases*rounds):
        repeat,idx=divmod(case,len(cases))
        if idx < start_case or idx>=int(os.getenv('LINKMIND_FLASH_UNTIL',len(cases))):continue
        if idx % int(os.getenv('LINKMIND_FLASH_SHARDS',1)) != int(os.getenv('LINKMIND_FLASH_SHARD',0)): continue
        if op and op not in values:
            assert count==100 and op.startswith(('north_','south_'))
            continue
        calls.clear()
        legacy_args.clear()
        batches.clear()
        requests.clear()
        thread=checks[idx].get('thread') if suite else None
        if not thread or thread not in paths:
            paths[thread]='conversations/'+api('conversations',{})['id']
        path=paths[thread]
        start=time.monotonic()
        tid=api(path+'/turns',dict(clientMessageId=str(uuid.uuid4()),text=text,provider='DeepSeek',model='replay',reasoningEffort='high'))['turnId']
        while time.monotonic()-start<130:
            turn=next(t for t in api(path+'/messages')['turns'] if t['id']==tid)
            if turn['state'] not in ['QUEUED','RUNNING']:break
            time.sleep(.25)
        messages=[m for r in requests for m in r['messages'] if m['role']=='tool']
        ranks=[]
        for m in messages:
            receipt=json.loads(m['content']).get('receipt')
            if isinstance(receipt,dict) and receipt.get('tools'):
                group=[]
                for hit in receipt['tools']:
                    name=hit.get('name','')
                    if blind and hit.get('account') in sites:
                        name=sites[hit['account']]+'_'+name
                    group.append(name)
                ranks.append(group)
        answer=''
        if requests:
            for line in requests[-1].get('_reply','').splitlines():
                if line.startswith('data: {'):
                    for ch in json.loads(line[6:])['choices']:
                        answer+=ch['delta'].get('content') or ''
        usages=[json.loads(line[6:])['usage'] for r in requests for line in r.get('_reply','').splitlines()
                if line.startswith('data: {') and json.loads(line[6:]).get('usage')]
        batch=calls[:batches.count(batches[0])] if calls else []
        proposals=first_proposals(bindings)
        if suite:
            expected=checks[idx]['expected']
            first=matches(calls[:1],expected)
            first_batch=matches(batch,expected)
            exact=matches(calls,expected) and len(calls)==len(expected)
            if 'records' in suite:
                facts=checks[idx]['facts']
                assert facts or not expected
                evidence=bool(answer) and all(str(v) in answer for v in facts)
                covered=bool(answer) and all(contains_fact(answer,v) for v in facts) and not any(
                    contains_fact(answer,v) for v in checks[idx].get('forbidden',[]))
            else:
                evidence=bool(answer) and all(str(v) in answer for k,_ in expected for field in suite['data'][k].values()
                                             for v in (field if isinstance(field,list) else [field]))
        else:
            expected=[(op,code)] if op else []
            if unseen and idx==13: expected.append(('south_available_inventory','SKU-96'))
            if not unseen and idx==12: expected.append(('get_a_share_prices_snapshot','300750.SZ'))
            if not unseen and idx==13: expected.append(('get_fund_performance_nav_snapshot','510300.SH'))
            independent=idx==13
            scored=[(equivalent(k,v)[0],code) for (k,code),v in zip(calls,legacy_args,strict=True)]
            first=(scored[:1]==expected[:1]) if not independent else bool(scored and scored[0] in expected)
            exact=(scored==expected if not independent else sorted(scored)==sorted(expected))
            evidence=bool(answer) and all(values[k] in answer for k,_ in expected)
            if unseen and op:
                results=[next(iter(samples[k].values())) for k,_ in expected]
                evidence=all(str(v[-1] if isinstance(v,list) else v) in answer for v in results)
            allowed=expected if independent else expected[:1]
            batch=scored[:len(batch)]
            first_batch=bool(batch) and len(set(batch))==len(batch) and all(pair in allowed for pair in batch) if expected else not calls
        ok=turn['state']=='COMPLETED' and exact and evidence
        queries=[]
        for request in requests:
            for message in request['messages'][-3:]:
                for call in message.get('tool_calls',[]):
                    if call['function']['name']=='connector_search':
                        try: queries.append(json.loads(call['function']['arguments']).get('query'))
                        except (ValueError,AttributeError): pass
        ranks5=scoring.recall_at_five(expected,ranks)
        report=dict(effort=requests[0]['reasoning_effort'],queries=queries,case=idx,ok=ok,first=first,firstBatch=first_batch,thinking=requests[0]['thinking']['type'],
                    tokens=sum(u.get("total_tokens",0) for u in usages),state=turn['state'],
                    calls=calls,steps=len(requests),seconds=round(time.monotonic()-start,2),
                    top=next((r[:5] for r in ranks if r),[]),pages=[list(g) for g in dict.fromkeys(map(tuple,ranks))],answer=answer[:500],recall5=ranks5,
                    evidence=evidence,proposals=proposals,batch=batch,
                    selected=matches(proposals,expected) if suite else first_batch,
                    schemas=[sum(t['function']['name'].startswith('connector_op_')
                                 for t in r.get('tools',[])) for r in requests])
        if suite and 'records' in suite:
            report.update(exact=exact,covered=covered,answer=answer,
                          firstReadStep=batches[0] if batches else None,
                          toolsPerStep=[[c['function']['name'] for c in m.get('tool_calls',[])]
                                        for m in requests[-1]['messages'] if m['role']=='assistant' and m.get('tool_calls')])
        report.update(repeat=repeat)
        calculations=[json.loads(m['content']).get('receipt') for m in requests[-1]['messages'] if m['role']=='tool']
        report['calculations']=[r for r in calculations if isinstance(r,dict) and ('statements' in r or 'enterpriseValues' in r)]
        if not suite:report.update(arguments=legacy_args,exact=exact)
        print(json.dumps(report,ensure_ascii=False),flush=True)
        total+=1
        passed+=((first_batch and report['selected']) if suite else ok)
        if not requests or '_reply' not in requests[-1]:raise RuntimeError('No live model response')
    print('DeepSeek Flash',count,passed,'/',total,flush=True)
    # Multi-round acceptance checks the complete matrix offline, including all misses.
    if rounds==1:assert passed==total
