import {openMain} from './replay-entry.mjs';
import {checkAccounts} from './replay-accounts.mjs';
import {selectChatModel} from './replay-workspace-controls.mjs';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {mkdir} from 'node:fs/promises';
import {createRequire} from 'node:module';
import {setTimeout as delay} from 'node:timers/promises';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium, request} = loadPlaywright();
const browserOptions = process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {};

if (process.argv[2] === '--check-browser') {
    try {
        const browser = await chromium.launch(browserOptions);
        await browser.close();
    } catch (failure) {
        console.error(String(failure.message).split('\n')[0]);
        process.exit(1);
    }
    process.exit(0);
}

function loadPlaywright() {
    try {
        return require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
    } catch (failure) {
        console.error(failure.message.split('\n')[0]);
        process.exit(1);
    }
}

const web = process.env.LINKMIND_REPLAY_WEB || 'http://127.0.0.1:5173';
const fixture = process.env.LINKMIND_REPLAY_FIXTURE || 'http://127.0.0.1:9091';
const passwordA = required('LINKMIND_REPLAY_PASSWORD_A');
const passwordB = required('LINKMIND_REPLAY_PASSWORD_B');
const headers = {origin: web};
const controlHeaders = {authorization: `Bearer ${required('LINKMIND_REPLAY_CONTROL_KEY')}`};
const alpha = 'replay-alpha';
const beta = 'replay-beta';
const run = randomUUID().slice(0, 8);
const artifacts = process.env.LINKMIND_REPLAY_ARTIFACTS;
const browser = await chromium.launch(browserOptions);
if (artifacts) await mkdir(artifacts, {recursive: true});

function required(name) {
    const value = process.env[name];
    assert(value, `Set ${name}`);
    return value;
}

async function eventually(check, label, timeout = 7500) {
    const deadline = Date.now() + timeout;
    while (Date.now() < deadline) {
        if (await check()) return;
        await delay(80);
    }
    assert.fail(label);
}

async function control(action) {
    const response = await fetch(fixture + '/control', {
        method: 'POST', headers: {...controlHeaders, 'content-type': 'application/json'}, body: JSON.stringify(action),
    });
    assert.equal(response.status, 200);
}

const release = gate => control({action: 'release', gate});
const plan = (model, actions) => control({action: 'plan', model, actions});
const success = [{finish: 'stop'}, {usage: {prompt_tokens: 6, completion_tokens: 4}}, {done: true}];

async function records() {
    const response = await fetch(fixture + '/control/records', {headers: controlHeaders});
    assert.equal(response.status, 200);
    return response.json();
}

async function callsFor(lastUser) {
    return (await records()).filter(record => record.kind === 'model'
        && record.request.messages.findLast(message => message.role === 'user')?.content === lastUser);
}

async function json(response, status = 200) {
    assert.equal(response.status(), status, await response.text());
    return response.json();
}

async function signIn(page, origin, username, password) {
    await page.goto(origin);
    await page.getByLabel('用户名', {exact: true}).fill(username);
    await page.getByLabel('密码', {exact: true}).fill(password);
    await page.getByRole('button', {name: '登录', exact: true}).click();
    await page.locator('#chat-title').waitFor();
    if (page.viewportSize().width <= 1000) await page.getByRole('button', {name: '会话列表'}).click();
    assert.equal(await page.locator('.sidebar-primary').getByRole('button', {name: /新建对话/}).count(), 1);
    assert.equal(await page.locator('.sidebar-primary .assistant-name').count(), 1);
    assert.equal((await json(await page.request.get(`${origin}/api/health`))).status, 'up');
    assert.equal(await page.getByText('连接正常', {exact: true}).count(), 0);
}

async function createChat(page) {
    const previous = page.url();
    await page.getByRole('button', {name: /新建对话/}).click();
    await page.waitForURL(url => url.href !== previous && url.searchParams.has('chat'));
    return new URL(page.url()).searchParams.get('chat');
}

