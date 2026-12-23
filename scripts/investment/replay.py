"""Run normal LinkMind endpoints against disposable, synthetic data on loopback only."""
import argparse
import base64
import json
import os
import secrets
import signal
import socket
import subprocess
import sys
import time
import uuid
from contextlib import ExitStack
from decimal import Decimal, localcontext
from http.cookiejar import CookieJar
from http.server import ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
from urllib.error import URLError
from urllib.request import build_opener, ProxyHandler, HTTPCookieProcessor, Request

from scenarios import CASES, SAMPLES, model_script

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT/'scripts'), str(ROOT/'scripts/replay-finance')]
from conversation_model_fixture import Handler, Replay
from database import cluster, TARGET

WEB = ROOT/'frontend'
JAR = TARGET/'linkmind-backend-0.0.1-SNAPSHOT.jar'
MODEL = dict(provider='fixture', model='synthetic-investment')


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def serve(steps, origin, backend, model, password, alive, home):
    folder = ROOT/'target/investment-samples'
    (home/'web-url').write_text(origin+'\n')
    print(f'Web {origin}   /api → http://127.0.0.1:{backend}   synthetic model {model}')
    print('断线后可在同一浏览器重开此地址。结束这个临时实例可新建空文件', home/'STOP')
    print('仅限合成数据。临时登录 replay-a', password)
    for index, step in enumerate(steps, 1):
        print(index, step.prompt)
        for name in step.files:
            kind, data = SAMPLES[name]
            folder.mkdir(parents=True, exist_ok=True)
            sample = folder/(name+'.json')
            content = json.dumps(data, ensure_ascii=False, indent=2)+'\n'
            if not sample.exists():
                with sample.open('x') as out:
                    out.write(content)
            elif sample.is_symlink() or sample.read_text() != content:
                raise RuntimeError(f'Unexpected sample at {sample}')
            print('   ', kind, sample)
    print('每次仅发一条。等待结果完成再进入下一轮。Ctrl+C 退出，最多运行 45 分钟。', flush=True)
    deadline = time.monotonic()+45*60
    while time.monotonic() < deadline and not (home/'STOP').exists():
        alive()
        time.sleep(1)


def session(origin, alive):
    client = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()))

    def request(path, body=None):
        alive()
        headers = {'Origin': origin, 'Content-Type': 'application/json', 'X-LinkMind-Owner': 'replay-a'}
        data = None if body is None else json.dumps(body).encode()
        with client.open(Request(origin+path, data, headers), timeout=40) as response:
            return json.load(response) if path != '/' else response.read()
    return request


def attach(request, chat, name):
    # API smoke uses only generated objects, never a local file or a browser session.
    kind, data = SAMPLES[name]
    if kind == 'filing':
        data = dict(format='json', contentBase64=base64.b64encode(json.dumps(data).encode()).decode())
    path = chat+'/private-inputs'
    upload = request(path, dict(operationId=str(uuid.uuid4()), kind=kind, data=data,
                                retention='saved', purposes=['display', 'calculate']))
    ref = upload['privateInputRef']
    confirmed = request(path+'/'+ref+'/confirm', dict(operationId=str(uuid.uuid4()), expectedRev=upload['inputRev']))
    assert confirmed['state'] == 'confirmed'
    return ref


def run_step(request, chat, step):
    refs = [attach(request, chat, name) for name in step.files]
    sent = request(chat+'/turns', dict(MODEL, clientMessageId=str(uuid.uuid4()),
                                      text=step.prompt, privateInputRefs=refs))
    path = '/api/turns/'+sent['turnId']
    deadline = time.monotonic()+55
    while True:
        view = request(path)
        state = view['turn']['state']
        if state not in ('QUEUED', 'RUNNING') or time.monotonic() >= deadline:
            break
        time.sleep(.2)
    tools = [(tool['tool'], tool['state'], tool.get('reason')) for tool in view.get('tools', [])]
    print('Turn', state, view['turn'].get('reason'), tools, flush=True)
    assert state == 'COMPLETED'
    if step.reply:
        assert not tools and not view.get('results')
        return None
    assert tools == [(step.tool, 'SUCCEEDED', None)]
    [link] = view['results']
    result = path+'/results/'+link['resultId']
    projection = request(result+'?revision='+str(link['rev']))
    assert projection['link']['resultId'] == link['resultId']
    print('Result', link['rev'], list(projection['datasets']), flush=True)
    return projection


