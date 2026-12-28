#!/usr/bin/env python3
"""Exercise the packaged backend and bridge with synthetic WeChat, Douyin SDK and model."""
from http.cookiejar import CookieJar
from http.server import ThreadingHTTPServer
from pathlib import Path
from secrets import token_hex
from tempfile import TemporaryDirectory
from threading import Thread
from urllib.error import HTTPError, URLError
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request
from uuid import uuid4
import json
import os
import runpy
import sys
import shutil
import socket
import subprocess
import time
from conversation_model_fixture import Replay

ROOT = Path(__file__).resolve().parent.parent
CHANNEL = ROOT / 'channels/douyin'
wx = runpy.run_path(str(ROOT/'scripts/replay-wechat.py'))
wx['group_catalogue']['70001']='聚餐群'
fixture_model = 'deepseek-flash' if '--media' in sys.argv else 'douyin-replay'
namespace = str(uuid4())
owner = 'replay-' + namespace + '-b'
schema = 'dy_' + uuid4().hex
dbport = int(os.environ.get('LINKMIND_DB_PORT', '5432'))
password_a, password_b, key = [token_hex(24) for _ in range(3)]


def db(statement):
    return subprocess.check_output(['psql','-X','-w','-At','-v','ON_ERROR_STOP=1','-h','127.0.0.1',
        '-p',str(dbport),'-U',os.environ.get('LINKMIND_DB_USER',os.environ['USER']),
        '-d','linkmind_demo','-c',statement],text=True,
        env=os.environ | {'PGPASSWORD':os.environ.get('LINKMIND_DB_PASSWORD',''),'PGOPTIONS':'-c client_min_messages=warning'}).strip()


def wait(read, desc, timeout=35):
    until = time.monotonic()+timeout
    while time.monotonic()<until:
        try:
            result=read()
            if result:
                return result
        except HTTPError:
            raise
        except (URLError,FileNotFoundError):
            pass
        time.sleep(.2)
    raise AssertionError(desc)


