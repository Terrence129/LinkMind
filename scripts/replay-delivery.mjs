import {openMain} from './replay-entry.mjs';
import {conversationActions, selectChatModel} from './replay-workspace-controls.mjs';
import assert from 'node:assert/strict';
import {execFileSync, spawn} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {createRequire} from 'node:module';
import {readFile, mkdir} from 'node:fs/promises';
import {setTimeout as sleep} from 'node:timers/promises';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const live = process.argv[2] === '--delivery-live';
const perf = process.env.LINKMIND_REPLAY_PART === 'automation-perf'
    ? await import('./replay-automation-perf.mjs') : undefined;
const web = process.env.LINKMIND_REPLAY_WEB;
const fixture = process.env.LINKMIND_REPLAY_FIXTURE;
const key = process.env.LINKMIND_REPLAY_CONTROL_KEY;
const accountName = suffix => [live ? 'model-check' : 'replay', process.env.LINKMIND_REPLAY_NAMESPACE, suffix].filter(Boolean).join('-');
const owner = accountName('a');
const models = [
    {provider: 'OpenAI', model: process.env.LINKMIND_MODEL_ID},
    {provider: 'DeepSeek', model: process.env.LINKMIND_ALT_MODEL_ID},
];
const timeout = live ? 120_000 : 16_000;
const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {});
const report = [];
let restarted;
const liveTraces = live ? [process.env.LINKMIND_MODEL_TRACE] : [];

async function waitFor(check, reason, limit=timeout) {
    const end = Date.now() + limit;
    while (Date.now() < end) {
        const result = await check();
        if (result) return result;
        await sleep(150);
    }
    throw new Error(reason);
}

async function body(response, expected = 200) {
    assert.equal(response.status(), expected, await response.text());
    return response.json();
}

async function control(input) {
    const response = await fetch(fixture + '/control', {
        method: 'POST', headers: {authorization: `Bearer ${key}`, 'content-type': 'application/json'},
        body: JSON.stringify(input),
    });
    assert.equal(response.status, 200);
}

async function match(model, include, actions, exclude = []) {
    if (!live) await control({action: 'match', model: model.model, include, exclude, actions});
}

function text(model, value, complete = true) {
    if (model.provider === 'DeepSeek') return complete
        ? [{text: value}, {finish: 'stop'}, {usage: {prompt_tokens: 12, completion_tokens: 4}}, {done: true}]
        : [{text: value}, {eof: true}];
    const delta = {event: {type: 'response.output_text.delta', delta: value}};
    return complete ? [delta, {event: {type: 'response.completed', response: {
        status: 'completed', output: [{type: 'message', role: 'assistant', content: [{type: 'output_text', text: value}]}],
        usage: {input_tokens: 12, output_tokens: 4},
    }}}] : [delta, {eof: true}];
}

function tool(model, name, args) {
    const id = randomUUID().replaceAll('-', '');
    const argumentsText = JSON.stringify(args);
    if (model.provider === 'OpenAI') return [{event: {type: 'response.completed', response: {
        status: 'completed', usage: {input_tokens: 12, output_tokens: 4},
        output: [{type: 'function_call', call_id: id, id: `fc_${id}`, name, arguments: argumentsText, status: 'completed'}],
    }}}];
    return [{event: {choices: [{delta: {reasoning_content: 'Test fixture decision.'}, finish_reason: null}]}},
        {event: {choices: [{delta: {tool_calls: [{index: 0, id, type: 'function',
            function: {name, arguments: argumentsText}}]}, finish_reason: null}]}},
        {event: {choices: [{delta: {}, finish_reason: 'tool_calls'}]}}, {done: true}];
}

async function freshPage(account = owner) {
    const context = await browser.newContext({viewport: {width: 1200, height: 900}});
    const page = await context.newPage();
    await page.goto(web);
    await page.getByLabel('用户名', {exact: true}).fill(account);
    await page.getByLabel('密码', {exact: true}).fill(account.endsWith('-b') ? process.env.LINKMIND_REPLAY_PASSWORD_B : process.env.LINKMIND_REPLAY_PASSWORD_A);
    await page.getByRole('button', {name: '登录', exact: true}).click();
    await page.locator('#chat-title').waitFor({timeout});
    return page;
}

async function choose(page, model) {
    await selectChatModel(page, model.provider, model.model);
}

async function main(page, model) {
    await openMain(page);
    await choose(page, model);
    return new URL(page.url()).searchParams.get('chat');
}

async function createChat(page, model) {
    const before = page.url();
    await page.getByRole('button', {name: /新建对话/}).click();
    await page.waitForURL(url => url.href !== before && url.searchParams.has('chat'));
    await choose(page, model);
    return new URL(page.url()).searchParams.get('chat');
}

async function send(page, message) {
    await page.getByLabel('消息', {exact: true}).fill(message);
    const began = performance.now();
    const sent = page.waitForResponse(response => response.url().endsWith('/turns') && response.request().method() === 'POST');
    await page.getByRole('button', {name: '发送', exact: true}).click();
    const reply = await body(await sent, 202);
    return {reply, began, confirmation: Math.round(performance.now() - began)};
}

async function race(context, pattern, clicks) {
    let arrivals = 0;
    const responses = [];
    let release;
    const gate = new Promise(resolve => { release = resolve; });
    async function intercept(route) {
        if (++arrivals === clicks.length) release();
        await Promise.race([gate, sleep(5000)]);
        const response = await route.fetch();
        responses.push(response.status());
        await route.fulfill({response});
    }
    await context.route(pattern, intercept);
    try {
        await Promise.all(clicks.map(action => action()));
        await waitFor(() => responses.length === clicks.length, 'Both actions must reach the server');
        return responses.sort((a, b) => a - b);
    } finally {
        release();
        await context.unroute(pattern, intercept);
    }
}

async function done(page, id, expected = 'COMPLETED') {
    return waitFor(async () => {
        const response = await page.request.get(web + '/api/turns/' + id);
        if (!response.ok()) return false;
        const view = await response.json();
        if (['QUEUED', 'RUNNING'].includes(view.turn.state)) return false;
        assert.equal(view.turn.state, expected, JSON.stringify(view.turn));
        return view;
    }, `Turn ${id} did not reach ${expected}`);
}

async function sendComplete(page, prompt, onSubmit = async () => {}) {
    for (let attempt = 1; attempt <= 3; attempt++) {
        const sent = await send(page, prompt);
        try {
            const [view] = await Promise.all([done(page, sent.reply.turnId), onSubmit(sent)]);
            return {...sent, view};
        } catch (failure) {
            const saved = await body(await page.request.get(web + '/api/turns/' + sent.reply.turnId));
            const current = saved.turn;
            if (saved.tools.some(tool => tool.state === 'SUCCEEDED' || tool.state === 'UNKNOWN')) throw failure;
            const transient = ['MODEL_RESPONSE_FAILED', 'MODEL_RATE_LIMIT', 'MODEL_HTTP_ERROR',
                'MODEL_CONNECTION_LOST'].includes(current.reason);
            if (!live || !transient || attempt === 3) throw failure;
            report.push({model: current.model, check: 'provider retry', turn: current.id, reason: current.reason});
            await sleep(2000 * attempt);
        }
    }
    throw new Error('Unreachable send retry state');
}

async function works(page, id) {
    const response = await page.request.get(`${web}/api/conversations/${id}/work`);
    return response.ok() ? response.json() : [];
}

async function event(page, id, eventKey, eventId, message, expected = 200) {
    const response = await page.request.post(`${web}/api/replay/work/${id}/event`, {
        headers: {origin: web, 'X-LinkMind-Replay-Key': key},
        data: {eventKey, eventId, text: message},
    });
    return body(response, expected);
}

function sql(query) {
    const args = ['-X', '-w', '-h', '127.0.0.1', '-p', process.env.LINKMIND_DB_PORT ?? '5432',
        '-U', process.env.LINKMIND_DB_USER ?? process.env.USER, '-d', 'linkmind_demo',
        '-v', 'ON_ERROR_STOP=1', '-At', '-c', query];
    return execFileSync('psql', args, {encoding: 'utf8', env: {...process.env,
        PGPASSWORD: process.env.LINKMIND_DB_PASSWORD ?? ''}}).trim();
}