def check_breakdown(request, view, flows, rate, growth):
    """Independently check each selected cell against the actual revision, including shifted parameters."""
    link = view['link']
    path = '/api/turns/'+link['turnId']+'/results/'+link['resultId']+'/evidence/'
    grid = view['datasets']['sensitivity']
    with localcontext() as ctx:
        ctx.prec = 56
        for index, row in enumerate(grid['rows']):
            r = (Decimal(rate)+index-1)/100
            for j, column in enumerate(grid['columns'][1:]):
                g = (Decimal(growth)+j-1)/100
                item = row['evidence'][column['id']]
                detail = request(path+item+'?revision='+str(link['rev']))
                assert detail['id'] == item
                entries = detail['breakdown']['rows']
                assert len(entries) == len(flows)+5
                assert f'折现率 {r:.2%}' in entries[0]['text'] and f'永续增长率 {g:.2%}' in entries[0]['text']
                for t, cash in enumerate(flows, 1):
                    entry = entries[t]
                    assert f'{2025+t}-12-31 · 助手假设' in entry['label']
                    assert f'现金流 {cash:.2f}\n' in entry['text']
                    assert entry['text'].endswith(f'现值 {cash/(1+r)**t:.2f}')
                terminal = flows[-1]*(1+g)/(r-g)
                assert entries[-2]['text'] == f'{terminal:.2f} · 折至估值日 {terminal/(1+r)**len(flows):.2f}'
                total = terminal
                for cash in reversed(flows):
                    total = (total+cash)/(1+r)
                assert entries[-1]['text'].startswith(f'{total:.2f} · ')
                assert row['cells'][column['id']] == f'{total:.2f}'
    print('PASS 9 breakdowns', len(flows), 'years at', rate, growth, 'revision', link['rev'], flush=True)


def exercise_controls(request, view):
    link = view['link']
    path = '/api/turns/'+link['turnId']+'/results/'+link['resultId']
    body = dict(expectedRev=link['rev'], baseRef=view['baseRef'], privacyEpoch=link['privacyEpoch'],
                inputs={'wacc': '0.1200'})
    preview = request(path+'/preview', dict(body, requestSeq=1))
    assert '833.33 CNY' in preview['projection']['summaryMarkdown']
    assert '1000.00 CNY' in request(path+'?revision=1')['summaryMarkdown']
    applied = request(path+'/commands', dict(body, commandId=str(uuid.uuid4()), kind='apply'))
    assert applied['state'] == 'succeeded' and applied['rev'] == 2
    changed = request(path+'?revision=2')
    assert '833.33 CNY' in changed['summaryMarkdown']
    check_breakdown(request, changed, [100]*5, 12, 0)
    end = dict(commandId=str(uuid.uuid4()), expectedRev=2, baseRef=changed['baseRef'],
               privacyEpoch=changed['link']['privacyEpoch'], kind='end', inputs={})
    ended = request(path+'/commands', end)
    restored = request(path+'?revision=3')
    assert ended['state'] == 'succeeded' and '1000.00 CNY' in restored['summaryMarkdown']
    check_breakdown(request, restored, [100]*5, 10, 0)