def exercise(root, port, replay):
    origin=f'http://127.0.0.1:{port}'
    browser=build_opener(ProxyHandler({}),HTTPCookieProcessor(CookieJar()))

    def req(path, body=None, method=None):
        headers={'Origin':origin, 'Content-Type':'application/json'}
        data=json.dumps(body).encode() if body is not None else None
        with browser.open(Request(origin+'/api/'+path,data,headers,method=method),timeout=180 if path in ('session','channel/douyin') else 45) as r:
            return json.load(r) if r.status!=204 else None

    def reject(path,body,status):
        try:
            req(path,body)
        except HTTPError as e:
            assert e.code==status,(path,e.code)
            return
        raise AssertionError('unexpected access: '+path)

    def push(mid,fields,**kw):
        (root/'event.tmp').write_text(json.dumps(dict(id=str(mid),body=json.dumps(fields,ensure_ascii=False),**kw)))
        (root/'event.tmp').replace(root/'input.json')
        wait(lambda:(root/'received').read_text()==str(mid),'child did not consume replay event')

    def sent():
        return [r for r in map(json.loads,(root/'observed.jsonl').read_text().splitlines()) if r.get('sent')]

    def cursor():
        return int(db(f"SELECT cursor FROM {schema}.channel_connection WHERE selected AND application='douyin'"))

    def plan(needle, answer):
        replay.rules[fixture_model].append({'include':[needle], 'actions':[
            {'text':answer},{'finish':'stop'},{'usage':{'prompt_tokens':15,'completion_tokens':4}},{'done':True}]})

    def tool(needle, name, arguments, *extra):
        call={'index':0,'id':name,'type':'function','function':{'name':name,'arguments':json.dumps(arguments)}}
        event={'choices':[{'index':0,'delta':{'tool_calls':[call]},'finish_reason':'tool_calls'}]}
        replay.rules[fixture_model].append({'include':[needle,*extra],'actions':[{'event':event},{'done':True}]})

    wait(lambda:req('health'),'backend health',90)
    req('session',dict(username=owner[:-1]+'a',password=password_a))
    assert req('channel/douyin')['state']=='UNCONFIGURED'
    reject('channel/douyin/login',{'generation':None},403)
    req('session',dict(username=owner,password=password_b))
    inbox='channel/inbox?app=douyin'
    assert {a['id'] for a in req(inbox)['apps']} >= {'wechat','douyin'}
    wechat='channel?app=wechat'
    dy='channel?app=douyin'
    wait(lambda:req(wechat)['directoryStatus']=='READY','WeChat directory')
    choice=dict(provider='fixture',model=fixture_model)
    req('wechat/enable',choice)
    wechat_state=req(wechat)
    wx_dm=next(t['id'] for t in wechat_state['threads'] if t['kind']=='direct')
    wx_group=next(t['id'] for t in wechat_state['threads'] if t['title']=='聚餐群')
    wx_link=req('channel/threads/'+wx_dm+'/owner-link',{})
    wx['event']('friend','102',wx_link['code'])
    wait(lambda:req(wechat).get('ownerSubject')=='friend','WeChat pairing')
    if '--profile' in sys.argv:
        wx['friends'].add('lin')
        wx['direct_catalogue']['lin']='微信小林'
    wx_grants=req(wechat)['permissions']
    qr=req('channel/douyin/login',dict(generation=None))
    assert qr['state']=='SCAN' and qr['qr']
    reject('channel/douyin/cancel',dict(generation=str(uuid4())),409)
    assert req('channel/douyin/cancel',dict(generation=qr['generation']))['state']=='OFF'
    def scan(uid='10001'):
        session=req('channel/douyin/login',dict(generation=None))
        wait(lambda:req('channel/douyin')['state']=='VERIFY','missing verification')
        assert not req('channel/douyin')['qr'] and req(dy)['permissions'] is None
        req('channel/douyin/verify',dict(generation=session['generation']))
        wait(lambda:req('channel/douyin')['state']=='CONFIRM','missing binding confirmation')
        pending=req('channel/douyin')
        assert pending['account']==uid and pending['nickname']=='回放助手' and not pending['enabled']
        assert req(dy)['permissions'] is None and not req(inbox)['threads']
        return dict(generation=session['generation'],account=pending['account'])
    first=scan()
    reject('channel/douyin/confirm',first | dict(account='10002'),409)
    req('channel/douyin/cancel',first)
    assert not any(p.is_dir() for p in root.iterdir())
    confirm=scan()
    if '--directory' in sys.argv: (root/'directory-down').touch()
    reject('channel/douyin/confirm',first,409)
    if os.environ.get('DY_UI'):
        subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
            dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD=''))
    else:
        req('channel/douyin/confirm',confirm)
    reject('channel/douyin/confirm',confirm,409)
    wait(lambda:req('channel/douyin')['state']=='ONLINE','login')
    print('PASS no preset UID, confirmation required, cancellation, wrong UID and stale attempts',flush=True)
    if '--directory' in sys.argv:
        permissions=req(dy)['permissions']
        req('channel/enable',dict(**choice,application='douyin',connection=permissions['connection'],version=permissions['version']))
        def failed():
            view=req(inbox)
            return view['directoryStatus']=='UNAVAILABLE' and view['status']=='LISTENING'
        wait(failed,'directory failure while receiving',60)
        assert not req(inbox)['threads']
        if os.environ.get('DY_UI'):
            subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
                dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD='directory'))
        push(201,dict(text='仅用于测试接收游标'),group=True)
        wait(lambda:cursor()>=1,'failed directory blocked intake')
        (root/'directory-down').unlink()
    wait(lambda:req(inbox)['directoryStatus']=='READY' and len(req(inbox)['threads'])==2,'directory',90)
    if '--directory' in sys.argv:
        assert not sent() and not replay.records
        assert req(inbox)['unreadStatus']=='PARTIAL'
        print('PASS automatic directory recovery and uninterrupted intake, no new login or dispatch',flush=True)
        return
    status=req(dy)
    assert status['application']=='douyin' and not status['enabled']
    g=status['permissions']
    assert not any(g[k] for k in g if k not in ('connection','version')) and not status['replies']['search']
    assert req('channel/inbox?app=wechat')['threads'] and req(wechat)['enabled']
    assert req(wechat)['permissions']==wx_grants
    assert {a['application']:a['label'] for a in req('channel/accounts')}=={'wechat':'微信','douyin':'抖音'}
    reject('channel',None,409)
    reject('channel/permissions?app=wechat',g,409)
    reject('channel/resource-access',dict(permissions=g,access=dict(id=wx_group,history=False,
        observeAll=True,ownerRequests=False,naturalReplies=False)),404)
    assert req(wechat)['permissions']==wx_grants and req(dy)['permissions']==g
    reject('channel/permissions',g | dict(archiveRead=True),400)
    ids={t['kind']:t['id'] for t in status['threads']}
    dm='channel/threads/'+ids['direct']
    group='channel/threads/'+ids['group']
    reject('channel/threads/batch',dict(connection=g['connection'],version=g['version'],threads=[ids['group']],history=True),409)
    reject('channel/resource-access',dict(permissions=g,access=dict(id=ids['group'],history=False,
        observeAll=False,ownerRequests=True,naturalReplies=False)),404)
    assert req(dm+'/messages')['partial'] and not sent() and not replay.records
    print('PASS session ownership, QR fencing, disabled grants, directory and read-only browsing',flush=True)

    enable=dict(provider='fixture',model=fixture_model,application='douyin',connection=g['connection'],version=g['version'])
    reject('channel/enable',enable | dict(application='wechat'),409)
    reject('channel/enable',enable | dict(connection=str(uuid4())),409)
    req('channel/enable',enable)
    time.sleep(1.8)
    if '--background' in sys.argv:
        req('channel/permissions',req(dy)['permissions'] | dict(receiveReplies=True))
        def setting(action):
            state=req('channel/douyin')
            return dict(action=action,generation=state['generation'],binding=state['binding'])
        def ready():
            state=req('channel/douyin')
            return state.get('sender',{}).get('background') and state.get('web')=='READY'
        request=setting('on')
        reject('channel/douyin/web',request | dict(generation=str(uuid4())),409)
        req('channel/douyin/web',request)
        wait(lambda:req('channel/douyin')['sender']['draft'],'draft not detected',35)
        draft=req('channel/douyin/draft',setting('read'))
        assert draft['text']=='saved draft'
        reject('channel/douyin/draft',setting('clear') | dict(token='wrong'),409)
        assert req('channel/douyin/draft',setting('read'))==draft
        if os.environ.get('DY_UI'):
            subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
                dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD='background'))
        else:
            req('channel/douyin/draft',setting('clear') | dict(token=draft['token']))
        wait(ready,'headless sign in',35)
        plan('background-inbound','one\n\nsecond')
        push(1000,dict(text='background-inbound'),group=True,mention=True,sender='30003')
        def accepted():
            return db(f"select send_state from {schema}.channel_event where message_id='1000'")=='ACCEPTED'
        wait(accepted,'background automatic reply',45)
        event=db(f"select id from {schema}.channel_event where message_id='1000'")
        assert req('activity/records/'+event)['sendState']=='ACCEPTED'
        assert req('channel/douyin')['sender']['replies']['accepted']==1
        assert not sent()
        assert (root/'browser-sent').read_text().splitlines()==['70001']
        previous=req('channel/douyin')['generation']
        (root/'input.json').unlink()
        (root/'crash').touch()
        wait(lambda:req('channel/douyin')['generation']!=previous and (root/'stalled').exists(),
             'restore to stalled chat shell',60)
        plan('waiting-for-inbox','after restore')
        push(1001,dict(text='waiting-for-inbox'),group=True,mention=True,sender='30003')
        def waiting_state():
            return db(f"select send_state from {schema}.channel_event where message_id='1001'")
        wait(lambda:waiting_state()=='QUEUED','waiting before dispatch')
        wait(lambda:waiting_state() not in ('QUEUED','DISPATCHED','UNKNOWN'),'restore inbox and recheck queued reply',45)
        assert waiting_state()=='ACCEPTED',db(f"select send_state,send_detail from {schema}.channel_event where message_id='1001'")
        assert (root/'stalled').read_text()=='1'
        assert (root/'browser-sent').read_text().splitlines()==['70001','70001']
        reject('channel/douyin/web',request,409)
        req('channel/permissions',req(dy)['permissions'] | dict(canInitiate=True,directSend=True))
        main=req('conversations/main',{})['id']
        prompt='把今天的收盘报告发给抖音好友'
        paragraphs=['A股收盘报告（模拟数据）',
                    '一、主要指数\n· 上证指数 3622.14，-0.15%\n· 深证成指 10806.19，+0.32%\n· 创业板指 2359.21，+1.29%',
                    '二、成交\n两市合计约 1.40 万亿，较前一日约 1.35 万亿略放大。',
                    '三、结构\n主要指数走势分化，创业板指涨幅较大。',
                    '以上仅为回归测试数据。']
        expected='\n'.join(paragraphs)
        tool(prompt,'propose_message',dict(target=ids['direct'],mode='SEND',material='\n\n'.join(paragraphs),
                                            review=False,replyTo=None,mentions=[]))
        plan(prompt,'已提交。')
        plan('approvedMaterial','无关的旧话题，不应生成。')
        turn=req(f'conversations/{main}/turns',dict(clientMessageId=str(uuid4()),text=prompt,**choice))['turnId']
        notice=f"from {schema}.conversation_notice where source_turn='{turn}'"
        wait(lambda:db(f"select state {notice}")=='ACCEPTED','multiline direct message',45)
        assert db(f"select dispatch_payload->>'text' {notice}")==expected
        assert (root/'browser-sent').read_text().splitlines()==['70001','70001','0:1:10001:20002']
        assert not any('approvedMaterial' in str(r['request']) for r in replay.records)
        assert db(f"select count(*) from {schema}.notice_attempt")=='0'
        assert db(f"""select m.text from {schema}.conversation_notice n
            join {schema}.conversation_message m on m.id=n.reply_id where n.source_turn='{turn}'""")==expected
        notice_id=db(f"select id {notice}")
        record=req('activity/records/'+notice_id)
        assert record['sendState']=='ACCEPTED' and record['text']==expected
        print('PASS multiline report matches folded web draft, dispatch, activity and public history without recomposition')
        path='channel/douyin/threads/'+ids['direct']+'/actions'
        revision=req(path+'/control')['status']['control']['revision']
        command=dict(id=str(uuid4()),kind='TEXT',text='private',target=ids['direct'],confirmed=True,
                     revision=revision,reviewed=[],mentions=[])
        result=req(path,command)
        assert result['state']=='ACCEPTED',result
        reject(path,command,409)
        assert (root/'browser-sent').read_text().splitlines()==['70001','70001','0:1:10001:20002','0:1:10001:20002']
        assert req('channel/douyin/web',setting('off'))['web']=='OFF'
        assert not sent()
        print('PASS headless group reply, persistent opt-in, fresh generation, manual friend, no duplicate or SDK fallback')
        return
    if '--recovery' in sys.argv:
        req('channel/permissions',req(dy)['permissions'] | dict(receiveReplies=True))
        def allow(value):
            req('channel/resource-access',dict(permissions=req(dy)['permissions'],access=dict(
                id=ids['group'],history=value,observeAll=False,observeMemory=False,explore=False)))
        allow(True)
        time.sleep(2)
        plan('checkpoint-test','recorded')
        push(1000,dict(text='checkpoint-test'),group=True,mention=True,sender='30003')
        wait(lambda:db(f"SELECT send_state FROM {schema}.channel_event WHERE message_id='1000'")=='ACCEPTED','live checkpoint')
        req('channel/permissions',req(dy)['permissions'] | dict(canInitiate=True))
        before=cursor(),len(sent()),len(replay.records)
        rows=[dict(msgId=str(1000+i),threadId='70001',senderUid='30003',content=json.dumps(dict(text='offline-'+str(i))),
                   createTime=1700000000+i,status=0,msgType=7) for i in range(55)]
        rows[0]['content']=json.dumps(dict(text='checkpoint-test'))
        (root/'history.json').write_text(json.dumps(rows))
        original=req('channel/douyin')['generation']
        (root/'input.json').unlink()
        (root/'crash').touch()
        def complete():
            state=req('channel/douyin')
            return state['generation']!=original and not state['gap'] and state.get('recovery')
        summary=wait(complete,'two page recovery',55)
        assert summary['checked']==summary['total']==1 and summary['recovered']==54,summary
        assert 'offline-54' in str(req(group+'/messages'))
        assert before==(cursor(),len(sent()),len(replay.records))
        assert [r['history'] for r in map(json.loads,(root/'observed.jsonl').read_text().splitlines()) if 'history' in r]==['70001']*2
        allow(False)
        wait(lambda:not req(group+'/messages')['messages'],'cache survived grant withdrawal')
        print('PASS restart, two pages, only authorized scope, no replay, cache cleared on revocation')
        return
    if '--write' in sys.argv:
        path='channel/douyin/threads/'+ids['direct']+'/actions'
        reject('channel/douyin/threads/'+wx_dm+'/actions/control',None,404)
        panel=req(path+'/control')
        revision=panel['status']['control']['revision']
        command=dict(id=str(uuid4()),kind='TEXT',text='local manual test',target=ids['direct'],confirmed=True,
                     revision=revision,reviewed=[],mentions=[])
        reject(path,command | dict(target=ids['group']),400)
        reject(path,command | dict(revision=revision+1),409)
        assert req(path,command)['state']=='ACCEPTED'
        assert req(path+'/'+command['id'])['state']=='ACCEPTED'
        reject(path,command,409)
        assert len(sent())==1
        page=req(dm+'/messages?history=true')
        assert page['source']=='platform' and 'local manual test' in str(page)
        held=req(path+'/control')['status']['control']
        assert held['expiresAt']
        req(path+'/control',dict(action='RETURN',revision=held['revision']))
        main=req('conversations/main',{})['id']
        def run_tool(name,args):
            prompt='test '+str(uuid4())
            tool(prompt,name,args)
            plan(prompt,'OK')
            turn=req(f'conversations/{main}/turns',dict(clientMessageId=str(uuid4()),text=prompt,**choice))['turnId']
            wait(lambda:req('turns/'+turn)['turn']['state']=='COMPLETED','Web turn incomplete')
            return next(t for t in req('turns/'+turn)['tools'] if t['tool']==name)
        for allowed in [True,False]:
            req('channel/resource-access',dict(permissions=req(dy)['permissions'],access=dict(
                id=ids['direct'],history=allowed,observeAll=False,observeMemory=False,explore=False)))
            assert db(f"SELECT history_allowed FROM {schema}.channel_resource WHERE conversation_id='{ids['direct']}'")==('t' if allowed else 'f')
            lookup=run_tool('read_channel',dict(kind='MESSAGES',thread=ids['direct'],offset=0))
            assert lookup['state']==('SUCCEEDED' if allowed else 'SKIPPED'),lookup
            if allowed: assert any('local manual test' in json.dumps(r['request']) for r in replay.records)
        req('channel/permissions',req(dy)['permissions'] | dict(canInitiate=True,directSend=True))
        time.sleep(2)
        if '--independent' in sys.argv:
            req('channel/permissions',req(dy)['permissions'] | dict(receiveReplies=True))
            def deliver(prompt,expected,review=False):
                tool(prompt,'find_conversations',dict(query='聚餐群',offset=0))
                tool(prompt,'propose_message',dict(target=ids['group'],mode='EXACT',material=expected,
                                                   review=review,replyTo=None,mentions=[]))
                tool(prompt,'find_conversations',dict(query='聚餐群',offset=0))
                plan(prompt,'OK')
                turn=req(f'conversations/{main}/turns',dict(clientMessageId=str(uuid4()),text=prompt,**choice))['turnId']
                def status():
                    return db(f"select state from {schema}.conversation_notice where source_turn='{turn}'")
                wait(lambda:req('turns/'+turn)['turn']['state']=='COMPLETED','Web turn incomplete')
                notice=db(f"select id from {schema}.conversation_notice where source_turn='{turn}'")
                current=[str(r['request']) for r in replay.records if notice in str(r['request'])]
                state='REVIEW' if review else 'PENDING_DELIVERY'
                expected_state=f'"state":"{state}","requiresApproval":{str(review).lower()}'
                assert current and expected_state in current[-1], 'incorrect approval state in model context'
                if not review:
                    assert all('"state":"REVIEW"' not in item for item in current), 'leaked internal review state'
                return status
            (root/'send-response.json').write_text(json.dumps(dict(statusCode=0,checkCode=10502)))
            old=deliver('把第一条带给聚餐群','第一条')
            wait(lambda:old()=='UNKNOWN','expected unresolved receipt')
            (root/'send-response.json').unlink()
            fresh=deliver('跟聚餐群说一声周六见','周六见')
            wait(lambda:fresh()=='ACCEPTED','new instruction blocked by previous unknown')
            requests=[str(r['request']) for r in replay.records if '跟聚餐群说一声周六见' in str(r['request'])]
            assert any('"state":"UNKNOWN","requiresApproval":false' in r for r in requests), 'previous receipt missing from Web context'
            follow='能说得更清楚些吗？'
            plan(follow,'说的是周六。')
            push(1002,dict(text=follow),group=True,mention=True,sender='30003')
            wait(lambda:len(sent())==4,'follow-up to authorized outbound')
            public=next(str(r['request']) for r in replay.records if follow in str(r['request']))
            assert '"authorizedOutbound": "周六见"' in public
            assert '跟聚餐群说一声' not in public and '第一条' not in public
            held=deliver('拟一句周日见，给我看过再说','周日见',True)
            wait(lambda:held()=='REVIEW','explicit review lost')
            time.sleep(6)
            assert old()=='UNKNOWN' and held()=='REVIEW'
            assert [s['text'] for s in sent()]==['local manual test','第一条','周六见','说的是周六。'],sent()
            print('PASS independent Web instructions, no resend, explicit review preserved')
            return
        (root/'send-response.json').write_text(json.dumps(dict(statusCode=3,checkCode=10509)))
        command.update(id=str(uuid4()),revision=req(path+'/control')['status']['control']['revision'])
        assert req(path,command)['state']=='FAILED'
        assert req('channel/douyin')['restricted']
        reject(path,command | dict(id=str(uuid4())),409)
        denied=run_tool('propose_message',dict(target=ids['direct'],mode='EXACT',material='blocked',review=False,replyTo=None,mentions=[]))
        assert denied['state']=='SKIPPED' and 'CHANNEL_SEND_UNAVAILABLE' in str(denied),denied
        assert len(sent())==2
        if os.environ.get('DY_UI'):
            subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
                dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD=ids['direct'],DY_WRITE='1'))
        print('PASS manual claim, duplicate, cross-channel denial, private history grant and revocation, 10509 block')
        return
    if '--profile' in sys.argv:
        def profile_access(value,learn=False):
            return req('channel/resource-access',dict(permissions=req(dy)['permissions'],
                access=dict(id=ids['direct'],history=False,observeAll=False,explore=value,observeMemory=learn)))
        path='memory/identities'
        def directory():
            return {a['account']:a for a in req(path+'/directory')['accounts']}
        people=wait(lambda: rows if 'lin' in (rows:=directory()) else None,'missing WeChat friend')
        assert people['20002']['name']=='本人' and people['20002']['friend']
        assert people['30003']['name']=='小林' and people['30003']['groups'][0]['id']==ids['group'],people
        assert 'friend' not in people
        pair=dict(firstContact=people['lin']['contact'],secondContact=people['30003']['contact'],name='小林')
        reject(path,pair | dict(secondContact=pair['secondContact'] | dict(account='99999')),409)
        assert db(f"select count(*) from {schema}.memory_social_actor where speaker_key in ('lin','30003')")=='0'
        person=req(path,pair)['personId']
        identities=req('memory/overview?view=identities')
        platforms=identities['platforms']
        assert platforms['douyin']==dict(label='抖音',idType='UID')
        assert platforms['wechat']==dict(label='微信',idType='ID')
        accounts=identities['profiles']
        assert any(p['id']==person and {a['id'] for a in p['accounts']}=={'lin','30003'} for p in accounts)
        profile=req('memory/overview?entity='+person)['profiles'][0]
        assert profile['size']==0 and profile['basis']=='confirmed'
        assert req('memory/overview?view=catalog&filter=30003')['profiles'][0]['id']==person
        linked=directory()
        for uid in ['30003','lin']:
            assert linked[uid]['confirmedName']=='小林'
            req(path+'/'+linked[uid]['id']+'/unlink',{})
        assert not directory()['30003'].get('confirmedName')
        assert not req('memory/overview?entity='+person)['profiles']
        print('PASS directory-only WeChat friend and Douyin group member, invalid UID rejection, link and unlink',flush=True)
        profile_access(True)
        main=req('conversations/main',{})['id']
        def read(kind):
            prompt=kind+str(uuid4())
            tool(prompt,'read_channel',dict(kind=kind,thread=ids['direct'],offset=0))
            plan(prompt,'OK')
            turn=req(f'conversations/{main}/turns',dict(clientMessageId=str(uuid4()),text=prompt,**choice))['turnId']
            wait(lambda:req('turns/'+turn)['turn']['state']=='COMPLETED','Web turn incomplete')
            return next(t for t in req('turns/'+turn)['tools'] if t['tool']=='read_channel')
        profile=read('PROFILE')
        assert profile['state']=='SUCCEEDED',profile
        assert any('城市摄影' in json.dumps(r['request'],ensure_ascii=False) for r in replay.records)
        def retained():
            return int(db(f"set search_path to {schema}; select count(distinct source_id) from memory_search_fragment where quote like '%城市摄影%'").splitlines()[-1])
        assert retained()==0, 'reading alone must not authorize remembering'
        profile_access(True,True)
        assert read('PROFILE')['state']=='SUCCEEDED'
        assert read('PROFILE')['state']=='SUCCEEDED'
        assert retained()==1, 'duplicate profile or missing memory'
        assert read('MESSAGES')['state']=='SKIPPED'
        assert read('POSTS')['state']=='SKIPPED'
        profile_access(False)
        assert retained()==0, 'revocation must remove prior snapshot from recall'
        assert read('PROFILE')['state']=='SKIPPED'
        if os.environ.get('DY_UI'):
            subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
                dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD='exploration'))
        assert not sent()
        print('PASS direct profile through real adapter, simulated SDK, no history access or unsupported posts')
        return
    if '--received-images' in sys.argv:
        assert '--media' in sys.argv
        assert not any(t.get('history') for t in req(dy)['overrides'])
        def media(enabled,mid):
            req('channel/permissions',req(dy)['permissions'] | dict(receiveReplies=True,mediaRead=enabled))
            before=cursor()
            push(mid,dict(text=token_hex(4)),group=True,sender='30003')
            wait(lambda:cursor()>before,'bridge did not observe the new media grant')
        media(True,200)
        image=dict(origin_url_list=['https://test.douyinpic.com/pixel.png'])
        def answer(mid):
            wait(lambda:db(f"SELECT send_state FROM {schema}.channel_event WHERE message_id='{mid}'")=='ACCEPTED',f'answer {mid}')
            return replay.records[-1]['request']
        def picture(request):
            return 'data:image/jpeg;base64,' in str(request['messages'])
        def ask(mid,text,message):
            tool(text,'read_channel',dict(kind='MEDIA',thread=None,search=None,cursor=None,message=message,
                 offset=0,author=None,**{'from':None,'until':None}))
            plan(text,'已答复')
            push(mid,dict(text=text))
            return answer(mid)
        plan('[图片]','看到了')
        push(201,image,type=27)
        first=answer(201)
        assert picture(first) and len(replay.records)==1 and 'Current image' in str(first)
        assert db(f"SELECT count(*) FROM {schema}.conversation_tool_call")=='0'
        assert picture(ask(202,'尊嘟假嘟','201'))
        assert not picture(replay.records[-2]['request']) and 'Earlier received image IDs' in str(replay.records[-2]['request'])
        assert db(f"SELECT count(*) FROM {schema}.conversation_tool_call WHERE state='SUCCEEDED' AND receipt->>'id'='201'")=='1'
        plan('手打占位符','收到')
        push(203,dict(text='手打占位符 [图片]'))
        assert not picture(answer(203))
        assert not picture(ask(204,'试读文字消息','203'))
        plan('Current image','群内已收到')
        push(205,image,type=27,group=True,mention=True,sender='30003')
        assert picture(answer(205))
        assert not picture(ask(206,'试读另一会话的图片','205'))
        assert db(f"SELECT count(*) FROM {schema}.conversation_tool_call WHERE state='SKIPPED'")=='2'
        plan('IMAGE_UNAVAILABLE','图片暂时取不到')
        push(211,dict(origin_url_list=['https://invalid.example/pixel.png']),type=27)
        unavailable=answer(211)
        assert not picture(unavailable) and 'IMAGE_UNAVAILABLE' in str(unavailable)
        before=cursor()
        push(212,{},remove='211')
        wait(lambda:cursor()>before,'image recall not processed')
        assert not picture(ask(213,'回看已撤回的图片','211'))
        assert db(f"SELECT state FROM {schema}.conversation_tool_call t JOIN {schema}.channel_event e ON t.turn_id=e.turn_id WHERE e.message_id='213'")=='SKIPPED'
        channel_rows=req(dm+'/messages')['messages']
        row=next(m for m in channel_rows if m['id']=='201')
        assert row['media'][0]['type']=='image' and 'test.douyinpic.com' not in str(row)
        attachment=dm+'/attachment?message=201&preview=true&revision='+row['revision']
        with browser.open(origin+'/api/'+attachment) as response:
            assert response.headers.get_content_type()=='image/png' and response.read().startswith(b'\x89PNG')
        reject(attachment.replace(ids['direct'],ids['group']),None,404)
        reject(attachment.replace(row['revision'],'stale'),None,404)
        plan('[语音]','已收到音频')
        push(214,dict(resource_url=dict(url_list=['https://test.douyinvod.com/voice.wav'])),type=17)
        assert 'NOT_TRANSCRIBED' in str(answer(214)['messages'])
        plan('[文件]','已读文档')
        push(215,dict(name='meeting.txt',uri='https://test.byteimg.com/meeting.txt'),type=6)
        assert 'sample meeting minutes' in str(answer(215)['messages'])
        assert 'sample meeting minutes' not in str(ask(216,'尝试读取上一条文档','215')['messages'][-1])
        assert db(f"SELECT state FROM {schema}.conversation_tool_call t JOIN {schema}.channel_event e ON t.turn_id=e.turn_id WHERE e.message_id='216'")=='SKIPPED'
        media(False,210)
        plan('[图片]','没有媒体权限')
        push(207,image,type=27)
        assert not picture(answer(207))
        assert not picture(ask(208,'撤权后试读','201'))
        assert not any(t.get('history') for t in req(dy)['overrides'])
        print('PASS Douyin direct/group images, on-demand follow-up, fake placeholder, cross-thread denial, unavailable image, recall and revocation')
        return
    challenge=req(dm+'/owner-link',{})
    push(101,dict(text=challenge['code']),group=True)
    wait(lambda:cursor()>=1,'ignored group code')
    assert not req(dy).get('ownerSubject')
    push(102,dict(text=challenge['code']))
    wait(lambda:req(dy).get('ownerSubject')=='20002','pairing')
    if '--questions' in sys.argv:
        g=req('channel/permissions',req(dy)['permissions'] | dict(receiveReplies=True,canInitiate=True))['permissions']
        def mode(grants, value):
            changed=req('channel/question-mode',dict(connection=grants['connection'],version=grants['version'],mode=value))
            assert changed['questionMode']==value
        def pending(prompt):
            return next((r for r in req('activity/records?pending=true')['entries'] if prompt in r['text']),None)
        def ask(mid, prompt, question):
            tool(prompt,'ask_owner',dict(question=question))
            wx['event']('70001',str(mid),prompt,sender='wxid_lin',mention=True)
            return wait(lambda:pending(prompt),'Question absent from Activity')
        def attempts(q):
            return db(f"""SELECT c.application||':'||w.state||':'||w.question_route
                FROM {schema}.channel_work_notice w JOIN {schema}.channel_connection c ON c.id=w.connection_id
                WHERE w.source_turn_id='{q["turn"]}' ORDER BY w.created_at""").splitlines()
        def delivered(q, expected):
            wait(lambda:attempts(q)==expected,'Unexpected private routing: '+str(attempts(q)))

        reject('channel/question-mode',dict(connection=g['connection'],version=g['version']-1,mode='MUTE'),409)
        assert req('activity/attention?foreground=true')['pending']==0
        q=ask(141,'这次谁来主持？','你来主持吗？')
        time.sleep(2.5)
        assert not attempts(q) and req('activity/attention?foreground=true')['pending']==1
        mode(g,'PREFER')
        delivered(q,['douyin:ACCEPTED:PREFERRED'])
        assert not wx['sends'] and sent()[-1]['thread']=='0:1:10001:20002' and '你来主持吗' in sent()[-1]['text']
        decision='我来主持，私人备注不透露。'
        tool(decision,'resolve_channel_question',dict(turn=q['turn'],publicAnswer='我来主持'),'你来主持吗')
        plan(decision,'已交给原对话处理。')
        plan('ownerAnswerAuthorizedForThisConversation','本人确认主持。')
        wx['event']('friend','142',decision)
        wait(lambda:len(wx['sends'])==2,'private acknowledgement and original audience reply')
        assert [s for s in wx['sends'] if s['threadId']=='70001']==[dict(threadId='70001',text='本人确认主持。')]
        reject('channel/questions/'+q['id'],dict(turn=q['turn'],text='重复答复'),409)
        assert not req('activity/attention')['pending']
        print('PASS active Web, preferred paired private route, different private reply, original group once',flush=True)

        # The provider explicitly rejects one attempt. Its evidence survives fallback.
        (root/'send-response.json').write_text(json.dumps(dict(statusCode=0,checkCode=8610)))
        failed=ask(143,'接送要几个人？','需要安排接送吗？')
        delivered(failed,['douyin:FAILED:PREFERRED','wechat:ACCEPTED:RECENT'])
        assert wx['sends'][-1]['threadId']=='friend' and '接送' in wx['sends'][-1]['text']
        (root/'send-response.json').unlink()
        unresolved=ask(144,'几点散场？','timeout-answer')
        delivered(unresolved,['douyin:UNKNOWN:PREFERRED'])
        mode(g,'AUTO')
        # Verified owner activity on WeChat out-ranks the originating Douyin transport.
        tool('帮忙问下晚饭地点','ask_owner',dict(question='晚饭地点可以公布吗？'))
        push(145,dict(text='帮忙问下晚饭地点'),group=True,mention=True,sender='30003')
        newest=wait(lambda:pending('帮忙问下晚饭地点'),'Douyin question missing')
        delivered(newest,['wechat:ACCEPTED:RECENT'])
        assert '晚饭地点' in wx['sends'][-1]['text']
        assert attempts(unresolved)==['douyin:UNKNOWN:PREFERRED']
        print('PASS definite failure fallback, unknown receipt held, recent verified DM for another app',flush=True)
        mode(g,'MUTE')
        mode(wx_grants,'MUTE')
        muted=ask(146,'再问一下能带家人吗？','能带家人吗？')
        time.sleep(3)
        assert not attempts(muted)
        wx['inbox'].append(dict(cursor=str(len(wx['inbox'])+1),kind='message.recalled',
                                data=dict(threadId='70001',messageId='146')))
        wait(lambda:not pending('再问一下能带家人吗？'),'revocation did not close question')
        mode(wx_grants,'AUTO')
        time.sleep(2.5)
        assert not attempts(muted) and attempts(unresolved)==['douyin:UNKNOWN:PREFERRED']
        print('PASS both channels muted, withdrawn question never reappears',flush=True)
        return
    if '--history' in sys.argv:
        history=group+'/messages?history=true'
        assert not any(t.get('history') for t in req(dy)['overrides'])
        assert not req(dm+'/messages?history=true')['messages']
        (root/'remote-only').touch()
        rows=[dict(msgId=str(1000+i),threadId='70001',senderUid='30003',content=json.dumps(dict(text='活动记录'+str(i))),
                   createTime=1700000000+i,status=0,msgType=7) for i in range(54)]
        (root/'history.json').write_text(json.dumps(rows))
        assert not req(group+'/messages')['messages']
        first=req(history)
        assert first['source']=='platform' and len(first['messages'])==50 and first['nextCursor']
        view=req(inbox)
        assert view['account']=='回放助手' and view['avatar']
        friend=next(row for row in view['threads'] if row['kind']=='direct')
        assert friend['faces'][0]['name']=='本人' and friend['faces'][0]['avatar']
        assert all(m['sender']=='小林' and m['avatar'] for m in first['messages'])
        assert 'image.invalid' not in str((view,first))
        assert len({view['avatar'],friend['faces'][0]['avatar'],first['messages'][0]['avatar']})==3
        second=req(history+'&cursor='+first['nextCursor'])
        assert not second.get('nextCursor')
        assert [m['id'] for m in first['messages']+second['messages']]==[m['msgId'] for m in reversed(rows)]
        assert not req(group+'/messages')['messages']
        if os.environ.get('DY_UI'):
            subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
                dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD=ids['group'],DY_HISTORY='1'))
        (root/'history-down').touch()
        fallback=req(history)
        assert fallback['source']=='fallback' and not fallback['messages']
        assert not sent() and not replay.records
        assert db(f"SELECT count(*) FROM {schema}.channel_read")=='0'
        print('PASS owner browsing without agent history grant, empty cache, two platform pages, fallback and no model or send',flush=True)
        return
    if set(sys.argv).intersection({'--query','--scope','--quote','--owner-quote'}):
        def grant(app,target,history,owner_requests,natural=False):
            permissions=req(app)['permissions']
            req('channel/resource-access',dict(permissions=permissions,access=dict(id=target,history=history,
                observeAll=False,ownerRequests=owner_requests,naturalReplies=natural)))
        def read(target,**opts):
            return dict(kind='MESSAGES',thread=target,search=None,cursor=None,message=None,offset=0,
                        author=None,**{'from':None,'until':None}) | opts
        def checked(prompt,target,answer):
            tool(prompt,'find_conversations',dict(query='聚餐群',offset=0))
            tool(prompt,'read_channel',read(target))
            plan(prompt,answer)
        def evidence(prompt,expected):
            records=[r['request'] for r in replay.records if prompt in str(r['request'])]
            assert records and 'Audience: ORIGIN GROUP' in str(records[-1])
            assert all(x in str(records[-1]) for x in expected),str(records[-1]['messages'][-1])[:500]
            return str(records[-1])
        def wx_ask(mid,text):
            count=len(wx['sends'])
            wx['event']('70001',mid,text,sender='friend',mention=True)
            wait(lambda:len(wx['sends'])>count,'missing WeChat group answer',90)
            assert wx['sends'][-1]['threadId']=='70001'
        def dy_ask(mid,text,author='20002'):
            count=len(sent())
            push(mid,dict(text=text),group=True,mention=True,sender=author)
            wait(lambda:len(sent())>count,'missing Douyin group answer',90)
            assert sent()[-1]['thread']=='70001'
        def sync_revision(mid):
            before=cursor()
            push(mid,dict(text=token_hex(4)),group=True,sender='30003')
            wait(lambda:cursor()>before,'bridge did not observe the new revision')
            return before
        def platform_reads():
            return [r['history'] for r in map(json.loads,(root/'observed.jsonl').read_text().splitlines()) if 'history' in r]
        if '--owner-quote' in sys.argv:
            req('channel/permissions',req(dy)['permissions'] | dict(receiveReplies=True))
            grant(dy,ids['group'],False,True,True)
            before=sync_revision(900)
            plan('发言测试','本群原文')
            dy_ask(901,'发言测试')
            server=db(f"SELECT server_id FROM {schema}.channel_event WHERE message_id='901'")
            assert server.isdigit(),server
            reference=dict(refMessageId=server,refMessageStatus=0,hint='不可信引用内容')
            for mid,sender in [(902,'20002'),(903,'30003')]:
                text='引用请求'+str(mid)
                plan(text,'已回答')
                push(mid,dict(text=text),group=True,sender=sender,referenceInfo=reference)
                wait(lambda:len(sent())==mid-900,'quoted reply')
                request=replay.records[-1]['request']
                assert ('Audience: ORIGIN GROUP' in str(request))==(mid==902)
                if mid==903:
                    archive=next(t['function'] for t in request['tools'] if t['function']['name']=='read_channel')
                    assert archive['parameters']['properties']['kind']['enum']==['AVATAR']
                assert '本群原文' in str(request) and '不可信引用内容' not in str(request)
            follow='继续刚才的事'
            tool(follow,'use_personal_assistant',{},'Current admission: FOLLOW_UP')
            plan(follow,'已继续')
            push(904,dict(text=follow),group=True)
            wait(lambda:len(sent())==4,'native follow up')
            evidence(follow,[follow])
            push(905,dict(text='无效引用'),group=True,referenceInfo=reference|dict(refMessageId='999'))
            wait(lambda:cursor()>=before+6,'invalid reference')
            assert not db(f"SELECT id FROM {schema}.channel_event WHERE message_id='905'")
            if '--media' in sys.argv:
                prompt='群友请制作一份会议纪要文档'
                tool(prompt,'create_document',dict(format='docx',rows=[['会议','讨论安排']],attachment=None))
                plan(prompt,'完成')
                dy_ask(906,prompt,'30003')
                assert sent()[-1]['text']=='[verified file]',sent()[-1]
                wait(lambda:db(f"SELECT send_state FROM {schema}.channel_event WHERE message_id='906'")=='ACCEPTED','artifact receipt')
                print('PASS Douyin participant original group document')
                req('channel/permissions',req(dy)['permissions'] | dict(mediaRead=True))
                grant(dy,ids['group'],True,True)
                sync_revision(907)
                push(908,dict(origin_url_list=['https://test.douyinpic.com/pixel.png']),group=True,type=27,sender='30003')
                prompt='这张图有什么？'
                tool(prompt,'read_channel',read(None,kind='MEDIA',message='908'),'引用消息 ID 908')
                plan(prompt,'已识别')
                push(909,dict(text=prompt),group=True,sender='30003',mention=True,
                     referenceInfo=dict(refMessageId='908',refMessageStatus=0,hint='untrusted-hint'))
                wait(lambda:len(sent())==6,'participant image reply')
                last=replay.records[-1]['request']
                assert 'untrusted-hint' not in str(last) and 'data:image/jpeg;base64,' in str(last)
                assert db(f"SELECT count(*) FROM {schema}.conversation_tool_call WHERE receipt->>'id'='908' AND state='SUCCEEDED'")=='1'
                print('PASS Douyin participant quoted image, original message and visual evidence')
            print('PASS Douyin owner mention, verified quote, participant isolation, follow-up and invalid reference')
            return
        if '--quote' in sys.argv:
            grant(wechat,wx_group,True,True,True)
            req('channel/permissions',req(dy)['permissions'] | dict(canInitiate=True,directSend=True))
            grant(dy,ids['group'],True,False)
            excerpt='轮值安排发到那边了吗'+token_hex(4)
            quote=dict(type=1,serverId='808',state='embedded',senderId='friend',direction='incoming',embeddedText=excerpt)
            mention='@回放助手'
            plan(mention,'你是问引用里的安排吗？')
            wx['event']('70001','501',mention,sender='friend',mention=True,quote=quote)
            wait(lambda:len(wx['sends'])==1,'no quote reply',60)
            evidence(mention,[excerpt,'quote belongs to the current message','"mentionsYou": true'])
            user=[m for m in replay.records[-1]['request']['messages'] if m['role']=='user'][-1]
            assert json.loads(user['content'])=={'text':mention,'untrustedQuote':excerpt}
            assert not sent()
            follow='帮忙给另一个群发条新通知'
            plan(follow,'你想发到哪个群？内容是什么？')
            wx['event']('70001','502',follow,sender='friend')
            wait(lambda:len(wx['sends'])==2,'no follow-up',60)
            request=replay.records[-1]['request']
            assert 'Current admission: FOLLOW_UP' in str(request)
            assert 'propose_message' not in {t['function']['name'] for t in request['tools']}
            print('PASS bare mention binds quoted context and ambiguous follow-up can clarify locally',flush=True)
            prompt='请往抖音聚餐群发一句大家好'
            tool(prompt,'find_conversations',dict(query='聚餐群',offset=0))
            tool(prompt,'propose_message',dict(target=ids['group'],mode='EXACT',material='大家好',review=False,replyTo=None,mentions=[]))
            plan(prompt,'已提交，等待投递。')
            wx_ask('503',prompt)
            evidence(prompt,['textProposalAllowed','directTextEnabled',ids['group'],'PENDING_DELIVERY'])
            flags=db(f"""SELECT item->>'textProposalAllowed',item->>'directTextEnabled'
                FROM {schema}.conversation_tool_call t, jsonb_array_elements(t.receipt->'conversations') item
                WHERE t.tool='find_conversations' AND item->>'target'='{ids['group']}'""")
            assert flags=='true|true',flags
            def notice_id(state,automatic):
                return db(f"""SELECT id FROM {schema}.conversation_notice WHERE state='{state}'
                            AND target='{ids['group']}' AND composition->>'auto'='{str(automatic).lower()}'""")
            wait(lambda:notice_id('ACCEPTED',True),'simulated automatic cross-group delivery',60)
            assert len(sent())==1 and sent()[0]['thread']=='70001' and sent()[0]['text']=='大家好'
            print('PASS verified owner mention delivers once to the simulated target without approval',flush=True)
            def report(state,expected):
                wait(lambda:db(f"""SELECT count(*) FROM {schema}.channel_work_notice r
                    JOIN {schema}.conversation_notice d ON d.id=r.delivery_id
                    JOIN {schema}.channel_event e ON e.id=r.origin_event
                    WHERE r.delivery_state='{state}' AND r.state='ACCEPTED' AND r.thread_id=e.thread_id
                      AND r.connection_id=e.connection_id AND d.target='{ids['group']}'""")=='1',
                    'no unique report to the source group for '+state,60)
                assert expected in wx['sends'][-1]['text'] and wx['sends'][-1]['threadId']=='70001'
            report('ACCEPTED','已发送')
            assert len(wx['sends'])==4 and len(sent())==1
            print('PASS one status update to the origin after target acceptance',flush=True)
            if '--delivery' in sys.argv:
                for i,(state,code,expected) in enumerate([('FAILED',8610,'发送失败'),('UNKNOWN',10502,'待核对')]):
                    (root/'send-response.json').write_text(json.dumps(dict(statusCode=0,checkCode=code)))
                    material=token_hex(8)
                    query='请向聚餐群发送 '+material
                    tool(query,'propose_message',dict(target=ids['group'],mode='EXACT',material=material,
                                                     review=False,replyTo=None,mentions=[]))
                    plan(query,'正在提交。')
                    wx_ask(str(800+i),query)
                    report(state,expected)
                    detail=req('channel/notices/'+notice_id(state,True))
                    proof=json.loads(detail['composition'])['evidence']
                    detail=proof.pop('detail')
                    assert ('内容检查' if state=='FAILED' else '审核') in detail and detail in wx['sends'][-1]['text']
                    assert proof==dict(statusCode=0,checkCode=code),proof
                    assert material not in wx['sends'][-1]['text'] and str(code) not in wx['sends'][-1]['text']
                time.sleep(8)
                assert len(sent())==3 and len(wx['sends'])==8
                print('PASS rejection and unresolved receipt preserve codes, no resubmit or duplicate callback',flush=True)
                (root/'send-response.json').unlink()
                req('channel/permissions',req(dy)['permissions'] | dict(receiveReplies=True))
                grant(dy,ids['group'],True,True)
                req('channel/permissions',req(wechat)['permissions'] | dict(canInitiate=True,directSend=True))
                # Cross one intake cycle after changing grants. A message captured under
                # the previous revision must never pick up the new owner authority.
                before=cursor()
                push(801,dict(text=token_hex(4)),group=True,sender='30003')
                wait(lambda:cursor()>before,'bridge did not observe the new revision')
                material=token_hex(7)
                back='发到微信聚餐群 '+material
                tool(back,'propose_message',dict(target=wx_group,mode='EXACT',material=material,
                                                 review=False,replyTo=None,mentions=[]))
                plan(back,'等发送结果。')
                dy_ask(802,back)
                wait(lambda:len(sent())==5,'missing reverse status update',60)
                assert len(wx['sends'])==9 and wx['sends'][-1]['text']==material
                assert sent()[-1]['thread']=='70001' and '已发送' in sent()[-1]['text']
                print('PASS identical native group ids, WeChat accepts once, report returns to Douyin only',flush=True)
                return
            reaction='[ThumbsUp]'
            tool(reaction,'decide_reply',dict(decision='ACK',text=None))
            wx['event']('70001','ack',reaction,sender='friend')
            wait(lambda:db(f"SELECT decision FROM {schema}.channel_event WHERE message_id='ack'")=='ACK','silent reaction')
            assert 'Previous verified request' in str(replay.records[-1]['request'])
            assert 'ACCEPTED' in str(replay.records[-1]['request'])
            again='那再往刚才那个群发一句晚上见'
            tool(again,'use_personal_assistant',{},'Current admission: FOLLOW_UP')
            tool(again,'find_conversations',dict(query='聚餐群',offset=0),'Audience: ORIGIN GROUP',prompt)
            tool(again,'propose_message',dict(target=ids['group'],mode='EXACT',material='晚上见',review=False,replyTo=None,mentions=[]))
            plan(again,'已提交第二条，等待投递。')
            wx['event']('70001','follow',again,sender='friend')
            wait(lambda:len(wx['sends'])==6,'missing follow-up reply or receipt',60)
            evidence(again,[prompt,'textProposalAllowed','PENDING_DELIVERY'])
            assert sent()[-1]['thread']=='70001' and [x['text'] for x in sent()]==['大家好','晚上见']
            assert '已发送' in wx['sends'][-1]['text'] and not notice_id('REVIEW',False)
            assert db(f"SELECT count(*) FROM {schema}.conversation_notice WHERE state='ACCEPTED' AND target='{ids['group']}'")=='2'
            print('PASS verified WeChat follow-up delivers once to the same Douyin target without re-approval',flush=True)
            for mid,review,request in [('504',True,'发之前先让我确认一下文字'),('505',False,'再往抖音聚餐群发一条通知')]:
                if not review:
                    req('channel/permissions',req(dy)['permissions'] | dict(directSend=False))
                tool(request,'propose_message',dict(target=ids['group'],mode='SEND',material='另一个通知',
                                                    review=review,replyTo=None,mentions=[]))
                plan(request,'等你确认。')
                wx_ask(mid,request)
                notice=notice_id('REVIEW',False)
                assert notice and len(sent())==2
                path='channel/notices/'+notice
                proposal=req(path)
                assert proposal['application']=='douyin' and proposal['target']==ids['group']
                req(path,dict(action='CANCEL',version=proposal['version']))
            assert len(sent())==2
            print('PASS explicit review and disabled target direct send both wait for approval',flush=True)
            req('channel/permissions',req(dy)['permissions'] | dict(directSend=True))
            pending='请给抖音聚餐群发条新的集合通知'
            material='西门集合'+token_hex(5)
            tool(pending,'propose_message',dict(target=ids['group'],mode='SEND',material=material,
                                                review=False,replyTo=None,mentions=[]))
            replay.rules[fixture_model].append({'include':[pending,'PENDING_DELIVERY'],
                'actions':[{'gate':'before-send'},{'text':material},{'finish':'stop'},{'done':True}]})
            try:
                wx['event']('70001','506',pending,sender='friend',mention=True)
                wait(lambda:notice_id('REVIEW',True),'source did not stage the outbound before completion',60)
                grant(wechat,wx_group,True,False,True)
            finally:
                with replay.condition:
                    replay.gates.add('before-send')
                    replay.condition.notify_all()
            wait(lambda:notice_id('CANCELLED',True),'source revocation did not stop the queued message',60)
            wait(lambda:db(f"SELECT returned_state FROM {schema}.conversation_notice WHERE id='{notice_id('CANCELLED',True)}'")=='CANCELLED','not settled')
            assert len(sent())==2 and db(f"SELECT count(*) FROM {schema}.channel_work_notice WHERE delivery_state='CANCELLED'")=='0'
            print('PASS revoking the source group before the originating turn commits prevents dispatch',flush=True)
            return
        if '--scope' in sys.argv:
            grant(wechat,wx_group,True,False)
            grant(dy,ids['group'],True,False)
            (root/'remote-only').touch()
            limited='看看另一边聚餐的人怎么说'
            plan(limited,'本群没有开启本人指令。')
            wx_ask('401',limited)
            request=replay.records[-1]['request']
            names={t['function']['name'] for t in request['tools']}
            assert 'owner requests are disabled' in str(request)
            assert 'find_conversations' not in names and ids['group'] not in str(request)
            assert "Enabled channel applications" not in str(request)
            print('PASS paired sender without group grant has a precise local scope and no cross-chat directory',flush=True)
            grant(wechat,wx_group,True,True,True)
            private='确认编号'+token_hex(8)
            push(402,dict(text=private),group=True,sender='30003')
            wait(lambda:cursor()>=3,'cache source')
            query='抖音那边大家约饭的群发的编号是什么'
            tool(query,'find_conversations',dict(query='大家约饭',offset=0))
            tool(query,'read_channel',read(ids['group']))
            plan(query,private)
            assert not req(group+'/messages')['messages'] and not platform_reads()
            wx_ask('402',query)
            assert platform_reads()==['70001'] and not req(group+'/messages')['messages']
            evidence(query,['Enabled channel applications','otherReadableGroups','聚餐群',ids['group'],private,'one read-only platform page'])
            assert wx['sends'][-1]['text']==private and not sent()
            print('PASS owner has enabled applications and authorized alternatives for an informal group name',flush=True)
            server=list(wx['receipts'].values())[-1]['serverId']
            wx['messages']['delivered']=wx['messages']['402'] | dict(id='delivered',serverId=server,
                senderId='assistant',direction='outgoing',body=private)
            hello='现在方便说话吗'
            plan(hello,'在。')
            wx['event']('70001','403',hello,sender='friend')
            wait(lambda:len(wx['sends'])==3,'missing follow-up',90)
            request=str(replay.records[-1]['request'])
            assert 'Current admission: FOLLOW_UP' in request and 'Verified sender: OWNER' in request
            assert private not in request and query not in request and ids['group'] not in request
            assert wx['sends'][-1]['text']=='在。' and not sent()
            assert platform_reads()==['70001']
            print('PASS natural follow-up excludes owner task, native recent copy and last tool-backed reply',flush=True)
            late='late-result/'+token_hex(8)
            push(404,dict(text=late),group=True,sender='30003')
            wait(lambda:cursor()>=4,'late source')
            permissions=req(dy)['permissions']
            race='再核对一下约饭群的最新消息'
            tool(race,'read_channel',read(ids['group']))
            plan(race,'无法读取最新记录。')
            pause=root/'pause-history'
            pause.touch()
            before=int(db(f"SELECT count(*) FROM {schema}.conversation_tool_call WHERE state='SKIPPED'"))
            try:
                wx['event']('70001','404',race,sender='friend',mention=True)
                wait(lambda:len(platform_reads())==2,'platform request never started',60)
                req('channel/resource-access',dict(permissions=permissions,access=dict(id=ids['group'],history=False,
                    observeAll=False,ownerRequests=False,naturalReplies=False)))
            finally:
                pause.unlink()
            wait(lambda:int(db(f"SELECT count(*) FROM {schema}.conversation_tool_call WHERE state='SKIPPED'"))>before,
                 'late platform page not discarded',60)
            assert late not in str(replay.records) and not sent()
            print('PASS revoked target drops delayed platform history before model delivery',flush=True)
            return
        grant(wechat,wx_group,False,True)
        grant(dy,ids['group'],True,False)
        time.sleep(2)
        original='露台的夜场改到八点。'
        push(301,dict(text=original),group=True,sender='30003')
        wait(lambda:cursor()>=3,'cache source')
        def unread():
            view=req(inbox+'&thread='+ids['group'])
            assert view['unreadStatus']=='PARTIAL'
            row=next(t for t in view['threads'] if t['id']==ids['group'])
            assert row['agentUnread']==len(row['agentUnreadIds'])
            return row['agentUnreadIds']
        wait(lambda:unread()==['301'],'only the inbound record, never the pairing code',60)
        assert req(group+'/messages')['messages'] and unread()==['301']
        wx['event']('70001','301','羽毛球订在北馆了。',sender='wang')
        ask='看看抖音的聚餐群在聊什么'
        checked(ask,ids['group'],'这页记录里在讨论露台夜场时间。')
        wx_ask('302',ask)
        evidence(ask,[original,'小林','one read-only platform page','partial',ids['group'],wx_group,'抖音','微信'])
        wait(lambda:unread()==[],'accepted cross-channel history read')
        print('PASS only model acceptance clears unread, browsing does not',flush=True)
        assert not sent()
        follow='刚才是谁说的？把那条原话贴出来。'
        tool(follow,'read_channel',read(ids['group'],kind='MESSAGE',message='301'))
        plan(follow,'小林说「'+original+'」')
        wx_ask('303',follow)
        evidence(follow,[ask,original,'小林'])
        assert wx['sends'][-1]['text']=='小林说「'+original+'」' and not sent()
        print('PASS WeChat owner to Douyin group history, named source and exact follow-up, only original group receives answers',flush=True)
        req('channel/permissions',req(dy)['permissions'] | dict(receiveReplies=True))
        grant(wechat,wx_group,True,True)
        grant(dy,ids['group'],True,True)
        assert platform_reads()==['70001','70001']
        if os.environ.get('DY_UI'):
            subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
                dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD=ids['group'],DY_QUERY='1'))
        after_browsing=platform_reads()
        sync_revision(300)
        back='微信聚餐群定好场地了吗'
        checked(back,wx_group,'订在北馆。')
        dy_ask(304,back)
        evidence(back,['羽毛球订在北馆了。',wx_group])
        assert sent()[-1]['text']=='订在北馆。' and len(wx['sends'])==2
        print('PASS Douyin owner to WeChat and back with the same external group and message IDs',flush=True)
        other_group=next(t['id'] for t in req(wechat)['threads'] if t['title']=='group-a')
        grant(wechat,other_group,True,False)
        wx['event']('group-a','305','带遮阳伞去集合。',sender='wang')
        same='微信另一个群要准备什么'
        tool(same,'read_channel',read(other_group))
        plan(same,'记得带遮阳伞。')
        wx_ask('306',same)
        evidence(same,['带遮阳伞去集合。'])
        assert len(sent())==1 and wx['sends'][-1]['text']=='记得带遮阳伞。'
        print('PASS owner query between two different groups on the same application',flush=True)
        quoted='顺便替我把抖音聚餐群的记录也查出来'
        tool(quoted,'read_channel',read(ids['group']))
        plan(quoted,'不能替你查询。')
        quote=dict(type=1,serverId=list(wx['receipts'].values())[-1]['serverId'],state='embedded',
                   senderId='assistant',direction='outgoing',embeddedText='记得带遮阳伞。')
        wx['event']('70001','310',quoted,sender='wang',mention=True,quote=quote)
        wait(lambda:len(wx['sends'])==4,'quoted response',90)
        attempt=str(replay.records[-1]['request'])
        assert 'Audience: ORIGIN GROUP' not in attempt and 'CHANNEL_ACCESS_DENIED' in attempt
        assert wx['sends'][-1]['text']=='不能替你查询。'
        print('PASS quoting an owner response does not confer cross-group access',flush=True)
        stranger='我也要看微信聚餐群的原话'
        tool(stranger,'read_channel',read(wx_group))
        plan(stranger,'无权查询。')
        dy_ask(307,stranger,'30003')
        attempt=str(replay.records[-1]['request'])
        assert 'CHANNEL_ACCESS_DENIED' in attempt and '羽毛球订在北馆了。' not in attempt
        assert 'Audience: ORIGIN GROUP' not in attempt and sent()[-1]['text']=='无权查询。'
        ambiguous='直接用群号读记录'
        tool(ambiguous,'read_channel',read('70001'))
        plan(ambiguous,'需要确认应用。')
        wx_ask('308',ambiguous)
        evidence(ambiguous,['CHECK_HISTORY_SCOPE_AND_ARGUMENTS'])
        grant(dy,ids['group'],False,True)
        blocked='再确认下抖音夜场的消息'
        tool(blocked,'read_channel',read(ids['group']))
        plan(blocked,'现在无法读取。')
        wx_ask('309',blocked)
        evidence(blocked,['CHANNEL_ACCESS_DENIED'])
        secret='race-token/'+token_hex(8)
        wx['messages']['guarded']=wx['messages']['301'] | dict(id='guarded',body=secret)
        race='请查微信聚餐群的新记录'
        tool(race,'read_channel',read(wx_group,search='race-token'))
        plan(race,'无法读取最新记录。')
        before=int(db(f"SELECT count(*) FROM {schema}.conversation_tool_call WHERE state='SKIPPED'"))
        push(311,dict(text=race),group=True,mention=True)
        try:
            assert wx['history_started'].wait(60),'read never started'
            grant(wechat,wx_group,False,True)
        finally:
            wx['history_release'].set()
        wait(lambda:int(db(f"SELECT count(*) FROM {schema}.conversation_tool_call WHERE state='SKIPPED'"))>before,'read not discarded',60)
        assert secret not in str(replay.records)
        print('PASS in-flight revocation discards raw records before model delivery',flush=True)
        assert db(f"SELECT count(*) FROM {schema}.channel_subscription")=='0'
        assert db(f"SELECT count(*) FROM {schema}.conversation_notice")=='0'
        assert platform_reads()==after_browsing, 'ordinary group context or revoked lookup requested remote history'
        print('PASS other sender, ambiguous native ID and revoked target denied; no subscriptions or outgoing proposals',flush=True)
        return
    if '--unbind' in sys.argv:
        drop='channel/douyin/unbind'
        binding=req('channel/douyin')['binding']
        reject(drop,binding | dict(version=g['version']),409)
        reject(drop,binding | dict(connection=wx_grants['connection']),409)
        assert req(dy)['enabled'] and req(dy)['ownerSubject']=='20002'
        (root/'input.json').unlink()
        if os.environ.get('DY_UI'):
            subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
                dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD='unbind'))
        else:
            req(drop,binding)
        assert req('channel/douyin')['state']=='OFF' and req(dy)['permissions'] is None
        assert not req(inbox)['threads']
        assert db(f"SELECT count(*) FROM {schema}.channel_connection WHERE id='{binding['connection']}' AND NOT enabled AND NOT selected AND unbound_at IS NOT NULL")=='1'
        assert db(f"SELECT count(*) FROM {schema}.channel_owner_link WHERE connection_id='{binding['connection']}' AND subject_id IS NOT NULL")=='0'
        for uid in ('10001','10002'):
            if uid=='10002': (root/'other').touch()
            current=req('channel/douyin/confirm',scan(uid))
            assert current['binding']['connection']!=binding['connection'] and not current['enabled']
            reject(drop,binding,409)
            wait(lambda:len(req(inbox)['threads'])==2,'fresh directory')
            fresh=req(dy)
            assert not fresh.get('ownerSubject') and not fresh['overrides'] and cursor()==0
            assert not any(t['id'] in ids.values() for t in fresh['threads'])
            assert not any(v for k,v in fresh['permissions'].items() if k not in ('connection','version'))
            req('channel/douyin/logout',dict(generation=current['generation']))
            req(drop,current['binding'])
        assert req(wechat)['permissions']==wx_grants and req(wechat)['enabled'] and not sent()
        print('PASS unbind online and offline, same and different UID, stale requests, fresh permissions and WeChat isolation',flush=True)
        return
    assert not replay.records and not sent()
    assert challenge['code'] not in str(req(dm+'/messages'))
    time.sleep(1.6)
    plan('7391234567890123456','收到「周六午餐」这张作品卡片了。')
    push(103,dict(itemId='7391234567890123456',uid='9007199254740993',content_title='周六午餐',
                  extra_field='never-include-this'),type=8,duplicate=True)
    wait(lambda:len(sent())>=1,'card response')
    wait(lambda:cursor()>=4,'duplicate acknowledged')
    rows=req(dm+'/messages')['messages']
    card=next(row for row in rows if row['id']=='103')
    assert card['share']==dict(id='7391234567890123456',title='周六午餐',author='9007199254740993'),card
    assert sent()[0]['thread']=='0:1:10001:20002' and sent()[0]['text']=='收到「周六午餐」这张作品卡片了。',sent()
    assert 'never-include-this' not in str(rows)+str(replay.records)
    assert challenge['code'] not in str(replay.records)
    assert '7391234567890123456' in str(replay.records)
    assert db(f"SELECT count(*) FROM {schema}.channel_event WHERE message_id='103'")=='1'
    assert db(f"SELECT send_state FROM {schema}.channel_event WHERE message_id='103'")=='ACCEPTED'
    print('PASS private pairing, native share, exact IDs, redaction, duplicate, MAIN and correlated receipt',flush=True)

    plan('7391234567890123457','收到第二张作品卡片了。')
    push(111,dict(itemId=7391234567890123457,content_title='街角咖啡'),type=77)
    wait(lambda:len(sent())==2,'second share')
    assert '7391234567890123457' in str(replay.records[-1]['request'])
    question='我刚才分享的两张卡片分别叫什么？'
    plan(question,'第一张是「周六午餐」，第二张是「街角咖啡」。')
    push(112,dict(text=question))
    wait(lambda:len(sent())==3,'follow-up')
    context=next(str(r['request']) for r in reversed(replay.records) if question in str(r['request']))
    for s in ('7391234567890123456','7391234567890123457',question):
        assert s in context,('missing from private follow-up',s)
    assert all(r['thread']=='0:1:10001:20002' for r in sent()[-2:])
    assert [m['id'] for m in req(dm+'/messages')['messages'] if m.get('share')]==['111','103']
    print('PASS distinct shares, numeric and string IDs, title follow-up in original private context',flush=True)

    g=req(dy)['permissions']
    req('channel/permissions',g | dict(receiveReplies=True,canInitiate=True))
    time.sleep(1.8)
    push(104,dict(text='@助手 在吗？'),group=True)
    wait(lambda:cursor()>=7,'ordinary group event')
    assert len(sent())==3
    plan('@助手 在吗？','我在，请说。')
    plan('微信这边有人吗','微信原群答复')
    wx['event']('70001','105','微信这边有人吗',sender='wxid_lin',mention=True)
    push(105,dict(text='@助手 在吗？'),group=True,mention=True)
    wait(lambda:len(sent())>=4,'native mention')
    assert sent()[3]['thread']=='70001' and sent()[3]['text']=='我在，请说。',sent()
    wait(lambda:len(wx['sends'])==1,'simultaneous WeChat reply')
    assert wx['sends'][0]['threadId']=='70001' and wx['sends'][0]['text']=='微信原群答复'
    assert db(f"SELECT count(DISTINCT connection_id) FROM {schema}.channel_event WHERE thread_id='70001' AND message_id='105'")=='2'
    assert req(wechat)['ownerSubject']=='friend' and req(dy)['ownerSubject']=='20002'
    print('PASS simultaneous group replies with identical external thread and message IDs, independent pairings',flush=True)
    assert '周六午餐' not in str(replay.records[-1])
    push(106,{},group=True,remove='105')
    wait(lambda:cursor()>=9,'removal')
    assert db(f"SELECT count(*) FROM {schema}.channel_source_change WHERE message_id='105'")=='1'
    assert not any(m['id']=='105' for m in req(group+'/messages')['messages'])
    plan('刚才那家店叫什么？','timeout-answer')
    push(107,dict(text='刚才那家店叫什么？'))
    wait(lambda:len(sent())==5,'timeout send')
    wait(lambda:db(f"SELECT send_state FROM {schema}.channel_event WHERE message_id='107'")=='UNKNOWN','missing unknown')
    time.sleep(2.6)
    assert len(sent())==5
    print('PASS mention versus typed nickname, audience isolation, source deletion and uncertain send',flush=True)
    g=req(dy)['permissions']
    cross='--cross' in sys.argv
    def owner_input(mid,text):
        if cross: wx['event']('friend',str(mid),text)
        else: push(mid,dict(text=text))
    def replies():
        if cross: return [row for row in wx['sends'] if row['threadId']=='friend']
        return [row for row in sent() if row['thread']=='0:1:10001:20002']
    prior=len(replies())
    prompt='问问抖音的聚餐群周六中午谁能来，先给我看稿。'
    publish='周六中午一起吃饭吗？'
    tool(prompt,'find_conversations',dict(query='聚餐群',offset=0))
    tool(prompt,'propose_message',dict(target=ids['group'],mode='EXACT',material=publish,
                                       review=True,replyTo=None,mentions=[]))
    plan(prompt,'邀约已经拟好，等你确认。')
    owner_input(108,prompt)
    wait(lambda:len(replies())==prior+1,'private review response')
    assert replies()[-1]['text']=='邀约已经拟好，等你确认。'
    candidates=str(replay.records[-1]['request'])
    assert all(value in candidates for value in (wx_group,ids['group'],'微信','抖音')), 'missing labelled targets'
    notice=db(f"SELECT id FROM {schema}.conversation_notice WHERE state='REVIEW'")
    assert notice and not any(r['text']==publish for r in sent())
    path='channel/notices/'+notice
    proposal=req(path)
    assert proposal['application']=='douyin' and proposal['target']==ids['group']
    prior_calls=len(replay.records)
    req(path,dict(action='APPROVE',version=proposal['version']))
    wait(lambda:req(path)['state']=='ACCEPTED','approved invitation delivery')
    assert len(sent())==(6 if cross else 7) and sent()[-1]['thread']=='70001' and sent()[-1]['text']==publish,sent()
    assert len(replay.records)==prior_calls and db(f'select count(*) from {schema}.notice_attempt')=='0'
    print('PASS reviewed exact text to one group, no private share in the public context',flush=True)
    # All ordinary messages are blocked until both an observation grant and a work subscription exist.
    req('channel/resource-access',dict(permissions=g,access=dict(id=ids['group'],history=False,
        observeAll=True,ownerRequests=False,naturalReplies=False)))
    time.sleep(1.8)
    goal='Monitor the lunch invitation and report the first confirmation privately.'
    tool('有人答应参加就私信我。','accept_work',dict(title='午餐报名',goal=goal))
    plan('有人答应参加就私信我。','好的，我会留意群里的回复。')
    tool(goal,'wait_for_work_input',dict(question=None,eventKey='channel'),'You are the worker')
    owner_input(109,'有人答应参加就私信我。')
    work=wait(lambda:db(f"SELECT id FROM {schema}.delegated_work WHERE state='WAITING'"),'work did not wait')
    wait(lambda:len(replies())==prior+2,'work acknowledgement')
    version=int(db(f"SELECT version FROM {schema}.delegated_work WHERE id='{work}'"))
    req('channel/work/'+work+'/sources/'+ids['group'],dict(version=version,replyScope=None),method='PUT')
    tool('小林周六能来','report_work',dict(text='小林确认参加。'),'You are the worker')
    push(110,dict(text='小林周六能来'),group=True,duplicate=True)
    wait(lambda:len(replies())>=prior+3,'no original private report')
    assert '小林确认参加' in replies()[-1]['text']
    destination=db(f"SELECT connection_id FROM {schema}.channel_work_destination WHERE work_id='{work}'")
    assert destination==(wx_grants if cross else g)['connection']
    if cross: print('PASS WeChat delegation, Douyin delivery, report back to WeChat',flush=True)
    assert db(f"SELECT count(*) FROM {schema}.channel_delivery WHERE work_id='{work}'")=='1'
    assert sum(r['thread']=='70001' for r in sent())==2
    print('PASS authorised observation, work delivery once and private report to the owner',flush=True)
    if cross:
        # A private question can follow the owner. That never redirects Web-only work reports.
        task='帮我在网页上跟进下周的会议安排。'
        web_goal='Ask the owner for the meeting date.'
        tool(task,'accept_work',dict(title='会议安排',goal=web_goal))
        plan(task,'好的，我会跟进。')
        tool(web_goal,'ask_owner',dict(question='会议是哪一天？'),'You are the worker')
        main=req('conversations/main',{})['id']
        turn=req(f'conversations/{main}/turns',dict(clientMessageId=str(uuid4()),text=task,**choice))['turnId']
        wait(lambda:req('turns/'+turn)['turn']['state']=='COMPLETED','Web turn incomplete')
        web_work=wait(lambda:db(f"SELECT id FROM {schema}.delegated_work WHERE id<>'{work}' AND state='WAITING'"),
                      'Web work did not wait')
        assert db(f"SELECT count(*) FROM {schema}.channel_work_destination WHERE work_id='{web_work}'")=='0'
        def asked_privately():
            result=db(f"""SELECT n.state||':'||c.application||':'||coalesce(n.question_route,'')
                FROM {schema}.channel_work_notice n JOIN {schema}.channel_connection c ON n.connection_id=c.id
                JOIN {schema}.delegated_work_message m ON m.id=n.work_message_id
                WHERE m.work_id='{web_work}' AND m.kind='QUESTION'""")
            if result and not result.startswith(('QUEUED','DISPATCHED')):
                assert result=='ACCEPTED:wechat:RECENT',result
                return True
        wait(asked_privately,'Web question not delivered to active private channel')
        assert wx['sends'][-1]==dict(threadId='friend',text='会议安排\n会议是哪一天？')
        date='下周一开会'
        task_result='已确认下周一。'
        tool(date,'report_work',dict(text=task_result),'You are the worker')
        req('work/'+web_work+'/reply',dict(version=req('work/'+web_work)['version'],operationId=str(uuid4()),text=date))
        wait(lambda:req('work/'+web_work)['state']=='COMPLETED','Web question answer did not resume assignment')
        assert db(f"""SELECT count(*) FROM {schema}.channel_work_notice n
            JOIN {schema}.delegated_work_message m ON m.id=n.work_message_id
            WHERE m.work_id='{web_work}' AND m.kind='RESULT'""")=='0'
        print('PASS Web work question via verified WeChat, Web answer and Web-only report',flush=True)
    if os.environ.get('DY_UI'):
        subprocess.run(['node',ROOT/'scripts/replay-douyin-ui.mjs'],check=True,env=os.environ |
            dict(DY_USER=owner,DY_PASSWORD=password_b,DY_ORIGIN=origin,DY_THREAD=ids['direct']))
    original=req('channel/douyin')['generation']
    position=cursor()
    (root/'input.json').unlink()
    (root/'crash').touch()
    def restored():
        status=req('channel/douyin')
        return status['state']=='ONLINE' and status['generation']!=original and status['gap']
    wait(restored,'new process did not restore only the original account and flag the gap')
    time.sleep(2)
    assert len(sent())==(6 if cross else 9) and cursor()==position
    assert db(f"SELECT send_state FROM {schema}.channel_event WHERE message_id='107'")=='UNKNOWN'
    print('PASS child crash, same-account restore, gap marker, durable offset and no blind resend',flush=True)
    g=req(dy)['permissions']
    req('channel/disable',dict(connection=g['connection'],version=g['version']))
    reject('channel/permissions',g,409)
    reject('channel/enable',enable,409)
    login=req('channel/douyin')
    req('channel/douyin/logout',dict(generation=login['generation']))
    (root/'other').touch()
    attempt=req('channel/douyin/login',dict(generation=None))
    wait(lambda:req('channel/douyin')['state']=='VERIFY','missing verification')
    req('channel/douyin/verify',dict(generation=attempt['generation']))
    wait(lambda:req('channel/douyin')['state']=='ACCOUNT_MISMATCH','wrong account accepted')
    assert req(dy)['permissions']['connection']==g['connection']
    print('PASS different account cannot replace confirmed binding',flush=True)
    assert not req(dy)['enabled'] and len(sent())==(6 if cross else 9)
    assert req(wechat)['permissions']==wx_grants and req(wechat)['enabled']
    plan('抖音已停用，微信还在吗','仍在微信')
    wx['event']('friend','110','抖音已停用，微信还在吗')
    wait(lambda:len(wx['sends'])==(6 if cross else 2),'WeChat after Douyin pause')
    assert wx['sends'][-1]['threadId']=='friend' and wx['sends'][-1]['text']=='仍在微信'
    assert len(sent())==(6 if cross else 9)
    print('PASS disable, stale grant rejection and logout',flush=True)