const history = (client, chat, origin = web) => client.get(`${origin}/api/conversations/${chat}/messages`).then(json);
const turn = (client, id) => client.get(`${web}/api/turns/${id}`).then(json);
const modelBody = (text, model = alpha) => ({clientMessageId: randomUUID(), text, provider: 'fixture', model});

function submit(client, chat, data, requestHeaders = headers, origin = web) {
    return client.post(`${origin}/api/conversations/${chat}/turns`, {headers: requestHeaders, data});
}

async function send(page, text, key = 'Enter') {
    await page.getByLabel('消息', {exact: true}).fill(text);
    const receipt = page.waitForResponse(response => response.url().endsWith('/turns')
        && response.request().method() === 'POST');
    await page.locator('#message').press(key);
    return json(await receipt, 202);
}

function reply(page, text) {
    return page.locator('article.assistant .message-text').getByText(text, {exact: true});
}

function checkContext(request, users) {
    assert.deepEqual(request.messages.filter(message => message.role === 'user').map(message => message.content), users);
    assert.deepEqual(Object.keys(request).sort(), ['max_tokens', 'messages', 'model', 'stream', 'stream_options']);
    const [capability, ...history] = request.messages;
    assert.deepEqual(capability, {role: 'system',
        content: 'No tools on this route. You cannot verify fresh facts or perform actions. Explain any relevant gap.'});
    assert(history.every(message => ['assistant', 'user'].includes(message.role)));
}