async function restart() {
    const old = restarted?.pid ?? Number(process.env.LINKMIND_REPLAY_BACKEND_PID);
    process.kill(old, 'SIGKILL');
    await waitFor(async () => {
        try { return !(await fetch(web + '/api/health', {signal: AbortSignal.timeout(600)})).ok; }
        catch { return true; }
    }, 'Old process did not exit');
    const trace = live ? process.env.LINKMIND_MODEL_TRACE + '.restart-' + liveTraces.length : '';
    if (trace) liveTraces.push(trace);
    restarted = spawn(process.env.JAVA_HOME + '/bin/java', ['-jar', process.env.LINKMIND_REPLAY_BACKEND_JAR], {
        env: {...process.env, SPRING_PROFILES_ACTIVE: live ? 'model-integration' : 'replay',
            LINKMIND_MODEL_TRACE: trace, LINKMIND_HTTP_PORT: process.env.LINKMIND_REPLAY_BACKEND_PORT,
            LINKMIND_WEB_ORIGIN: web}, stdio: ['ignore', 'ignore', 'inherit'],
    });
    await waitFor(async () => {
        try { return (await fetch(web + '/api/health', {signal: AbortSignal.timeout(600)})).ok; }
        catch { return false; }
    }, 'New process did not start', Math.max(45000, timeout));
}

async function delegate(page, model, {title, goal, response, args}) {
    // The fixture matches the independent session role so main continuation and Worker can run concurrently.
    await match(model, [title], tool(model, 'accept_work', {title, goal}), ['You are the worker', 'function_call_output', '"role": "tool"']);
    await match(model, ['You are the worker', title], tool(model, response, args));
    await match(model, ['You are the user', title, 'workId'], text(model, '已接收委托'));
    const sent = await sendComplete(page, `请接单并作为持续委托独立跟进。事项标题请原样使用「${title}」。目标：${goal} 主助手只确认收单；事项里的追问和交付交给独立执行者。`);
    return sent.reply.turnId;
}

async function runtimeImport(page, model, tag) {
    assert(!live);
    await createChat(page, model);
    const marker = '交付记录-' + tag;
    const receipt = model.provider === 'OpenAI' ? 'function_call_output' : '"role": "tool"';
    await match(model, [marker], tool(model, 'memory_import', {sourceId: null}),
        [receipt, 'Learn useful cross-conversation facts', 'Independently check']);
    const analysis = '导入正在处理。尚需确定负责人。';
    await match(model, [marker, receipt, 'PROCESSING'], text(model, analysis));
    const {view} = await sendComplete(page, '请记住以下记录，并分析还有哪些待决项。' + marker + '：周五交付，负责人待定。');
    assert.equal(view.tools.length, 1);
    const [started] = view.tools;
    assert.equal(started.tool, 'memory_import');
    assert.equal(started.receipt?.status, 'PROCESSING');
    assert(started.receipt.importId);
    assert(view.replies.some(r => r.text === analysis));
    console.log('PASS import receipt followed by analysis', model.provider, started.receipt.importId);
}

async function chatDelegation(page, model, tag) {
    assert(!live);
    const chat = await createChat(page, model);
    const title = '接收安排-' + tag;
    const question = '哪天方便接收？';
    const receipt = model.provider === 'OpenAI' ? 'function_call_output' : '"role": "tool"';
    await match(model, [title], tool(model, 'accept_work', {title, goal: title}), ['You are the worker', receipt]);
    await match(model, ['You are the worker', title], tool(model, 'wait_for_work_input', {question, eventKey: null}));
    await match(model, [title, receipt], text(model, '已接单'), ['You are the worker']);
    const {reply} = await sendComplete(page, '请跟进' + title + '，先问我哪天接收。');
    const item = await waitFor(async () => (await works(page, chat)).find(row => row.title === title &&
        row.state === 'WAITING' && row.question === question), 'No waiting item for originating CHAT');
    assert.equal(item.originConversationId, chat);
    assert.equal(item.originMessageId, reply.messageId);
    await page.locator(`[data-work-id="${item.id}"]`).getByText(question, {exact: true}).waitFor({timeout});
    const other = await createChat(page, model);
    assert(!(await works(page, other)).some(row => row.id === item.id));
    const path = web + '/api/activity/work?pendingOnly=true';
    assert.equal((await body(await page.request.get(path))).filter(row => row.id === item.id).length, 1);
    await page.locator('.sidebar-primary').getByRole('button', {name: /活动/}).click();
    const card = page.locator('.activity-question').filter({hasText: title});
    await card.locator(':scope > summary').click();
    await card.getByRole('button', {name: '打开原对话'}).click();
    await page.waitForURL(url => url.searchParams.get('chat') === chat && url.searchParams.get('message') === reply.messageId);
    const work = page.locator(`[data-work-id="${item.id}"]`);
    const answer = '周五-' + tag;
    await match(model, ['You are the worker', title, answer], tool(model, 'report_work', {text: answer}));
    await work.getByRole('textbox', {name: '答复事项'}).fill(answer);
    await work.getByRole('button', {name: '提交答复'}).click();
    await work.locator('[data-work-delivery="RESULT"]').filter({hasText: answer}).waitFor({timeout});
    const finished = (await works(page, chat)).find(row => row.id === item.id);
    assert.equal(finished.deliveries.filter(row => row.kind === 'RESULT').length, 1);
    assert(!(await works(page, other)).some(row => row.id === item.id));
    console.log('PASS CHAT delegation, isolated history, pending activity and return to original message', model.provider);
}

async function runtimeContracts(page, model, tag) {
    assert(!live);
    const id = await main(page, model);
    const title = '待核对-' + tag;
    const privateNote = '私人背景-' + randomUUID();
    const receiptMarker = model.provider === 'OpenAI' ? 'function_call_output' : '"role": "tool"';
    await match(model, [title], tool(model, 'accept_work', {title, goal: title}), ['You are the worker', receiptMarker]);
    await match(model, ['You are the worker', title], text(model, '未正式提交的材料'));
    await match(model, [title, receiptMarker], text(model, '已接单'));
    await sendComplete(page, '持续跟进' + title + '。仅留在本对话的备注：' + privateNote);
    const item = await waitFor(async () => (await works(page, id)).find(w => w.title === title
        && w.reason === 'WORK_REPORT_MISSING'), 'Missing report was not surfaced');
    assert.equal(item.turnState, 'INTERRUPTED');
    assert.equal(item.deliveries.length, 0);
    const card = page.locator('[data-work-id="' + item.id + '"]');
    await card.getByText('执行已结束，尚未提交结果', {exact: true}).waitFor({timeout});
    for (let i = 0; i < 7; i++) {
        await match(model, ['You are the worker', title], tool(model, 'memory_search', {query: tag}));
    }
    await match(model, ['You are the worker', title], tool(model, 'report_work', {text: '最终结果-' + tag}));
    await card.getByRole('button', {name: '继续事项', exact: true}).click();
    const finished = await waitFor(async () => (await works(page, id)).find(w => w.id === item.id
        && w.state === 'COMPLETED'), 'Final-step report not committed');
    assert.equal(finished.deliveries.filter(d => d.kind === 'RESULT').length, 1);
    const query = '查找旧委托-' + tag;
    await match(model, [query], tool(model, 'search_work', {query: tag, offset: 0}));
    await match(model, [query, receiptMarker], text(model, '找到已完成事项'));
    const {view} = await sendComplete(page, query);
    assert(view.tools.some(t => t.tool === 'search_work' && t.state === 'SUCCEEDED'));
    const records = await fetch(fixture + '/control/records', {headers: {authorization: 'Bearer ' + key}}).then(r => r.json());
    const lookup = records.filter(r => r.kind === 'model' && JSON.stringify(r.request).includes(query));
    const workerRequests = records.filter(r => r.kind === 'model' && JSON.stringify(r.request).includes(title)
        && JSON.stringify(r.request).includes('You are the worker')).map(r => JSON.stringify(r.request));
    assert.equal(workerRequests.length, 9);
    assert(workerRequests.every(r => !r.includes(privateNote) && !r.includes('search_work')));
    assert(workerRequests.some(r => r.includes('Recent read results appear unchanged')));
    assert(workerRequests.at(-1).includes('final decision'));
    assert.equal(lookup.length, 2);
    assert(!JSON.stringify(lookup[0].request).includes(item.id));
    assert(JSON.stringify(lookup[1].request).includes(item.id));
    console.log('PASS missing report, recovery, final-step delivery, scoped search', model.provider, item.id);
    const alarm = '定时复核-' + tag;
    const at = new Date(Date.now() + 6000).toISOString();
    await match(model, [alarm], tool(model, 'accept_work', {title: alarm, goal: alarm}), ['You are the worker', receiptMarker]);
    await match(model, [alarm, receiptMarker], text(model, '已接单'), ['You are the worker']);
    await match(model, ['You are the worker', alarm], tool(model, 'schedule_work', {at, reason: alarm}), ['scheduledFor']);
    await match(model, ['You are the worker', alarm, 'scheduledFor'], tool(model, 'report_work', {text: '复核完成'}));
    await sendComplete(page, '请到约定时间复核' + alarm);
    const waiting = await waitFor(async () => (await works(page,id)).find(w => w.title === alarm
        && w.state === 'WAITING'), 'The timer did not release the worker');
    assert.equal(waiting.activeTurnId, null);
    assert.equal(Date.parse(waiting.wakeAt), Date.parse(at));
    const awake = await waitFor(async () => (await works(page,id)).find(w => w.id === waiting.id
        && w.state === 'COMPLETED'), 'The timer did not wake its original worker');
    assert(Date.now() >= Date.parse(at));
    assert.equal(awake.deliveries.filter(d => d.kind === 'RESULT').length,1);
    console.log('PASS durable work wake-up',model.provider,waiting.id);
}