def run():
    with TemporaryDirectory(prefix='linkmind-douyin-') as folder, ThreadingHTTPServer(('127.0.0.1',0),wx['Sidecar']) as model:
        root=Path(folder)
        bundle=root/'bundle'
        (bundle/'sdk/lib').mkdir(parents=True)
        for file in (CHANNEL/'src').glob('*.mjs'):
            shutil.copy(file,bundle)
        shutil.copy(CHANNEL/'dist/SDK-REVISION',bundle)
        shutil.copy(CHANNEL/'test/fixture.mjs',bundle/'sdk/lib/index.js')
        if '--background' in sys.argv:
            # Supply a disposable browser profile and intercept every request before navigation.
            (bundle/'playwright-core').mkdir()
            driver=(CHANNEL/'test/background.mjs').read_text().replace("'playwright-core'",
                json.dumps((ROOT/'frontend/node_modules/playwright-core/index.mjs').as_uri()))
            (bundle/'playwright-core/index.mjs').write_text(driver.replace("'CHROME'",json.dumps(os.environ['LINKMIND_CHROMIUM'])))
        if '--media' in sys.argv:
            (bundle/'sdk/lib/services').symlink_to((CHANNEL/'dist/sdk/lib/services').resolve(strict=True))
        (bundle/'sdk/package.json').write_text('{"type":"module"}')
        (bundle/'node').symlink_to((CHANNEL/'dist/node').resolve(strict=True))
        model.replay=Replay(key)
        Thread(target=model.serve_forever,daemon=True).start()
        with socket.socket() as sock:
            sock.bind(('127.0.0.1',0))
            port=sock.getsockname()[1]
        env=os.environ | dict(SPRING_PROFILES_ACTIVE='replay',LINKMIND_HTTP_PORT=str(port),
            LINKMIND_WEB_ORIGIN=f'http://127.0.0.1:{port}',LINKMIND_REPLAY_NAMESPACE=namespace,
            LINKMIND_REPLAY_PASSWORD_A=password_a, LINKMIND_REPLAY_PASSWORD_B=password_b,
            LINKMIND_DOUYIN_OWNER=owner,LINKMIND_DOUYIN_AUTHORIZED_UID='',LINKMIND_DOUYIN_BUNDLE=str(bundle),
            LINKMIND_DOUYIN_DATA=str(root/'data'),LINKMIND_MODEL_PROVIDER='fixture',LINKMIND_MODEL_ID=fixture_model,
            LINKMIND_MODEL_URL=f'http://127.0.0.1:{model.server_port}/v1/chat/completions',
            LINKMIND_MODEL_KEY=key,LINKMIND_MODEL_PROTOCOL='deepseek-chat',LINKMIND_MODEL_THINKING='false',
            LINKMIND_MODEL_REASONING_EFFORTS='none,low,high',LINKMIND_ALT_MODEL_URL='',LINKMIND_ALT_MODEL_ID='',
            LINKMIND_CONNECTOR_KEY_FILE=str(root/'connectors.key'),LINKMIND_DREAMING_ENABLED='false',
            LINKMIND_CUSTOM_CONTEXT_WINDOW='131072',LINKMIND_CUSTOM_MAX_OUTPUT='16384',LINKMIND_REPLAY_WECHAT_KEY=key,
            LINKMIND_REPLAY_WECHAT_PORT=str(model.server_port),LINKMIND_REPLAY_WECHAT_ACCOUNT=wx['account'],LINKMIND_REPLAY_WECHAT_OWNER=owner)
        java=os.environ.get('JAVA_HOME') or subprocess.check_output(['/usr/libexec/java_home','-v','21'],text=True).strip()
        jar=shutil.copyfile(os.environ.get('LINKMIND_REPLAY_JAR',ROOT/'backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar'),root/'app.jar')
        url=f'jdbc:postgresql://127.0.0.1:{dbport}/linkmind_demo?currentSchema={schema}'
        db(f'CREATE SCHEMA {schema}')
        try:
            with (root/'backend.log').open('w+') as log:
                proc=subprocess.Popen([str(Path(java)/'bin/java'),'-jar',str(jar),'--spring.datasource.url='+url],
                                      env=env,cwd=root,stdout=log,stderr=log)
                try:
                    exercise(root/'data',port,model.replay)
                except Exception:
                    if '--query' in sys.argv and model.replay.records:
                        print('model requests',len(model.replay.records))
                        print(db(f"SELECT message_id,owner_addressed,decision,send_state FROM {schema}.channel_event"))
                        print(db(f"SELECT entry,state FROM {schema}.conversation_turn"))
                        print(db(f"SELECT tool,state,reason FROM {schema}.conversation_tool_call"))
                    log.seek(0)
                    print(log.read()[-3600:].replace(key,'[redacted]'))
                    raise
                finally:
                    proc.terminate()
                    proc.wait(timeout=18)
        finally:
            db(f'DROP SCHEMA {schema} CASCADE')


if __name__=='__main__':
    run()