async function main() {
    const roomGate = `${run}-room`;
    await control({action: 'tool', gate: roomGate});
    const room = fetch(fixture + '/tools/rooms', {
        method: 'POST', headers: {...controlHeaders, 'content-type': 'application/json'},
        body: JSON.stringify({hour: 16, capacity: 8}),
    });
    await eventually(async () => (await records()).some(item => item.kind === 'room_lookup'
        && item.request.hour === 16 && item.events.length === 0), 'Room fixture did not pause');
    await release(roomGate);
    const roomResult = await (await room).json();
    assert.match(roomResult.rooms[0].name, /^回放会议室-[a-f0-9]{8}$/);
    assert.equal(roomResult.rooms[0].seats, 8);
    assert.equal((await records()).filter(item => item.kind === 'room_lookup').length, 1);
    console.log('PASS read-only room fixture paused and released a recorded receipt');

    const context = await browser.newContext();
    const page = await context.newPage();
    const peerPage = await context.newPage();
    const otherContext = await browser.newContext();
    const other = await otherContext.newPage();
    await signIn(page, web, 'replay-a', passwordA);
    await signIn(other, web, 'replay-b', passwordB);
    assert.equal((await other.request.get(web + '/api/session/options')).ok(), false);
    assert.equal((await other.request.post(web + '/api/session/local', {headers})).ok(), false);
    assert.equal((await json(await other.request.get(web + '/api/session'))).owner, 'replay-b');
    const ownerMain = await json(await page.request.post(web + '/api/conversations/main', {headers}));
    const otherMain = await json(await other.request.post(web + '/api/conversations/main', {headers}));
    assert.notEqual(ownerMain.id, otherMain.id);
    assert.equal(await openMain(page), ownerMain.id);
    assert.equal((await json(await page.request.post(web + '/api/conversations/main', {headers}))).id, ownerMain.id);

    if (process.env.LINKMIND_REPLAY_PEER_HTTP) {
        const peer = await request.newContext({baseURL: process.env.LINKMIND_REPLAY_PEER_HTTP, extraHTTPHeaders: headers});
        await json(await peer.post('/api/session', {data: {username: 'replay-a', password: passwordA}}));
        await json(await peer.get('/api/conversations'));
        await peer.dispose();
    }

    const a = await createChat(page);
    await page.getByText('发条消息，开始对话。', {exact: true}).waitFor();
    const a1 = `回放 ${run} · A 简历`;
    const firstGate = `${run}-first`;
    await plan(alpha, [{text: 'A 的可见首段'}, {gate: firstGate, text: '，A 的最后一段。'}, ...success]);
    await peerPage.goto(page.url());
    let duplicated;
    const submitPattern = `**/api/conversations/${a}/turns`;
    // Lose the follow-up read once so the browser must retry the original submission explicitly.
    await page.route(`**/api/conversations/${a}/messages`, route => route.abort('connectionreset'), {times: 1});
    await page.route(submitPattern, async route => {
        const input = route.request().postDataJSON();
        try {
            const responses = await Promise.all([route.fetch(), submit(peerPage.request, a, input)]);
            const receipts = await Promise.all(responses.map(response => json(response, 202)));
            assert.deepEqual(receipts[0], receipts[1]);
            duplicated = {...receipts[0], input};
        } finally {
            await route.abort('connectionreset');
        }
    }, {times: 1});
    await page.getByLabel('消息', {exact: true}).fill(a1);
    await page.getByRole('button', {name: '发送', exact: true}).click();
    await eventually(() => duplicated, 'Both submissions should return the same receipt');
    const original = duplicated;
    const retry = page.waitForResponse(response => response.url().endsWith('/turns')
        && response.request().method() === 'POST' && response.status() === 202);
    await page.getByRole('button', {name: '重试发送', exact: true}).click();
    const retried = await retry;
    assert.deepEqual(retried.request().postDataJSON(), original.input);
    assert.deepEqual(await json(retried, 202), {messageId: original.messageId, turnId: original.turnId});
    await reply(page, 'A 的可见首段').waitFor();
    const initial = await history(page.request, a);
    assert.equal(initial.conversation.entry, 'CHAT');
    assert.equal(initial.messages.filter(message => message.role === 'user').length, 1);
    assert.equal(initial.turns.length, 1);
    assert.equal((await callsFor(a1)).length, 1);
    assert.equal((await submit(page.request, a, {...original.input, text: '改了原文'})).status(), 409);
    assert.equal((await submit(page.request, a, {...original.input, model: beta})).status(), 409);
    assert.equal((await submit(page.request, a, original.input, {origin: 'https://invalid.example'})).status(), 403);

    const hidden = await Promise.all([
        other.request.get(`${web}/api/conversations/${a}/messages`),
        other.request.get(`${web}/api/turns/${original.turnId}`),
        other.request.get(`${web}/api/turns/${original.turnId}/events`, {headers: {accept: 'text/event-stream'}}),
        other.request.post(`${web}/api/turns/${original.turnId}/cancel`, {headers}),
        other.request.get(`${web}/api/conversations/${ownerMain.id}/messages`),
    ]);
    assert.deepEqual(hidden.map(response => response.status()), [404, 404, 404, 404, 404]);
    assert.equal((await turn(page.request, original.turnId)).turn.state, 'RUNNING');
    assert(!(await json(await other.request.get(web + '/api/conversations'))).some(chat => chat.id === a));
    console.log('PASS duplicate POST, lost receipt, changed text/model conflicts, trusted origin and owner isolation');

    if (artifacts) await page.screenshot({path: `${artifacts}/streaming.png`});
    let subscription;
    let resumeSubscription;
    const holdSubscription = new Promise(resolve => { resumeSubscription = resolve; });
    await page.route(`**/api/turns/${original.turnId}/events?*`, async route => {
        subscription = route.request().url();
        await holdSubscription;
        await route.continue();
    }, {times: 1});
    try {
        await page.reload({waitUntil: 'domcontentloaded'});
        await reply(page, 'A 的可见首段').waitFor();
        await eventually(() => subscription, 'Reload did not subscribe after reading the snapshot');
        assert(Number(new URL(subscription).searchParams.get('after')) > 0);
        await release(firstGate);
        await eventually(async () => (await turn(page.request, original.turnId)).turn.state === 'COMPLETED',
            'The model should finish while browser subscription is held');
    } finally {
        resumeSubscription();
    }
    await reply(page, 'A 的可见首段，A 的最后一段。').waitFor();
    assert.equal(await reply(page, 'A 的可见首段，A 的最后一段。').count(), 1);
    assert.equal((await callsFor(a1)).length, 1);
    const eventResponse = await page.request.get(`${web}/api/turns/${original.turnId}/events?after=0`);
    assert.equal(eventResponse.status(), 200);
    const events = (await eventResponse.text()).split('\n')
        .filter(line => line.startsWith('data: ')).map(line => JSON.parse(line.slice(6)));
    assert.deepEqual(events.map(event => event.sequence), events.map((_, index) => index + 1));
    assert.equal(events.filter(event => event.kind === 'terminal').length, 1);
    console.log('PASS live partial reply, real reload and completion between snapshot and SSE subscription');

    const a2 = `回放 ${run} · 继续修改 A`;
    const a3 = `回放 ${run} · A 改短`;
    const a4 = `回放 ${run} · A 保留原意`;
    const aGate = `${run}-follow`;
    await plan(alpha, [{text: 'A 修改中'}, {gate: aGate, text: '，初稿已写。'}, ...success]);
    await plan(alpha, [{text: 'A 的跟进答复。'}, ...success]);
    const activeA = await send(page, a2);
    await reply(page, 'A 修改中').waitFor();
    // Exercise implicit append from API clients. The composer now explicitly steers a running turn.
    const followA = await json(await submit(page.request, a, modelBody(a3)), 202);
    const extraA = modelBody(a4);
    const extraReceipt = await json(await submit(peerPage.request, a, extraA), 202);
    assert.equal(followA.turnId, activeA.turnId);
    assert.equal(extraReceipt.turnId, activeA.turnId);
    assert.deepEqual(await json(await submit(peerPage.request, a, extraA), 202), extraReceipt);
    await page.locator('article.user').filter({hasText: a3}).getByText('已收到 · 等待模型').waitFor();
    assert.equal((await callsFor(a2)).length, 1);
    checkContext((await callsFor(a2))[0].request, [a1, a2]);

    const b = await createChat(page);
    const b1 = `回放 ${run} · B 聚餐通知`;
    const b2 = `回放 ${run} · B 补充地点`;
    await plan(beta, [{text: 'B 的通知。'}, ...success]);
    await selectChatModel(page, 'fixture', 'replay-beta');
    await send(page, b1);
    await reply(page, 'B 的通知。').waitFor();
    assert.equal(await reply(page, 'A 修改中').count(), 0);
    await release(aGate);
    await eventually(async () => (await turn(page.request, activeA.turnId)).turn.state === 'COMPLETED',
        'A should finish independently after switching to B');
    await page.getByRole('button', {name: a1, exact: true}).click();
    await reply(page, 'A 的跟进答复。').waitFor();
    await page.locator('article.user').filter({hasText: a4}).getByText('已进入模型请求 · 第 2 步').waitFor();
    assert.equal(await reply(page, 'B 的通知。').count(), 0);
    assert.equal((await callsFor(a4)).length, 1);
    checkContext((await callsFor(a4))[0].request, [a1, a2, a3, a4]);
    assert((await callsFor(a4))[0].request.messages.some(message => message.content === 'A 修改中，初稿已写。'));

    await page.getByRole('button', {name: b1, exact: true}).click();
    await reply(page, 'B 的通知。').waitFor();
    await plan(beta, [{text: 'B 的补充地点。'}, ...success]);
    await send(page, b2);
    await reply(page, 'B 的补充地点。').waitFor();
    assert.equal((await callsFor(b1)).length, 1);
    assert.equal((await callsFor(b2)).length, 1);
    checkContext((await callsFor(b1))[0].request, [b1]);
    checkContext((await callsFor(b2))[0].request, [b1, b2]);
    assert.equal((await callsFor(b2))[0].request.model, beta);
    if (artifacts) await page.screenshot({path: `${artifacts}/separate-chats.png`});
    console.log('PASS A/B switch while A generates, follow-ups use ordered A context and B stays separate');

    const q = await createChat(page);
    const q1 = `回放 ${run} · 队列 A`;
    const q2 = `回放 ${run} · 队列 B`;
    const q3 = `回放 ${run} · 队列 C`;
    const qGate = `${run}-queue`;
    await plan(alpha, [{text: '队首开始。'}, {gate: qGate}, ...success]);
    await plan(alpha, [{text: '队列 C 已完成。'}, ...success]);
    const first = await send(page, q1);
    await reply(page, '队首开始。').waitFor();
    await selectChatModel(page, 'fixture', 'replay-beta');
    const queuedB = await send(page, q2, 'ControlOrMeta+Enter');
    await selectChatModel(page, 'fixture', 'replay-alpha');
    const queuedC = await send(page, q3, 'ControlOrMeta+Enter');
    assert.equal(new Set([first.turnId, queuedB.turnId, queuedC.turnId]).size, 3);
    const qHistory = await history(page.request, q);
    assert.deepEqual(qHistory.turns.map(item => item.state), ['RUNNING', 'QUEUED', 'QUEUED']);
    const queuedRow = page.locator(`[data-queue-message-id="${queuedB.messageId}"]`);
    await queuedRow.getByRole('button', {name: '撤回'}).click();
    await queuedRow.waitFor({state: 'detached'});
    assert.equal((await turn(page.request, first.turnId)).turn.state, 'RUNNING');
    await release(qGate);
    await reply(page, '队列 C 已完成。').waitFor();
    assert.equal((await callsFor(q1)).length, 1);
    assert.equal((await callsFor(q2)).length, 0);
    assert.equal((await callsFor(q3)).length, 1);
    checkContext((await callsFor(q3))[0].request, [q1, q3]);
    console.log('PASS ordered model changes, atomic queue cancellation and exactly one successor claim');

    const failures = [
        ['EOF', [{text: '断流前仍可读'}, {eof: true}], 'STREAM_CLOSED', '连接提前关闭，已保留收到的内容', '断流前仍可读'],
        ['空回复', success, 'EMPTY_RESPONSE', '模型返回了空回复', null],
        ['截断', [{text: '截断前仍可读'}, {finish: 'length'}, {done: true}], 'OUTPUT_TRUNCATED', '达到模型输出上限，可以降低思考强度后重试。', '截断前仍可读'],
        ['超时', [{text: '超时前仍可读'}, {gate: `${run}-timeout`}], 'STREAM_TIMEOUT', '等待模型回复超时', '超时前仍可读'],
    ];
    for (const [name, actions, reason, notice, preserved] of failures) {
        await createChat(page);
        const input = `回放 ${run} · ${name}`;
        const attempts = reason === 'EMPTY_RESPONSE' ? 3 : 1;
        for (let i = 0; i < attempts; i++) await plan(alpha, actions);
        const receipt = await send(page, input);
        await page.getByText(notice, {exact: true}).waitFor({timeout: 28_000});
        if (preserved) await reply(page, preserved).waitFor();
        assert.equal((await turn(page.request, receipt.turnId)).turn.reason, reason);
        assert.equal((await callsFor(input)).length, attempts);
    }
    await release(`${run}-timeout`);
    const authenticated = await json(await page.request.get(web + '/api/session'));
    assert.equal(authenticated.owner, 'replay-a');
    console.log('PASS EOF, empty response, output truncation and idle timeout persist distinct results');

    console.log(`EVIDENCE run=${run} A=${a} B=${b} queue=${q} firstTurn=${original.turnId} firstMessage=${original.messageId}`);
    if (process.env.LINKMIND_NORMAL_WEB) {
        await checkNormal(process.env.LINKMIND_NORMAL_WEB);
    }
}

