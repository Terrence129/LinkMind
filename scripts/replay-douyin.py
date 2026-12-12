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


def wait(read, desc):
    until = time.monotonic()+35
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
        with browser.open(Request(origin+'/api/'+path,data,headers,method=method),timeout=20) as r:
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
        replay.rules['douyin-replay'].append({'include':[needle], 'actions':[
            {'text':answer},{'finish':'stop'},{'usage':{'prompt_tokens':15,'completion_tokens':4}},{'done':True}]})

    def tool(needle, name, arguments, *extra):
        call={'index':0,'id':name,'type':'function','function':{'name':name,'arguments':json.dumps(arguments)}}
        event={'choices':[{'index':0,'delta':{'tool_calls':[call]},'finish_reason':'tool_calls'}]}
        replay.rules['douyin-replay'].append({'include':[needle,*extra],'actions':[{'event':event},{'done':True}]})

    wait(lambda:req('health'),'backend health')
    req('session',dict(username=owner[:-1]+'a',password=password_a))
    assert req('channel/douyin')['state']=='UNCONFIGURED'
    reject('channel/douyin/login',{'generation':None},403)
    req('session',dict(username=owner,password=password_b))
    inbox='channel/inbox?app=douyin'
    assert {a['id'] for a in req(inbox)['apps']} >= {'wechat','douyin'}
    wechat='channel?app=wechat'
    dy='channel?app=douyin'
    wait(lambda:req(wechat)['directoryStatus']=='READY','WeChat directory')
    choice=dict(provider='fixture',model='douyin-replay')
    req('wechat/enable',choice)
    wechat_state=req(wechat)
    wx_dm=next(t['id'] for t in wechat_state['threads'] if t['kind']=='direct')
    wx_group=next(t['id'] for t in wechat_state['threads'] if t['title']=='聚餐群')
    wx_link=req('channel/threads/'+wx_dm+'/owner-link',{})
    wx['event']('friend','102',wx_link['code'])
    wait(lambda:req(wechat).get('ownerSubject')=='friend','WeChat pairing')
    wx_grants=req(wechat)['permissions']
    qr=req('channel/douyin/login',dict(generation=None))
    assert qr['state']=='SCAN' and qr['qr']
    reject('channel/douyin/cancel',dict(generation=str(uuid4())),409)
    assert req('channel/douyin/cancel',dict(generation=qr['generation']))['state']=='OFF'
    req('channel/douyin/login',dict(generation=None))
    wait(lambda:req('channel/douyin')['state']=='ONLINE','login')
    wait(lambda:len(req(inbox)['threads'])==2,'directory')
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
    reject('channel/permissions',g | dict(mediaRead=True),400)
    ids={t['kind']:t['id'] for t in status['threads']}
    dm='channel/threads/'+ids['direct']
    group='channel/threads/'+ids['group']
    reject('channel/threads/batch',dict(connection=g['connection'],version=g['version'],threads=[ids['group']],history=True),409)
    reject('channel/resource-access',dict(permissions=g,access=dict(id=ids['group'],history=False,
        observeAll=False,ownerRequests=True,naturalReplies=False)),400)
    assert req(dm+'/messages')['partial'] and not sent() and not replay.records
    print('PASS session ownership, QR fencing, disabled grants, directory and read-only browsing',flush=True)

    enable=dict(provider='fixture',model='douyin-replay',application='douyin',connection=g['connection'],version=g['version'])
    reject('channel/enable',enable | dict(application='wechat'),409)
    reject('channel/enable',enable | dict(connection=str(uuid4())),409)
    req('channel/enable',enable)
    time.sleep(1.8)
    challenge=req(dm+'/owner-link',{})
    push(101,dict(text=challenge['code']),group=True)
    wait(lambda:cursor()>=1,'ignored group code')
    assert not req(dy).get('ownerSubject')
    push(102,dict(text=challenge['code']))
    wait(lambda:req(dy).get('ownerSubject')=='20002','pairing')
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
    plan('approvedMaterial',publish)
    req(path,dict(action='APPROVE',version=proposal['version']))
    wait(lambda:req(path)['state']=='ACCEPTED','approved invitation delivery')
    assert len(sent())==(6 if cross else 7) and sent()[-1]['thread']=='70001' and sent()[-1]['text']==publish,sent()
    assert '7391234567890123456' not in str(replay.records[-1])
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
        # With two paired accounts and no channel origin, Web work must stay in Web.
        task='帮我在网页上跟进下周的会议安排。'
        web_goal='Ask the owner for the meeting date.'
        tool(task,'accept_work',dict(title='会议安排',goal=web_goal))
        plan(task,'好的，我会跟进。')
        tool(web_goal,'wait_for_work_input',dict(question='会议是哪一天？',eventKey=None),'You are the worker')
        main=req('conversations/main',{})['id']
        turn=req(f'conversations/{main}/turns',dict(clientMessageId=str(uuid4()),text=task,**choice))['turnId']
        wait(lambda:req('turns/'+turn)['turn']['state']=='COMPLETED','Web turn incomplete')
        web_work=wait(lambda:db(f"SELECT id FROM {schema}.delegated_work WHERE id<>'{work}' AND state='WAITING'"),
                      'Web work did not wait')
        assert db(f"SELECT count(*) FROM {schema}.channel_work_destination WHERE work_id='{web_work}'")=='0'
        print('PASS ambiguous Web work stays in Web with two paired applications',flush=True)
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
    assert not req(dy)['enabled'] and len(sent())==(6 if cross else 9)
    assert req(wechat)['permissions']==wx_grants and req(wechat)['enabled']
    plan('抖音已停用，微信还在吗','仍在微信')
    wx['event']('friend','110','抖音已停用，微信还在吗')
    wait(lambda:len(wx['sends'])==(5 if cross else 2),'WeChat after Douyin pause')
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
            LINKMIND_DOUYIN_OWNER=owner,LINKMIND_DOUYIN_AUTHORIZED_UID='10001',LINKMIND_DOUYIN_BUNDLE=str(bundle),
            LINKMIND_DOUYIN_DATA=str(root/'data'),LINKMIND_MODEL_PROVIDER='fixture',LINKMIND_MODEL_ID='douyin-replay',
            LINKMIND_MODEL_URL=f'http://127.0.0.1:{model.server_port}/v1/chat/completions',
            LINKMIND_MODEL_KEY=key,LINKMIND_MODEL_PROTOCOL='deepseek-chat',LINKMIND_MODEL_THINKING='false',
            LINKMIND_MODEL_REASONING_EFFORTS='none,low,high',LINKMIND_ALT_MODEL_URL='',LINKMIND_ALT_MODEL_ID='',
            LINKMIND_CONNECTOR_KEY_FILE=str(root/'connectors.key'),LINKMIND_DREAMING_ENABLED='false',
            LINKMIND_CUSTOM_CONTEXT_WINDOW='131072',LINKMIND_CUSTOM_MAX_OUTPUT='16384',AGENTWECHAT_CLI_KEY=key,
            LINKMIND_WECHAT_PORT=str(model.server_port),LINKMIND_WECHAT_ACCOUNT=wx['account'],LINKMIND_WECHAT_OWNER=owner)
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