async function workerMemory(page, model, tag) {
    assert(!live, 'The Worker race uses a controlled event schedule');
    async function ownerAction(message, name, args) {
        await control({action:'plan', model:model.model, actions:tool(model,name,args)});
        await control({action:'plan', model:model.model, actions:text(model,'已处理。')});
        const view=(await sendComplete(page,message)).view;
        const result=view.tools.find(row=>row.tool===name);
        assert.equal(result?.state,'SUCCEEDED', JSON.stringify(view.tools));
        return result.receipt;
    }
    for (const revoked of [false,true]) {
        const label=tag + (revoked ? '-撤权' : '-修订');
        const title='核对收件安排'+label, eventKey='到件'+label;
        const mainId=await main(page,model);
        await delegate(page,model,{title,goal:'收到到件事件后，查获准的收件地点再交付。',
            response:'wait_for_work_input',args:{question:null,eventKey}});
        const work=await waitFor(async()=> (await works(page,mainId)).find(w=>w.title===title && w.state==='WAITING'),
            'Worker did not wait');
        await createChat(page,model);
        const before='旧收件处'+label, after='新收件处'+label, secret='私人原因'+label;
        const sentence=value=>'收件地点是'+value+'，原因是'+secret+'。';
        const fact=value=>({statement:sentence(value),quote:sentence(value),fields:[{name:'place',text:value}]});
        const saved=await ownerAction(sentence(before),'memory_save',fact(before));
        const grant=await ownerAction('允许这个事项持续读取收件地点。','memory_grant',{
            itemId:saved.itemId,expectedRevision:1,audienceId:work.id,field:'place',continuous:true,purpose:'work'});
        await ownerAction(sentence(after),'memory_revise',{...fact(after),itemId:saved.itemId,expectedRevision:1});
        if (revoked) await ownerAction('撤回这个事项的读取授权。','memory_revoke',{grantId:grant.grantId});
        const wake='事件到达'+label;
        await match(model,['You are the worker',title,wake],tool(model,'memory_get',{itemId:saved.itemId}));
        await match(model,['You are the worker',title,wake],tool(model,'report_work',{text:revoked?'没有可用的收件地点。':after}));
        await Promise.all([event(page,work.id,eventKey,label,wake),event(page,work.id,eventKey,label,wake)]);
        const finished=await waitFor(async()=> (await works(page,mainId)).find(w=>w.id===work.id && w.deliveries.some(d=>d.kind==='RESULT')),
            'Worker did not deliver');
        assert.equal(finished.deliveries.filter(d=>d.kind==='RESULT').length,1);
        assert.equal(sql(`select count(distinct turn_id) from delegated_work_input where work_id='${work.id}' and source_id='${label}'`),'1');
        const records=await fetch(fixture+'/control/records',{headers:{authorization:'Bearer '+key}}).then(r=>r.json());
        const payloads=records.filter(r=>r.kind==='model').map(r=>r.request).filter(r=>{
            const context=JSON.stringify(r.input??r.messages);
            return context.includes('You are the worker') && context.includes(wake);
        });
        assert(payloads.length>=2);
        for (const request of payloads) {
            const wire=JSON.stringify(request);
            assert(!wire.includes(before) && !wire.includes(secret));
            assert(!request.tools?.some(t=>(t.name??t.function?.name)==='memory_grant'));
        }
        assert.equal(payloads.some(r=>JSON.stringify(r.input??r.messages).includes(after)),!revoked);
        if (!revoked) {
            await ownerAction('完成后也撤回这个事项的读取授权。','memory_revoke',{grantId:grant.grantId});
            const previous=(await works(page,mainId)).find(w=>w.id===work.id);
            assert(previous && !JSON.stringify(previous.deliveries).includes(after),'revoked field remained in the Web result');
            assert.equal(sql(`select count(*) from delegated_work_message where work_id='${work.id}' and kind='RESULT'`),'1');
        }
        report.push({model:model.model,check:'Worker memory after '+(revoked?'revocation':'revision'),work:work.id,requests:payloads.length});
    }
}