async function checkNormal(origin) {
    const normal = await browser.newPage({viewport: {width: 390, height: 844}});
    await normal.goto(origin);
    await checkAccounts(browser, origin, passwordB, artifacts);
    const username = 'chat_' + run;
    const signed = await normal.request.post(origin + '/api/session/register', {
        headers: {origin}, data: {username, password: passwordA},
    });
    assert.equal(signed.status(), 201);
    await normal.reload();
    await normal.locator('#chat-title').waitFor();
    await normal.getByRole('button', {name: '会话列表'}).click();
    assert.equal((await json(await normal.request.get(origin + '/api/session'))).username, username);
    const chat = await createChat(normal);
    const input = `回放 ${run} · 常规配置文本`;
    const firstPiece = `${run}-normal-first`;
    const lastPiece = `${run}-normal-last`;
    await plan('replay-normal', [
        {gate: firstPiece, text: '常规配置的首段'},
        {gate: lastPiece, text: '，现在完整了。'}, ...success,
    ]);
    const subscription = normal.waitForResponse(response => response.url().includes('/events?after=')
        && response.status() === 200);
    await send(normal, input);
    await subscription;
    await release(firstPiece);
    await reply(normal, '常规配置的首段').waitFor({timeout: 5000});
    const partial = await history(normal.request, chat, origin);
    assert.equal(partial.turns[0].state, 'RUNNING');
    await release(lastPiece);
    await reply(normal, '常规配置的首段，现在完整了。').waitFor();
    const calls = await callsFor(input);
    assert.equal(calls.length, 1);
    // The normal profile declares the unavailable search capability to this text-only model.
    const [notice, ...messages] = calls[0].request.messages;
    assert.deepEqual(notice, {role: 'system', content: 'Public web search and page reading are unavailable for this turn.'});
    checkContext({...calls[0].request, messages}, [input]);
    const view = await history(normal.request, chat, origin);
    assert.equal(view.turns.length, 1);
    assert.equal(await normal.evaluate(() => document.documentElement.scrollWidth), 390);
    if (artifacts) await normal.screenshot({path: `${artifacts}/mobile-no-tool.png`});
    console.log(`PASS live SSE on an already-open subscription, default profile, single request, no tools, 390px layout chat=${chat}`);
    await checkEntry(normal, origin, chat, view.messages[0].id);
}