def smoke(cases, origin, password, alive):
    request = session(origin, alive)
    identity = request('/api/session', dict(username='replay-a', password=password))
    assert identity['role'] == 'REPLAY'
    assert request('/api/connectors/financial-sources') == []
    for name in cases:
        print('Testing', name, flush=True)
        chat = '/api/conversations/'+request('/api/conversations', {})['id']
        views = [run_step(request, chat, step) for step in CASES[name]]
        history = request(chat+'/messages')
        assert len(history['results']) == sum(v is not None for v in views)
        if name == 'markdown':
            for step in CASES[name]:
                assert any(m.get('text') == ''.join(step.reply) for m in history['messages'])
        if name == 'annual':
            for view, gap in zip(views, ('600000', '630000')):
                rows = view['datasets']['gaps']['rows']
                assert [r['cells'].get('gap') for r in rows] == ['-40000', '200000', None, gap, '-80000']
                assert rows[2]['missing']['gap'] and '未核实的输入' in view['sourceLabels']
                assert view['plan']['nodes'][0]['mark'] == 'bar' and 'statements' in view['datasets']
        if name == 'dcf':
            for view in views:
                grid = view['datasets']['sensitivity']
                cell = grid['currentCell']
                row = next(r for r in grid['rows'] if r['id'] == cell['row'])
                assert row['cells'][cell['column']] == '1000.00'
                assert {'wacc', 'growth', 'apply'} <= {control['id'] for control in view['controls']}
            check_breakdown(request, views[0], [100]*2, 10, 0)
            check_breakdown(request, views[-1], [100]*5, 10, 0)
            exercise_controls(request, views[-1])
        if name == 'valuation':
            for view, per_share in zip(views, ('5.26', '11.35', '20.60')):
                assert per_share+' CNY/股' in view['summaryMarkdown']
                assert len(view['datasets']['sensitivity']['rows']) == 3
            check_breakdown(request, views[1], [n*1_000_000 for n in (70, 80, 90, 100, 110)], 10, 2)
        if name == 'chart':
            assert len(views[0]['datasets']['weights']['rows']) == 4
            assert {'chart', 'compare'} <= {node['kind'] for node in views[0]['plan']['nodes']}
        if name == 'portfolio':
            assert [v['link']['rev'] for v in views] == [1, 2, 3, 4]
            assert len({v['link']['resultId'] for v in views}) == 1
            assert all(v['hidden'] for v in views)
            for v, ratios in zip(views, [('47.37%',), ('4.74%', '49.75%'), ('47.37%',), ('1.48%', '48.14%')]):
                assert all(ratio in v['summaryMarkdown'] for ratio in ratios)
            assert len({v['baseRef'] for v in views[:3]}) == 1 and views[-1]['baseRef'] != views[0]['baseRef']
        if name == 'filing':
            assert '40000.00 CNY' in views[0]['summaryMarkdown']
            assert '30000.00 CNY' in views[1]['summaryMarkdown']
        if name == 'evidence':
            assert len(views[0]['datasets']['sources']['rows']) == 2
        if name == 'research':
            assert views[0]['plan'] and views[0]['datasets']['claims']['rows']
            assert views[0]['research']['researchId'] == views[1]['research']['researchId']
        print('PASS', name, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--smoke', action='store_true')
    mode.add_argument('--serve', action='store_true')
    mode.add_argument('--ui-smoke', action='store_true')
    parser.add_argument('--case', choices=CASES, nargs='+')
    options = parser.parse_args()
    if options.ui_smoke and options.case:
        parser.error('--ui-smoke uses a fixed set of no-file browser steps')
    cases = options.case or (list(CASES) if options.smoke else ['dcf'])
    steps = [step for name in cases for step in CASES[name]]
    if options.ui_smoke:
        steps = [CASES['dcf'][1], *CASES['research'], CASES['valuation'][1], *CASES['annual'], *CASES['markdown']]
    if not JAR.is_file() or not (WEB/'dist/index.html').is_file() or any(WEB.glob('.env*')):
        raise SystemExit('Build both projects in a clean checkout without Vite environment files.')
    if not __debug__:
        raise SystemExit('Assertions must be enabled.')
    java = (Path(os.environ['JAVA_HOME'])/'bin/java') if os.getenv('JAVA_HOME') else 'java'
    with cluster() as db, TemporaryDirectory(prefix='investment-', dir=TARGET) as tmp, ExitStack() as cleanup:
        home = Path(tmp)
        env = dict(HOME=tmp, PATH=os.environ['PATH'], TMPDIR=tmp, LANG='en_US.UTF-8')
        key = secrets.token_hex(24)
        password = secrets.token_urlsafe(15)
        server = cleanup.enter_context(ThreadingHTTPServer(('127.0.0.1', 0), Handler))
        server.replay = Replay(key, model_script(steps))
        Thread(target=server.serve_forever, daemon=True).start()
        cleanup.callback(server.shutdown)
        model = 'http://127.0.0.1:'+str(server.server_port)+'/v1/chat/completions'
        with socket.socket() as first, socket.socket() as second:
            first.bind(('127.0.0.1', 0))
            second.bind(('127.0.0.1', 0))
            backend, front = str(first.getsockname()[1]), str(second.getsockname()[1])
        origin = 'http://127.0.0.1:'+front
        processes = []

        def start(name, argv, settings, cwd=home):
            log = cleanup.enter_context((home/(name+'.log')).open('w'))
            proc = subprocess.Popen(argv, env=dict(env, **settings), stdout=log, stderr=log, cwd=cwd)
            cleanup.callback(stop, proc)
            processes.append(proc)

        def alive():
            for proc in processes:
                if proc.poll() is not None:
                    raise RuntimeError('An isolated process stopped: '+str(proc.args[0]))

        start('app', [java, '-Duser.home='+tmp, '-Djava.io.tmpdir='+tmp, '-jar', JAR], dict(
            SPRING_PROFILES_ACTIVE='replay', SERVER_ADDRESS='127.0.0.1', LINKMIND_HTTP_PORT=backend,
            LINKMIND_WEB_ORIGIN=origin, LINKMIND_DB_PORT=db['LINKMIND_DB_PORT'],
            LINKMIND_DB_USER=db['LINKMIND_DB_USER'], LINKMIND_DB_PASSWORD=db['LINKMIND_DB_PASSWORD'],
            LINKMIND_REPLAY_PASSWORD_A=password, LINKMIND_REPLAY_PASSWORD_B=secrets.token_urlsafe(15),
            LINKMIND_DREAMING_ENABLED='false', LINKMIND_FINANCE_OFFERS='[]',
            LINKMIND_MODEL_PROVIDER=MODEL['provider'], LINKMIND_MODEL_PROTOCOL='deepseek-chat',
            LINKMIND_MODEL_ID=MODEL['model'], LINKMIND_MODEL_URL=model, LINKMIND_MODEL_KEY=key,
            LINKMIND_CUSTOM_CONTEXT_WINDOW='131072', LINKMIND_CUSTOM_MAX_OUTPUT='16384'))
        start('web', ['node', 'node_modules/vite/bin/vite.js', 'preview', '--host', '127.0.0.1',
                      '--strictPort', '--port', front], dict(LINKMIND_HTTP_PORT=backend), WEB)
        request = session(origin, alive)
        for _ in range(240):
            try:
                if request('/api/health')['status'] == 'up':
                    break
            except URLError:
                pass
            time.sleep(.25)
        else:
            raise RuntimeError('Temporary app unavailable')
        assert b'<html' in request('/')
        if options.ui_smoke:
            payload = json.dumps(dict(origin=origin, password=password, questions=[s.prompt for s in steps]))
            subprocess.run(['node', Path(__file__).with_name('web.mjs')], cwd=home, env=env,
                           input=payload, text=True, check=True, timeout=120)
        elif options.serve:
            serve(steps, origin, backend, model, password, alive, home)
        else:
            smoke(cases, origin, password, alive)


def shutdown(signum, _frame):
    # Unwind the temporary services, but never report an interrupted test as passing.
    raise SystemExit(128 + signum)


if __name__ == '__main__':
    for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
        signal.signal(sig, shutdown)
    main()