async function delegation(page, model, tag) {
    const id = await main(page, model);
    const a = `甲事项-${tag}`;
    const b = `乙事项-${tag}`;
    const eventKey = `到货-${tag}`;
    const question = '请选择接收日期。';
    const heldEvent = live ? null : `补充通知-${tag}`;
    const aTurn = await delegate(page, model, {title: a,
        goal: `让该事项的独立执行者向我提出一个接收日期问题并等待，由它负责提问。收到我的答案后给我一句交付，包含原样日期和标记「已确认-${tag}」。`,
        response: 'wait_for_work_input', args: {question, eventKey: heldEvent}});
    const bTurn = await delegate(page, model, {title: b,
        goal: `等待名为「${eventKey}」的外部事件，收到后交付它载有的状态。等待期间不需要我回答。`,
        response: 'wait_for_work_input', args: {question: null, eventKey}});
    let [first, second] = await waitFor(async () => {
        const rows = await works(page, id);
        const aItem = rows.find(item => item.title.includes(a) && item.question && item.state === 'WAITING');
        const bItem = rows.find(item => item.title.includes(b) && item.eventKey === eventKey && item.state === 'WAITING');
        return aItem && bItem && [aItem, bItem];
    }, 'Independent workers did not persist their waiting conditions');
    const prompt = `请正常回答，三加四等于几？只返回 7。标识日常-${tag}`;
    await match(model, [`日常-${tag}`], text(model, '7'));
    const {view: casualView} = await sendComplete(page, prompt);
    assert(casualView.replies.some(reply => reply.text.includes('7')));
    assert.equal(casualView.tools.length, 0);
    const context = page.context();
    await page.close();
    if ([model.provider, 'both'].includes(process.env.LINKMIND_REPLAY_RESTART)) await restart();
    page = await context.newPage();
    await page.goto(`${web}/?chat=${id}`);
    const loginField = page.getByLabel('用户名', {exact: true});
    const workspace = page.locator('#chat-title');
    await loginField.or(workspace).first().waitFor({timeout});
    if (await loginField.isVisible()) {
        await page.getByLabel('用户名', {exact: true}).fill(owner);
        await page.getByLabel('密码', {exact: true}).fill(process.env.LINKMIND_REPLAY_PASSWORD_A);
        await page.getByRole('button', {name: '登录', exact: true}).click();
    }
    const card = page.locator(`[data-work-id="${first.id}"]`);
    await card.getByRole('textbox', {name: '答复事项'}).waitFor({timeout});
    const reply = '12月19日';
    if (heldEvent) {
        const duplicate = await Promise.all([event(page, first.id, heldEvent, tag, heldEvent),
            event(page, first.id, heldEvent, tag, heldEvent)]);
        assert(duplicate.every(item => item.state === 'WAITING' && item.version === first.version));
        assert.equal(sql(`select count(*) from delegated_work_input
            where work_id='${first.id}' and source_id='${tag}' and turn_id is null`), '1');
    }
    await match(model, ['You are the worker', a, reply, ...(heldEvent ? [heldEvent] : [])], tool(model, 'report_work', {text: `已确认-${tag} · ${reply}`}));
    await match(model, ['You are the worker', b, `到货消息-${tag}`],
        tool(model, 'report_work', {text: `到货消息-${tag} 已交付`}));
    const mainCalls = Number(sql(`select count(*) from conversation_model_call c join conversation_turn t on t.id=c.turn_id where t.conversation_id='${id}'`));
    const other = await context.newPage();
    await other.goto(`${web}/?chat=${id}`);
    const otherCard = other.locator(`[data-work-id="${first.id}"]`);
    await card.getByRole('textbox', {name: '答复事项'}).fill(reply);
    await otherCard.getByRole('textbox', {name: '答复事项'}).fill(reply);
    const answers = [card, otherCard].map(item => item.getByRole('button', {name: '提交答复'}));
    await Promise.all(answers.map(button => button.waitFor({timeout})));
    assert.deepEqual(await race(context, '**/work/*/reply', answers.map(button => () => button.click())), [200, 409]);
    await other.close();
    await Promise.all([event(page, second.id, eventKey, tag, `到货消息-${tag}`),
        event(page, second.id, eventKey, tag, `到货消息-${tag}`)]);
    await card.locator('[data-work-delivery="RESULT"]').filter({hasText: reply}).filter({hasText: `已确认-${tag}`}).waitFor({timeout});
    await page.locator(`[data-work-id="${second.id}"] [data-work-delivery="RESULT"]`).filter({hasText: tag}).waitFor({timeout});
    [first, second] = (await works(page, id)).filter(item => [first.id, second.id].includes(item.id))
        .sort((x, y) => x.id === first.id ? -1 : y.id === first.id ? 1 : 0);
    assert.equal(first.deliveries.filter(row => row.kind === 'REPLY').length, 1);
    assert.equal(first.deliveries.filter(row => row.kind === 'RESULT').length, 1);
    if (heldEvent) assert.equal(sql(`select count(*) from delegated_work_input
        where work_id='${first.id}' and source_id='${tag}' and turn_id is not null`), '1');
    assert.equal(second.deliveries.filter(row => row.kind === 'RESULT').length, 1);
    assert.equal(Number(sql(`select count(*) from conversation_model_call c join conversation_turn t on t.id=c.turn_id where t.conversation_id='${id}'`)), mainCalls);
    const sessionRows = sql(`select id,worker_id,last_turn_id from delegated_work where id in ('${first.id}','${second.id}') order by id`).split('\n');
    assert.notEqual(sessionRows[0].split('|')[1], sessionRows[1].split('|')[1]);
    const hiddenSession = sessionRows[0].split('|')[1];
    assert.equal((await page.request.get(`${web}/api/conversations/${hiddenSession}/messages`)).status(), 404);
    report.push({model: model.model, check: 'delegation', conversation: id, acceptanceTurns: [aTurn, bTurn],
        items: [first.id, second.id], workerSessions: sessionRows, extraMainCalls: 0,
        resultIds: [first, second].map(item => item.deliveries.find(row => row.kind === 'RESULT').id)});
    return page;
}

async function withdrawal(page, model, tag) {
    const mainId = await main(page, model);
    const a = `保留-${tag}`;
    const b = `撤回-${tag}`;
    const eventKey = `测试更新-${tag}`;
    for (const title of [a, b]) {
        await delegate(page, model, {title, goal: `等待名为「${eventKey}」的授权事件，收到时逐字交付其内容。`,
            response: 'wait_for_work_input', args: {question: null, eventKey}});
    }
    const pair = await waitFor(async () => {
        const rows = (await works(page, mainId)).filter(item => [a, b].includes(item.title));
        return rows.length === 2 && rows.every(item => item.state === 'WAITING') && rows;
    }, 'Both work items must have entered WAITING');
    const kept = pair.find(item => item.title === a);
    const stopped = pair.find(item => item.title === b);
    const unclear = `我刚才交代的这两个事项，其中一个先停，那个先停吧。歧义-${tag}`;
    await match(model, [`歧义-${tag}`], text(model, '你指的是哪一个事项？'));
    const clarification = await send(page, unclear);
    const explained = await done(page, clarification.reply.turnId);
    assert(explained.replies.some(item => item.text.length > 0));
    assert(!(await works(page, mainId)).filter(item => [kept.id, stopped.id].includes(item.id))
        .some(item => item.state === 'WITHDRAWN'));
    const cancel = `请撤回「${b}」，「${a}」照常继续。决定-${tag}`;
    await match(model, [`决定-${tag}`], tool(model, 'manage_work',
        {workId: stopped.id, version: stopped.version, action: 'withdraw', text: cancel}),
        ['function_call_output', '"role": "tool"']);
    const requested = await send(page, cancel);
    await done(page, requested.reply.turnId);
    await waitFor(async () => (await works(page, mainId)).some(item => item.id === stopped.id && item.state === 'WITHDRAWN'),
        'Targeted withdrawal did not persist');
    await event(page, stopped.id, eventKey, tag, `待丢弃-${tag}`, 409);
    const unauthorized = await freshPage(accountName('b'));
    assert.equal((await unauthorized.request.get(`${web}/api/conversations/${mainId}/work`)).status(), 404);
    await event(unauthorized, kept.id, eventKey, tag, `其他受众-${tag}`, 404);
    await unauthorized.context().close();
    await match(model, ['You are the worker', a, `已收到更新-${tag}`],
        tool(model, 'report_work', {text: `已收到更新-${tag}`}));
    await event(page, kept.id, eventKey, tag, `已收到更新-${tag}`);
    await page.locator(`[data-work-id="${kept.id}"] [data-work-delivery="RESULT"]`).filter({hasText: tag}).waitFor({timeout});
    report.push({model: model.model, check: 'targeted withdrawal and audience', withdrawn: stopped.id, delivered: kept.id});
}

async function changedGrant(page, model, tag) {
    const mainId = await main(page, model);
    const title = `权限变更-${tag}`;
    const eventKey = `验证撤权-${tag}`;
    await delegate(page, model, {title, goal: `等待授权事件「${eventKey}」后交付内容。`,
        response: 'wait_for_work_input', args: {question: null, eventKey}});
    const item = await waitFor(async () => (await works(page, mainId))
        .find(work => work.title === title && work.state === 'WAITING'), 'Work has not entered WAITING');
    const gate = `commit-${tag}`;
    const eventText = `原权限的内容-${tag}`;
    await match(model, ['You are the worker', title, eventText], [{gate},
        ...tool(model, 'report_work', {text: eventText})]);
    await event(page, item.id, eventKey, tag, eventText);
    await waitFor(async () => {
        const response = await fetch(fixture + '/control/records', {headers: {authorization: `Bearer ${key}`}});
        return (await response.json()).some(row => row.kind === 'model' && JSON.stringify(row.request).includes(eventText));
    }, 'Worker request was not held');
    // Invalidate only this synthetic work's grant between model request and report commit.
    sql(`update delegated_work set grant_version=grant_version+1 where id='${item.id}' and main_id='${mainId}'`);
    await control({action: 'release', gate});
    await waitFor(() => sql(`select t.state from delegated_work w join conversation_turn t on t.id=w.last_turn_id
        where w.id='${item.id}'`) === 'CANCELLED', 'Revoked worker did not settle');
    assert.equal(sql(`select count(*) from delegated_work_message where work_id='${item.id}' and kind='RESULT'`), '0');
    assert(!(await works(page, mainId)).some(work => work.id === item.id));
    await event(page, item.id, eventKey, tag, eventText, 404);
    report.push({model: model.model, check: 'grant changes before delivery', work: item.id});
}