// Only the freshly registered, disposable normal-profile account is used here.
async function checkEntry(page, origin, chat, chatMessage) {
    const get = path => page.request.get(origin + '/api' + path).then(json);
    const post = (path, data) => page.request.post(origin + '/api' + path, {headers: {origin}, data});
    const button = name => page.getByRole('button', {name, exact: true});
    const settings = async () => {
        await button('会话列表').click();
        await page.locator('.settings-entry').click();
        await page.getByRole('combobox', {name: '设置栏目'}).selectOption('assistant');
    };
    const main = await openMain(page);
    assert.equal((await get('/conversations')).some(row => row.id === main), false);
    const text = '核对历史-' + run;
    await plan('replay-normal', [{text: '保留原对话。'}, ...success]);
    const {messageId} = await send(page, text);
    await reply(page, '保留原对话。').waitFor();
    const link = page.locator(`[data-conversation-id="${main}"]`);
    await link.waitFor({state: 'attached'});
    assert.equal(await link.count(), 1);
    await page.goto(origin);
    await page.waitForURL(url => url.searchParams.get('chat') === main);
    await page.locator('#chat-title').waitFor();
    await button('会话列表').click();
    await page.locator(`[data-conversation-id="${chat}"]`).click();
    await page.waitForURL(url => url.searchParams.get('chat') === chat);
    await button('会话列表').click();
    await page.locator('.sidebar-primary').getByRole('button', {name: /搜索/}).click();
    await page.getByRole('combobox', {name: '搜索聊天'}).fill(text);
    await page.getByRole('option').filter({hasText: text}).click();
    await page.waitForURL(url => url.searchParams.get('chat') === main && url.searchParams.get('message') === messageId);
    await page.locator(`[data-message-id="${messageId}"]:focus`).waitFor();
    await page.goBack();
    await page.waitForURL(url => url.searchParams.get('chat') === chat);
    await page.goto(origin + '/?chat=' + main + '&message=' + chatMessage);
    await page.getByText(/无法打开这段对话或消息/).waitFor();
    assert.equal(await page.locator('#message').count(), 0);
    await page.goto(origin + '/?chat=' + main);
    await page.locator('#message').waitFor();
    console.log('PASS pinned MAIN, shared history, search focus, back, invalid deep link denies submission');

    await settings();
    const before = await get('/assistant/profile');
    await button('暂停私人助手').click();
    await button('恢复私人助手').waitFor();
    const paused = await get('/assistant/profile');
    assert(paused.paused && paused.generation > before.generation);
    assert.match(await page.locator('.assistant-link').textContent(), /已暂停/);
    assert.equal((await post('/conversations/main')).status(), 409);
    assert.equal((await post('/assistant/profile/resume', {revision: before.revision})).status(), 409);
    assert.equal((await get('/conversations/' + main + '/access')).send, false);
    const permission = await get('/conversations/' + chat + '/access');
    assert(permission.send && !permission.delegate);
    await button('关闭').click();
    await page.locator('#message').waitFor({state: 'detached'});
    await reply(page, '保留原对话。').waitFor();
    await button('会话列表').click();
    const independent = await createChat(page);
    await plan('replay-normal', [{text: '仍可交谈。'}, ...success]);
    await send(page, '暂停期间的一次对话。');
    await reply(page, '仍可交谈。').waitFor();
    await settings();
    await button('恢复私人助手').click();
    await button('暂停私人助手').waitFor();
    assert.equal((await json(await post('/conversations/main'))).id, main);
    assert.equal((await get('/conversations/' + main + '/access')).send, true);
    console.log('PASS assistant pause keeps history, CHAT, generation CAS and explicit resume');

    const active = await get('/assistant/profile');
    let warning;
    page.once('dialog', dialog => {warning = dialog.message(); void dialog.dismiss();});
    await button('重置私人助手').click();
    assert.match(warning, /普通聊天也会失去/);
    assert.deepEqual(await get('/assistant/profile'), active);
    page.once('dialog', dialog => {warning = dialog.message(); void dialog.accept();});
    const removed = page.waitForResponse(origin + '/api/assistant/profile/delete');
    const reloaded = page.waitForEvent('domcontentloaded');
    await button('删除私人助手').click();
    assert((await removed).ok());
    await reloaded;
    assert.match(warning, /共享长期记忆/);
    await page.waitForURL(url => url.searchParams.get('chat') === independent);
    await page.locator('#message').waitFor();
    assert.equal((await page.request.get(origin + '/api/conversations/' + main + '/messages')).status(), 404);
    assert.equal((await post('/conversations/main')).status(), 409);
    assert.equal(await page.locator('.assistant-link').count(), 0);
    await settings();
    await button('重新创建私人助手').click();
    await button('暂停私人助手').waitFor();
    await page.locator('.assistant-link').waitFor({state: 'attached'});
    assert.notEqual((await json(await post('/conversations/main'))).id, main);
    assert.equal((await get('/conversations/' + chat + '/messages')).messages[0].id, chatMessage);
    console.log('PASS reset cancelled, deletion retires MAIN, recreation explicit, CHAT preserved');
    await button('关闭').click();
    await button('会话列表').click();
    await page.locator('.sidebar-primary').getByRole('button', {name: /活动/}).click();
    await button('正在关注').click();
    await button('添加只读观察').click();
    await page.getByText(/此对话暂无可观察的已授权来源/).waitFor();
    assert.equal(await button('确认授权并开始观察').count(), 0);
    const scope = '/conversations/' + independent + '/observations';
    assert.deepEqual(await get(scope), {targets: [], active: []});
    const spec = {
        targetRef: 'a'.repeat(64), operator: 'CHANGE', threshold: null, periods: 1,
        cadence: 'DAILY', time: '09:00', zone: 'Asia/Shanghai',
        expiresAt: new Date(Date.now() + 7 * 86400000).toISOString(), researchId: null, rev: null,
    };
    const forged = await post(scope, {spec, operationId: randomUUID(), confirmation: 'OBSERVE_PRIVATELY'});
    assert.equal(forged.status(), 404);
    assert.deepEqual(await get('/activity/work?openOnly=true'), []);
    console.log('PASS unlicensed observations stay unavailable, unknown target rejected without work');

}

try {
    await main();
} finally {
    await browser.close();
}