async function paging(page, model, tag) {
    const query = `分页中文-${tag}`;
    const otherOwner = accountName('b');
    sql(`insert into conversation(id,owner_id,entry,title) select gen_random_uuid(),'${owner}','CHAT','${query}'
        from generate_series(1,22);
        insert into conversation(id,owner_id,entry,title) values(gen_random_uuid(),'${otherOwner}','CHAT','${query}')`);
    const first = await body(await page.request.get(`${web}/api/conversations/search?q=${encodeURIComponent(query)}`));
    assert.equal(first.hits.length, 20);
    const query2 = new URLSearchParams({q: query, ...first.next});
    const second = await body(await page.request.get(`${web}/api/conversations/search?${query2}`));
    assert.equal(second.hits.length, 2);
    assert.equal(new Set([...first.hits, ...second.hits].map(hit => hit.conversationId)).size, 22);
    const other = await freshPage(otherOwner);
    try {
        const hit = await body(await other.request.get(`${web}/api/conversations/search?q=${encodeURIComponent(query)}`));
        assert.equal(hit.hits.length, 1);
        assert(![...first.hits, ...second.hits].some(ours => ours.conversationId === hit.hits[0].conversationId));
        assert.equal((await other.request.get(`${web}/api/conversations/${first.hits[0].conversationId}/messages`)).status(), 404);
    } finally {
        await other.context().close();
        // Every title is unique to this isolated replay. The other, UI-created chat evidence is retained.
        sql(`delete from conversation where title='${query}' and owner_id in ('${owner}','${otherOwner}')`);
    }
    report.push({model: model.model, check: 'stable Chinese search paging and isolation', hits: 22});
}

async function historyFlow(page, model, tag) {
    const parent = await createChat(page, model);
    const one = `档案首轮-${tag}`;
    const two = `档案原版-${tag}`;
    await match(model, [one], text(model, `复述：${one}`));
    await match(model, [two], text(model, `复述：${two}`));
    let firstVisible;
    const first = await sendComplete(page, `请只复述以下内容：${one}`, async sent => {
        const sample = page.locator('.message.assistant').filter({hasText: one}).last();
        await sample.waitFor({timeout});
        firstVisible = Math.round(performance.now() - sent.began);
    });
    const original = await sendComplete(page, `请只复述以下内容：${two}`);
    const originalTurn = original.view;
    const originalMessage = originalTurn.replies.find(message => message.text.includes(two));
    assert(originalMessage, 'Original answer did not preserve the exact marker');
    const anchor = page.locator(`[data-message-id="${original.reply.messageId}"]`);
    await anchor.getByRole('button', {name: '修改消息'}).click();
    const revised = `档案改版-${tag}`;
    await match(model, [revised], text(model, `复述：${revised}`));
    await page.getByLabel('修改内容').fill(`请只复述以下内容：${revised}`);
    await page.getByRole('button', {name: '从修改处继续'}).click();
    await page.waitForURL(url => url.searchParams.get('chat') !== parent);
    const child = new URL(page.url()).searchParams.get('chat');
    await page.locator('.message.assistant').filter({hasText: revised}).waitFor({timeout});
    assert.equal(await page.locator('.message').filter({hasText: two}).count(), 0);
    await page.getByRole('button', {name: '查看原对话'}).click();
    await page.waitForURL(url => url.searchParams.get('chat') === parent);

    await match(model, [two], text(model, `重新得到：${two}`));
    await page.locator(`[data-message-id="${originalMessage.id}"]`).getByRole('button', {name: '重新生成'}).click();
    await page.waitForURL(url => url.searchParams.get('chat') !== parent);
    const regeneration = new URL(page.url()).searchParams.get('chat');
    await page.locator('.message.assistant').filter({hasText: two}).waitFor({timeout});

    const quoteSource = `重复🙂-选这处-${tag} 重复🙂-保留这处-${tag}`;
    await match(model, [quoteSource], text(model, quoteSource));
    const {view: quotedView} = await sendComplete(page, `逐字回显下面这行，不加其他字：${quoteSource}`);
    const quotedMessage = quotedView.replies.find(message => message.text.includes(quoteSource));
    assert(quotedMessage, 'The source must contain the emoji and both repeated fragments');
    const selected = `重复🙂-保留这处-${tag}`;
    await page.locator(`[data-quote-source="${quotedMessage.id}"] [data-quote-offset]`).filter({hasText: selected}).evaluate((element, selectedText) => {
        const text = element.firstChild;
        const start = text.data.lastIndexOf(selectedText);
        window.getSelection().setBaseAndExtent(text, start, text, start + selectedText.length);
    }, selected);
    await page.getByRole('button', {name: '引用', exact: true}).click();
    await page.getByRole('group', {name: '引用内容'}).getByText(selected, {exact: true}).waitFor();
    await match(model, ['逐字输出我选择的原文', '[User-selected source text.'], text(model, selected));
    const {view: answer} = await sendComplete(page, '只逐字输出我选择的原文，不加任何其他文字。');
    assert(answer.replies.some(message => message.text.includes(selected) && !message.text.includes('选这处')));

    await page.getByRole('button', {name: '搜索', exact: true}).click();
    await page.getByLabel('搜索聊天').fill(revised);
    await page.getByRole('option', {name: new RegExp(revised)}).first().click();
    await page.waitForURL(url => url.searchParams.get('chat') === child && url.searchParams.has('message'));
    const hit = page.locator('[data-message-id]:focus');
    await hit.waitFor({timeout});
    assert.equal(await hit.getAttribute('data-message-id'), new URL(page.url()).searchParams.get('message'));
    assert.equal(await hit.evaluate(element => getComputedStyle(element).outlineStyle), 'none');
    await (await conversationActions(page)).getByRole('menuitem', {name: '归档', exact: true}).click();
    await page.getByRole('heading', {name: /已归档/}).waitFor({timeout});
    const found = await body(await page.request.get(`${web}/api/conversations/search?q=${encodeURIComponent(revised)}`));
    assert(found.hits.some(hit => hit.conversationId === child && hit.archived));
    page.once('dialog', dialog => void dialog.accept());
    await (await conversationActions(page)).getByRole('menuitem', {name: '删除对话'}).click();
    await page.waitForURL(url => url.searchParams.get('chat') !== child);
    const gone = await body(await page.request.get(`${web}/api/conversations/search?q=${encodeURIComponent(revised)}`));
    assert(!gone.hits.some(hit => hit.conversationId === child));
    report.push({model: model.model, check: 'history', parent, child, regeneration, quote: quotedMessage.id,
        browserShortMs: {confirmation: first.confirmation, visibleText: firstVisible}});
    return page;
}

async function forkDuringAppend(page, model, tag) {
    const parent = await createChat(page, model);
    const first = `原问题-${tag}`;
    const correction = `新要求-${tag}`;
    const inFlight = `后续内容-${tag}`;
    const gate1 = `reply-${tag}`;
    const gate2 = `append-${tag}`;
    await match(model, [first], [{gate: gate1}, ...text(model, '旧要求的在途回答')]);
    await match(model, [correction], text(model, `已采用${correction}`));
    const one = await send(page, first);
    await waitFor(async () => {
        const response = await fetch(fixture + '/control/records', {headers: {authorization: `Bearer ${key}`}});
        const entries = await response.json();
        return entries.some(entry => entry.kind === 'model' && JSON.stringify(entry.request).includes(first));
    }, 'Original model request did not start');
    const two = await send(page, correction);
    assert.equal(two.reply.turnId, one.reply.turnId);
    await control({action: 'release', gate: gate1});
    const complete = await done(page, one.reply.turnId);
    const answer = complete.replies.find(message => message.text.includes(correction));
    assert(answer, 'The original decision must consume the follow-up');
    await match(model, [inFlight], [{gate: gate2}, ...text(model, inFlight)]);
    const after = await send(page, inFlight);
    await match(model, [first, correction], text(model, `重新生成后保留${correction}`), [inFlight]);
    await page.locator(`[data-message-id="${answer.id}"]`).getByRole('button', {name: '重新生成'}).click();
    await page.waitForURL(url => url.searchParams.get('chat') !== parent);
    const branch = new URL(page.url()).searchParams.get('chat');
    await page.locator('.message.assistant').filter({hasText: `重新生成后保留${correction}`}).waitFor({timeout});
    await control({action: 'release', gate: gate2});
    await done(page, after.reply.turnId);
    const history = await body(await page.request.get(`${web}/api/conversations/${branch}/messages`));
    assert(history.messages.some(message => message.text === first));
    assert(history.messages.some(message => message.text === correction));
    assert(!history.messages.some(message => message.text.includes(inFlight)));
    report.push({model: model.model, check: 'fork during parent append', parent, branch,
        original: one.reply.turnId, laterParentTurn: after.reply.turnId});
}

async function recovery(page, model, tag) {
    const chat = await createChat(page, model);
    const marker = live ? process.env.LINKMIND_REPLAY_EOF_MARKER : `恢复-${tag}`;
    await match(model, [marker], tool(model, 'lookup_rooms', {hour: 16, capacity: 8}),
        ['function_call_output', '"role": "tool"', 'explicitly resumed interrupted']);
    await match(model, [marker, model.provider === 'OpenAI' ? 'function_call_output' : '"role": "tool"'],
        text(model, '先显示这部分', false), ['explicitly resumed interrupted']);
    await match(model, [marker, 'explicitly resumed interrupted'], text(model, `收到已有回执，已恢复-${tag}`));
    const sent = await send(page, `请实际查询四点可以坐八人的房间，复述已核实的房间名称。查到后沿用这次真实回执。${marker}`);
    const toolProgress = page.locator('[data-operation-id]').first();
    await toolProgress.waitFor({timeout});
    const visibleToolMs = Math.round(performance.now() - sent.began);
    const interrupted = await done(page, sent.reply.turnId, 'INTERRUPTED');
    const original = interrupted.tools.find(item => item.state === 'SUCCEEDED');
    assert(original);
    const other = await page.context().newPage();
    await other.goto(`${web}/?chat=${chat}`);
    const buttons = [page, other].map(tab => tab.getByRole('button', {name: '恢复本轮'}));
    await Promise.all(buttons.map(button => button.waitFor({timeout})));
    assert.deepEqual(await race(page.context(), '**/turns/*/resume', buttons.map(button => () => button.click())), [202, 202]);
    const successor = await waitFor(async () => {
        const history = await body(await page.request.get(`${web}/api/conversations/${chat}/messages`));
        const found = history.turns.filter(turn => turn.resumedFrom === sent.reply.turnId);
        assert(found.length <= 1);
        return found[0];
    }, 'No unique recovery successor');
    await done(page, successor.id);
    const expected = live ? original.receipt.rooms[0].name : `已恢复-${tag}`;
    await waitFor(async () => await page.locator('.message.assistant').filter({hasText: expected}).count(), 'Recovery missing from UI');
    const data = await body(await page.request.get(`${web}/api/conversations/${chat}/messages`));
    assert.equal(data.tools.filter(item => item.tool === 'lookup_rooms').length, 1);
    report.push({model: model.model, check: 'receipt recovery', chat, original: sent.reply.turnId, successor: successor.id,
        operation: original.operationId, visibleToolMs, injectedUpstreamEof: live});
    await other.close();
}

async function workControls(page, model, tag) {
    const id = await main(page, model);
    const a = `甲活动-${tag}`, b = `乙活动-${tag}`;
    const first = `原方案-${tag}`, correction = `改预算-${tag}`;
    const resumed = `继续标记-${tag}`, replacement = `替代要求-${tag}`;
    const later = `稍后处理-${tag}`, second = `另一个待发-${tag}`, edited = `已编辑待发-${tag}`;
    const gates = [first, b, correction, resumed];
    const release = gate => control({action: 'release', gate});
    const active = name => waitFor(async () => (await works(page, id)).find(item => item.title === name && item.activeTurnId),
        `Expected running item ${name}`);
    const itemById = workId => waitFor(async () => (await works(page, id)).find(item => item.id === workId),
        `Missing work ${workId}`);
    const card = workId => page.locator(`[data-work-id="${workId}"]`);
    const requests = async () => {
        const response = await fetch(fixture + '/control/records', {headers: {authorization: `Bearer ${key}`}});
        assert.equal(response.status, 200);
        return (await response.json()).filter(row => row.kind === 'model' && row.request.model === model.model)
            .map(row => row.request.input ?? row.request.messages);
    };
    const userTexts = rows => rows.filter(item => item.role === 'user').map(item => item.content);
    const sendToCard = async (item, button, value) => {
        if (value !== undefined) await card(item.id).getByLabel('补充事项要求').fill(value);
        const sent = page.waitForResponse(response => response.url().endsWith(`/work/${item.id}/control`)
            && response.status() !== 409);
        await card(item.id).getByRole('button', {name: button, exact: true}).click();
        const response = await sent;
        return {item: await body(response), operation: response.request().postDataJSON()};
    };
    const draft = (name, gate, partial) => match(model, ['You are the worker', name, ...(gate === name ? [] : [gate])], [
        text(model, partial)[0], {gate}, ...text(model, partial).slice(1),
    ]);
    async function start(title, prefix, gate) {
        const goal = `处理「${title}」的独立委托。初始工作材料编号 ${gate}。`;
        await match(model, [title], tool(model, 'accept_work', {title, goal}), ['You are the worker', 'function_call_output', '"role": "tool"']);
        const thinking = model.provider === 'DeepSeek'
            ? {choices: [{index: 0, delta: {reasoning_content: 'Worker reasoning.'}, finish_reason: null}]}
            : {type: 'response.reasoning_summary_text.delta', item_id: 'rs_work', summary_index: 0, delta: 'Worker summary.'};
        await match(model, ['You are the worker', title, gate], [
            {event: thinking}, text(model, prefix)[0], {gate}, ...tool(model, 'report_work', {text: `已交付 ${title}`}),
        ]);
        await match(model, ['You are the user', title, 'workId'], text(model, '已接单'));
        await sendComplete(page, `将「${title}」作为独立委托接单。`);
        return active(title);
    }
    async function visiblePrefix(item, value) {
        const details = card(item.id).locator('details.work-activity').filter({has: page.getByText('查看执行进展', {exact: true})});
        await details.waitFor();
        if (!(await details.evaluate(el => el.open))) await details.locator('summary').click();
        await details.getByText(value, {exact: true}).waitFor();
    }

    try {
        const A = await start(a, first, first);
        await visiblePrefix(A, first);
        const B = await start(b, b, b);
        assert.equal((await itemById(A.id)).activeTurnId, A.activeTurnId);
        await visiblePrefix(B, b);
        assert((await itemById(A.id)).reasoning.every(part => part.turnId === A.activeTurnId));
        await card(A.id).locator(`[data-reasoning-call^="${A.activeTurnId}:"]`).first().waitFor();
        await card(A.id).getByText('直接控制执行', {exact: true}).click();
        const effortAck = page.waitForResponse(response => response.url().endsWith(`/work/${A.id}/reasoning`));
        await card(A.id).getByLabel('下一轮思考强度', {exact: true}).selectOption('high');
        assert.equal((await body(await effortAck)).reasoningEffort, 'high');
        assert.equal((await itemById(B.id)).reasoningEffort, null);
        const otherOwner = await freshPage(accountName('b'));
        try {
            const rejected = await otherOwner.request.post(`${web}/api/work/${A.id}/control`, {
                headers: {origin: web},
                data: {operationId: randomUUID(), action: 'PAUSE', version: A.version},
            });
            assert.equal(rejected.status(), 404);
        } finally {
            await otherOwner.context().close();
        }

        await sendToCard(A, '排队发送', later);
        const queued = await sendToCard(A, '排队发送', second);
        const secondEntry = queued.item.queue.find(row => row.text === second);
        assert.equal(secondEntry.reasoningEffort, 'high');
        const secondId = secondEntry.messageId;
        const secondRow = card(A.id).locator(`[data-work-queue="${secondId}"]`);
        await secondRow.getByRole('button', {name: '编辑', exact: true}).click();
        await secondRow.getByLabel('编辑事项排队消息').fill(edited);
        const editedAck = page.waitForResponse(response => response.url().includes(`/work/${A.id}/queue/`));
        await secondRow.getByRole('button', {name: '保存', exact: true}).click();
        await body(await editedAck);
        const editedRow = card(A.id).locator('[data-work-queue]').filter({hasText: edited});
        const movedAck = page.waitForResponse(response => response.url().includes(`/work/${A.id}/queue/`));
        await editedRow.getByRole('button', {name: '上移', exact: true}).click();
        assert.deepEqual((await body(await movedAck)).queue.map(row => row.text), [edited, later]);
        assert(!(await requests()).some(row => row[0]?.content?.includes('You are the worker')
            && userTexts(row).some(value => value === edited || value === later)));

        const current = await itemById(A.id);
        await match(model, ['You are the user', correction], tool(model, 'manage_work', {
            workId: A.id, version: current.version, action: 'reply', text: correction,
        }), ['function_call_output', '"role": "tool"']);
        await match(model, ['You are the user', correction, 'workId'], text(model, '已转给指定事项'));
        await draft(a, correction, correction);
        await sendComplete(page, `把甲活动预算改为五千，要求标记 ${correction}，只更新该事项。`);
        await visiblePrefix(A, correction);
        const redirected = await itemById(A.id);
        assert.equal(redirected.activeTurnId, A.activeTurnId);
        assert(redirected.inputs.some(input => input.text === correction && input.status === 'APPLIED'));
        assert.equal((await itemById(B.id)).activeTurnId, B.activeTurnId);

        // Inject the version an earlier poll could have supplied. The card refreshes and repeats this same pause.
        let attempts = 0;
        const pauseRoute = `**/work/${A.id}/control`;
        const expirePause = async route => {
            const input = route.request().postDataJSON();
            if (input.action === 'PAUSE' && attempts++ === 0) {
                await route.continue({postData: {...input, version: input.version - 1}});
            } else {
                await route.continue();
            }
        };
        await page.route(pauseRoute, expirePause);
        let paused;
        try {
            paused = await sendToCard(A, '暂停事项');
            assert.equal(attempts, 2);
        } finally {
            await page.unroute(pauseRoute, expirePause);
        }
        assert.equal(paused.item.state, 'PAUSED');
        assert.equal(paused.item.activeTurnId, null);
        assert.deepEqual(paused.item.queue.map(row => row.text), [edited, later]);
        await page.reload();
        await card(A.id).getByText('已暂停', {exact: true}).waitFor();
        await visiblePrefix(A, correction);
        assert.equal((await itemById(B.id)).activeTurnId, B.activeTurnId);
        await release(b);
        await card(B.id).locator('[data-work-delivery="RESULT"]').waitFor();

        await draft(a, resumed, resumed);
        await card(A.id).getByText('直接控制执行', {exact: true}).click();
        const resumedView = await sendToCard(A, '继续事项', resumed);
        assert.equal(resumedView.item.state, 'ACTIVE');
        await visiblePrefix(A, resumed);
        const resumedTurn = (await active(a)).activeTurnId;
        assert.notEqual(resumedTurn, A.activeTurnId);
        const duplicatePause = await body(await page.request.post(`${web}/api/work/${A.id}/control`, {
            headers: {origin: web}, data: paused.operation,
        }));
        assert.equal(duplicatePause.activeTurnId, resumedTurn);
        const stale = await page.request.post(`${web}/api/work/${A.id}/control`, {
            headers: {origin: web}, data: {operationId: randomUUID(), version: duplicatePause.version,
                action: 'INTERRUPT_AND_SEND', text: '过期目标', targetTurnId: A.activeTurnId},
        });
        assert.equal(stale.status(), 409);
        assert.equal((await itemById(A.id)).activeTurnId, resumedTurn);

        await match(model, ['You are the worker', a, replacement], tool(model, 'report_work', {text: replacement}));
        await match(model, ['You are the worker', a, edited], tool(model, 'report_work', {text: edited}));
        await match(model, ['You are the worker', a, later], tool(model, 'report_work', {text: later}));
        const replaced = await sendToCard(A, '打断后发送', replacement);
        assert.equal(replaced.operation.targetTurnId, resumedTurn);
        const postAgain = () => page.request.post(`${web}/api/work/${A.id}/control`, {
            headers: {origin: web}, data: replaced.operation,
        }).then(response => body(response));
        await Promise.all([postAgain(), postAgain()]);
        const denied = await page.request.get(`${web}/api/turns/${resumedTurn}`);
        assert.equal(denied.status(), 404);
        await waitFor(async () => {
            const saved = await itemById(A.id);
            return saved.state === 'COMPLETED' && saved.deliveries.some(result => result.text === later);
        }, 'Queued work did not complete in the original item');
        const rows = await requests();
        const related = rows.filter(row => row[0]?.content?.includes('You are the worker') && row[0]?.content?.includes(a));
        assert.deepEqual(related.map(row => userTexts(row).at(-1)).slice(-5), [correction, resumed, replacement, edited, later]);
        assert.equal(related.filter(row => userTexts(row).at(-1) === replacement).length, 1);
        assert(!rows.filter(row => row[0]?.content?.includes('You are the worker') && row[0]?.content?.includes(b))
            .some(row => userTexts(row).includes(correction)));
        assert.equal(sql(`SELECT reason FROM conversation_turn WHERE id = '${A.activeTurnId}'`), 'WORK_PAUSED');
        assert.equal(sql(`SELECT reason FROM conversation_turn WHERE id = '${resumedTurn}'`), 'WORK_REPLACED');
        report.push({model: model.model, check: 'work controls', a: A.id, b: B.id, original: A.activeTurnId, resumed: resumedTurn});
    } finally {
        await Promise.all(gates.map(release));
    }
}

async function workControlsLive(page, model, tag) {
    const id = await main(page, model);
    const a = `A修改委托-${tag}`, b = `B事件委托-${tag}`;
    const eventKey = `event-${tag}`, delivered = `事项资料-${tag}`, correction = `新预算-${tag}`;
    async function assign(title, goal) {
        for (let attempt = 0; attempt < 2; attempt++) {
            const sent = await sendComplete(page, `请实际调用接单工具，为「${title}」建立一个新的独立委托。
标题保持原样，目标为：${goal}。只有工具确认接单后才答复。`);
            const current = (await works(page, id)).find(item => item.title === title);
            if (current) {
                assert(sent.view.tools.some(row => row.tool === 'accept_work' && row.state === 'SUCCEEDED'));
                return;
            }
            report.push({model: model.model, check: 'real seed lacked acceptance receipt', turn: sent.reply.turnId});
        }
        assert.fail(`Did not receive a persisted acceptance for ${title}`);
    }
    await assign(a, '向用户问一次预算并等待用户决定。收到预算更新后，直接交付一句含有用户给出的新预算金额和标记的说明。');
    await assign(b, `在事项里等待名为「${eventKey}」的事件，先不要交付。收到事件后将事件里提供的文字原样交付。`);
    const [first, second] = await waitFor(async () => {
        const rows = await works(page, id);
        const aItem = rows.find(item => item.title === a && item.state === 'WAITING' && item.question);
        const bItem = rows.find(item => item.title === b && item.state === 'WAITING' && item.eventKey === eventKey && !item.question);
        return aItem && bItem && [aItem, bItem];
    }, 'Real workers did not create both independent waiting states');
    const aCard = page.locator(`[data-work-id="${first.id}"]`);
    const bCard = page.locator(`[data-work-id="${second.id}"]`);
    await bCard.getByRole('button', {name: '暂停事项', exact: true}).click();
    await bCard.getByText('已暂停', {exact: true}).waitFor({timeout});
    const held = await event(page, second.id, eventKey, tag, delivered);
    assert.equal(held.state, 'PAUSED');
    assert.equal(sql(`SELECT count(*) FROM delegated_work_input WHERE work_id = '${second.id}' AND turn_id IS NULL`), '1');

    const followup = await sendComplete(page, `给已经委托的「${a}」补充答复：预算五千元，在交付里写上标记「${correction}」。请把这条更新转给该事项。`);
    assert(followup.view.tools.some(item => item.tool === 'manage_work' && item.state === 'SUCCEEDED'));
    await aCard.locator('[data-work-delivery="RESULT"]').filter({hasText: correction}).waitFor({timeout});
    const entries = await works(page, id);
    assert(entries.find(item => item.id === first.id).inputs.some(input => input.text.includes(correction) && input.status === 'APPLIED'));
    assert.equal(entries.find(item => item.id === second.id).state, 'PAUSED');

    await bCard.getByRole('button', {name: '继续事项', exact: true}).click();
    await bCard.locator('[data-work-delivery="RESULT"]').filter({hasText: delivered}).waitFor({timeout});
    assert.equal(sql(`SELECT count(*) FROM delegated_work_input WHERE work_id = '${second.id}' AND turn_id IS NOT NULL`), '1');
    report.push({model: model.model, check: 'real targeted work controls', a: first.id, b: second.id, routingTurn: followup.reply.turnId});
}

async function clickClock(button) {
    await button.evaluate(element => element.addEventListener('click', () => {
        window.linkMindReplayClickAt = performance.now();
    }, {once: true, capture: true}));
}

function timeSinceClick(page) {
    return page.evaluate(() => Math.round(performance.now() - window.linkMindReplayClickAt));
}

function metric(values, failures) {
    const sorted = [...values].sort((x, y) => x - y);
    const midpoint = Math.floor(sorted.length / 2);
    return {
        samples: sorted.length,
        failures,
        median: sorted.length ? (sorted[midpoint] + sorted[Math.floor((sorted.length - 1) / 2)]) / 2 : null,
        p95: sorted.length ? sorted[Math.ceil(sorted.length * 0.95) - 1] : null,
    };
}

async function browserTimings(page, model) {
    const shortConf = [];
    const shortVisible = [];
    const slowConf = [];
    const slowProgress = [];
    const freeze = [];
    const delayedRender = [];
    const failures = {short: 0, slow: 0};
    for (let index = 0; index < 3; index++) {
        const marker = `短问-${randomUUID().slice(0, 8)}`;
        try {
            await createChat(page, model);
            await match(model, [marker], text(model, marker));
            const delayed = !live && index === 2;
            const hidden = delayed ? await page.addStyleTag({content: '.message.assistant { visibility: hidden; }'}) : null;
            const submit = page.getByRole('button', {name: '发送', exact: true});
            await clickClock(submit);
            const sent = await send(page, `请只复述以下标记：${marker}`);
            const confirmation = await timeSinceClick(page);
            const output = page.locator('.message.assistant').filter({hasText: marker});
            if (hidden) {
                await output.waitFor({state: 'attached', timeout});
                assert.equal(await output.isVisible(), false);
                const attachedAt = await timeSinceClick(page);
                await sleep(550);
                await hidden.evaluate(style => style.remove());
                await output.waitFor({timeout});
                const visibleAt = await timeSinceClick(page);
                assert(visibleAt - attachedAt >= 500, 'Visibility clock must include the injected render delay');
                delayedRender.push({attachedAt, visibleAt});
            } else {
                const firstPaint = output.waitFor({timeout: Math.min(timeout, 55_000)}).then(() => timeSinceClick(page));
                const [visible] = await Promise.all([firstPaint, done(page, sent.reply.turnId)]);
                shortConf.push(confirmation);
                shortVisible.push(visible);
            }
        } catch (failure) {
            failures.short++;
            console.log('Short sample failed', model.model, String(failure).split('\n')[0]);
        }
    }

    for (let index = 0; index < 2; index++) {
        const marker = `慢查询-${randomUUID().slice(0, 8)}`;
        try {
            await createChat(page, model);
            await match(model, [marker], tool(model, 'lookup_rooms', {hour: 16, capacity: 8}));
            await control({action: 'tool', gate: marker});
            const submit = page.getByRole('button', {name: '发送', exact: true});
            await clickClock(submit);
            const sent = await send(page, `请使用查房工具查询今天四点能坐八人的会议室，再展示实际回执。${marker}`);
            const confirmation = await timeSinceClick(page);
            await page.locator('[data-operation-id]').first().waitFor({timeout: Math.min(timeout, 55_000)});
            const progress = await timeSinceClick(page);
            const stop = page.getByRole('button', {name: '停止生成', exact: true});
            await clickClock(stop);
            const deferAck = async route => {
                await sleep(250);
                await route.continue();
            };
            await page.route('**/turns/*/cancel', deferAck);
            let stoppedAt;
            try {
                await stop.click();
                await page.getByText(/正在确认停止|停止尚未确认/).waitFor({timeout});
                stoppedAt = await timeSinceClick(page);
                await done(page, sent.reply.turnId, 'CANCELLED');
            } finally {
                await page.unroute('**/turns/*/cancel', deferAck);
            }
            slowConf.push(confirmation);
            slowProgress.push(progress);
            freeze.push(stoppedAt);
        } catch (failure) {
            failures.slow++;
            console.log('Slow sample failed', model.model, String(failure).split('\n')[0]);
        } finally {
            await control({action: 'release', gate: marker});
        }
    }
    report.push({model: model.model, check: 'browser timing ms',
        short: {confirmation: metric(shortConf, failures.short), visibleText: metric(shortVisible, failures.short)},
        slow: {confirmation: metric(slowConf, failures.slow), progress: metric(slowProgress, failures.slow),
            stopToFreeze: metric(freeze, failures.slow)}, delayedRender});
    assert(shortVisible.length && slowProgress.length, 'Timing requires usable short and slow samples');
}


try {
    const selected = models.filter(model => !process.env.LINKMIND_REPLAY_ONLY_MODEL
        || model.provider === process.env.LINKMIND_REPLAY_ONLY_MODEL);
    assert(selected.length, 'Replay model filter matched no provider');
    for (const model of selected) {
        console.log(`Running delivery replay for ${model.provider} ${model.model}`);
        const tag = randomUUID().slice(0, 8);
        let page = await freshPage();
        if (['automation','automation-memory'].includes(process.env.LINKMIND_REPLAY_PART)) {
            const {automation} = await import('./replay-automation.mjs');
            await automation(page, model, tag, {live, models, web, owner, main, choose, createChat, freshPage,
                control, tool, text, sendComplete, works, waitFor, sql, restart, report});
            console.log(JSON.stringify(report.filter(row => row.model === model.model)));
            await page.context().close();
            continue;
        }
        if (perf) {
            await perf.benchmark(page, model, tag, {main, createChat, sendComplete, send, control, done,
                works, sql, waitFor, match, text, tool, freshPage});
            await page.context().close();
            continue;
        }
        if (process.env.LINKMIND_REPLAY_PART === 'runtime-import') {
            await runtimeImport(page, model, tag);
            await page.context().close();
            continue;
        }
        if (process.env.LINKMIND_REPLAY_PART === 'runtime-contracts') {
            await chatDelegation(page, model, tag);
            await runtimeContracts(page, model, tag);
            await page.context().close();
            continue;
        }
        if (process.env.LINKMIND_REPLAY_PART === 'worker-memory') {
            await workerMemory(page,model,tag);
            console.log(JSON.stringify(report.filter(r=>r.model===model.model)));
            await page.context().close();
            continue;
        }
        if (process.env.LINKMIND_REPLAY_PART === 'work-controls') {
            if (live) await workControlsLive(page, model, tag);
            else await workControls(page, model, tag);
            console.log(JSON.stringify(report.filter(row => row.model === model.model)));
            await page.context().close();
            continue;
        }
        if (process.env.LINKMIND_REPLAY_PART === 'recovery') {
            await recovery(page, model, tag);
            console.log(JSON.stringify(report.filter(row => row.model === model.model)));
            await page.context().close();
            continue;
        }
        if (process.env.LINKMIND_REPLAY_PART === 'metrics') {
            await browserTimings(page, model);
            console.log(JSON.stringify(report.filter(row => row.model === model.model)));
            await page.context().close();
            continue;
        }
        page = await delegation(page, model, tag);
        if (!live || process.env.LINKMIND_REPLAY_EXTENDED === '1') await withdrawal(page, model, tag);
        if (!live) await changedGrant(page, model, tag);
        if (process.env.LINKMIND_REPLAY_PART === 'delegation') {
            console.log(JSON.stringify(report.filter(row => row.model === model.model)));
            await page.context().close();
            continue;
        }
        page = await historyFlow(page, model, tag);
        if (!live) {
            await paging(page, model, tag);
            await forkDuringAppend(page, model, tag);
        }
        await recovery(page, model, tag);
        await mkdir(process.env.LINKMIND_REPLAY_ARTIFACTS, {recursive: true});
        await page.screenshot({path: process.env.LINKMIND_REPLAY_ARTIFACTS + `/delivery-${model.provider}.png`});
        await page.context().close();
        console.log(JSON.stringify(report.filter(row => row.model === model.model)));
    }
    if (live) {
        const traces = await Promise.all(liveTraces.map(path => readFile(path, 'utf8')));
        const calls = traces.flatMap(trace => trace.trim().split('\n').filter(Boolean).map(item => JSON.parse(item)));
        console.log('Real provider requests', JSON.stringify(Object.fromEntries(models.map(model =>
            [model.model, calls.filter(call => call.model === model.model).length]))));
    }
} catch (failure) {
    console.log('Completed checks', JSON.stringify(report));
    for (const context of browser.contexts()) for (const page of context.pages()) {
        console.log('Page at failure', page.url(), (await page.locator('main').allTextContents()).at(-1)?.slice(-2400));
    }
    throw failure;
} finally {
    await browser.close();
    restarted?.kill('SIGTERM');
}
