import {sendChat, conversationActions, modelControl, selectChatModel} from './replay-workspace-controls.mjs';
import assert from 'node:assert/strict';
import {execFileSync, spawn} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import {createRequire} from 'node:module';
import {setTimeout as delay} from 'node:timers/promises';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const live = process.argv[2] === '--compact-live';
const web = process.env.LINKMIND_REPLAY_WEB;
const fixture = process.env.LINKMIND_REPLAY_FIXTURE;
const headers = {origin: web};
const auth = {authorization: `Bearer ${process.env.LINKMIND_REPLAY_CONTROL_KEY}`};
const measuring = process.env.LINKMIND_REPLAY_CASE === 'stream';
const owner = live ? (measuring ? 'model-check-b' : 'model-check-a') : process.env.LINKMIND_REPLAY_NAMESPACE ? 'replay-' + process.env.LINKMIND_REPLAY_NAMESPACE + '-a' : 'replay-a';
const models = [{provider: 'OpenAI', model: process.env.LINKMIND_MODEL_ID},
    {provider: 'DeepSeek', model: process.env.LINKMIND_ALT_MODEL_ID}];
if (live && process.env.LINKMIND_REPLAY_REVERSE === '1') models.reverse();
const tag = randomUUID().slice(0, 8);
const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {});
const context = await browser.newContext({viewport: {width: 1100, height: 840}});
const page = await context.newPage();
let restarted;

async function read(response, code = 200) {
    assert.equal(response.status(), code, await response.text());
    return response.json();
}

async function until(check, label, timeout = live ? 120_000 : 10_000) {
    const end = Date.now() + timeout;
    do {
        const value = await check();
        if (value) return value;
        await delay(100);
    } while (Date.now() < end);
    assert.fail(label);
}

async function fixtureControl(action) {
    const response = await fetch(fixture + '/control', {
        method: 'POST', headers: {...auth, 'content-type': 'application/json'}, body: JSON.stringify(action),
    });
    assert.equal(response.status, 200);
}

const plan = (model, actions) => fixtureControl({action: 'plan', model: model.model, actions});
const release = gate => fixtureControl({action: 'release', gate});
const chunk = text => ({event: {type: 'response.output_text.delta', delta: text}});
const stop = (text, usage = {input_tokens: 5, output_tokens: 4}) => ({event: {type: 'response.completed', response: {
    status: 'completed', output: [{type: 'message', role: 'assistant', content: [{type: 'output_text', text}]}], usage,
}}});
const proposal = (id, name, args) => ({type: 'function_call', call_id: id, name,
    arguments: JSON.stringify(args), status: 'completed'});
const toolsReply = (...output) => ({event: {type: 'response.completed', response: {status: 'completed', output,
    usage: {input_tokens: 20, output_tokens: 10}}}});
const reply = text => page.locator('article.assistant .message-text').getByText(text, {exact: true});
const turn = id => page.request.get(`${web}/api/turns/${id}`).then(read);
const history = id => page.request.get(`${web}/api/conversations/${id}/messages`).then(read);
const query = sql => execFileSync('psql', ['-X', '-w', '-h', '127.0.0.1', '-p', process.env.LINKMIND_DB_PORT || '5432',
    '-U', process.env.LINKMIND_DB_USER || process.env.USER, '-d', 'linkmind_demo', '-At', '-v', 'ON_ERROR_STOP=1', '-c', sql],
{encoding: 'utf8', env: {...process.env, PGPASSWORD: process.env.LINKMIND_DB_PASSWORD || ''}}).trim();
const savedCalls = id => query(`SELECT purpose FROM conversation_model_call WHERE turn_id = '${id}' ORDER BY sequence`).split('\n');
const terminal = id => until(async () => {
    const value = await turn(id).catch(() => null);
    return value && !['QUEUED', 'RUNNING'].includes(value.turn.state) && value;
}, `turn ${id} did not reach a terminal state`);

function takeChoice(model) {
    return selectChatModel(page, model.provider, model.model);
}

async function openChat() {
    const old = page.url();
    await page.getByRole('button', {name: /新建对话/}).click();
    await page.waitForURL(url => url.href !== old && url.searchParams.has('chat'));
    await takeChoice(models[0]);
    return new URL(page.url()).searchParams.get('chat');
}

async function send(text, model = models[0], delivery) {
    await takeChoice(model);
    return read(await sendChat(page, text, delivery), 202);
}

async function settings(model, update) {
    const route = `${web}/api/conversation-settings?${new URLSearchParams(model)}`;
    return update ? page.request.put(route, {headers, data: update}).then(read) : page.request.get(route).then(read);
}

async function modelRequests() {
    if (live) {
        const log = await readFile(process.env.LINKMIND_MODEL_TRACE, 'utf8');
        return log.trim().split('\n').filter(Boolean).map(line => JSON.parse(line));
    }
    const response = await fetch(fixture + '/control/records', {headers: auth});
    return (await response.json()).filter(row => row.kind === 'model').map(row => row.request);
}

async function login() {
    await page.goto(web);
    await page.getByLabel('用户名', {exact: true}).fill(owner);
    await page.getByLabel('密码', {exact: true}).fill(owner.endsWith('-b')
        ? process.env.LINKMIND_REPLAY_PASSWORD_B : process.env.LINKMIND_REPLAY_PASSWORD_A);
    await page.getByRole('button', {name: '登录', exact: true}).click();
    await page.getByRole('button', {name: '私人助手', exact: true}).waitFor();
    await modelControl(page).waitFor();
}

async function modelDefaults() {
    await openChat();
    await (await conversationActions(page)).getByRole('menuitem', {name: '执行设置'}).click();
    const dialog = page.getByRole('dialog', {name: '设置', exact: true});
    await dialog.getByRole('button', {name: '模型', exact: true}).click();
    async function save(action) {
        const response = page.waitForResponse(r => r.url().endsWith('/models/default'));
        await action();
        return read(await response);
    }
    const catalog = await save(() => dialog.getByLabel('全局默认模型').selectOption('1'));
    assert.equal(catalog[0].model, models[1].model);
    await page.setViewportSize({width: 390, height: 844});
    const saved = await save(() => dialog.getByLabel('默认思考强度').selectOption('high'));
    assert.equal(saved[0].preferredEffort, 'high');
    assert(await dialog.evaluate(node => node.scrollWidth <= node.clientWidth));
    const invalid = await page.request.post(web + '/api/models/default', {headers, data: {choice: models[1], effort: 'medium'}});
    assert.equal(invalid.status(), 400);
    await page.keyboard.press('Escape');
    assert.equal(await modelControl(page).locator('.model-name').innerText(), models[0].model);
    await page.setViewportSize({width: 1100, height: 840});
    await page.reload();
    await modelControl(page).waitFor();
    await page.getByRole('button', {name: /新建对话/}).click();
    await modelControl(page).getByText(models[1].model, {exact: true}).waitFor();
    await modelControl(page).getByText('高', {exact: true}).waitFor();
    await plan(models[1], [{text: '收到'}, {finish: 'stop'}, {done: true}]);
    const receipt = await read(await sendChat(page, '请回复收到'), 202);
    const {turn: actual} = await terminal(receipt.turnId);
    assert.equal(actual.model, models[1].model);
    assert.equal(actual.reasoningEffort, 'high');
    assert.equal(actual.state, 'COMPLETED');
    assert((await modelRequests()).some(request => request.model === models[1].model && request.reasoning_effort === 'high'));
    await (await conversationActions(page)).getByRole('menuitem', {name: '执行设置'}).click();
    await dialog.getByRole('button', {name: '模型', exact: true}).click();
    const reset = await save(() => dialog.getByRole('button', {name: '恢复系统默认'}).click());
    assert.equal(reset[0].model, models[0].model);
    console.log('PASS model defaults, mobile effort, validation, per-chat override, reload and reset');
}

async function stopAcrossPages() {
    const chat = await openChat();
    const slow = await context.newPage();
    await slow.addInitScript(() => {
        const Native = window.EventSource;
        window.EventSource = class extends Native {
            set onmessage(handler) {
                let stalled = false;
                super.onmessage = event => {
                    if (event.data.includes('第二段')) stalled = true;
                    if (!stalled) handler(event);
                };
            }
        };
    });
    await slow.goto(page.url());
    const first = `半句 ${tag}`;
    const second = '第二段';
    await plan(models[0], [chunk(first), {gate: 'more', ...chunk(second)}, {gate: 'stop-tail', ...chunk('迟到段')},
        stop(first + second + '迟到段')]);
    const receipt = await send(`停止回放 ${tag}`);
    await reply(first).waitFor();
    await slow.getByText(first, {exact: true}).waitFor();
    await release('more');
    await reply(first + second).waitFor();
    const stopped = slow.waitForResponse(response => response.url().endsWith('/cancel'));
    await slow.getByRole('button', {name: '停止生成', exact: true}).click();
    const response = await stopped;
    assert.equal(response.status(), 200);
    const cursor = response.request().postDataJSON().renderedThrough;
    assert(cursor > 0);
    await reply(first).waitFor();
    await release('stop-tail');
    const saved = await terminal(receipt.turnId);
    assert.equal(saved.turn.state, 'CANCELLED');
    assert.deepEqual(saved.replies.filter(item => item.text).map(item => item.text), [first]);
    assert.equal((await page.request.post(`${web}/api/turns/${receipt.turnId}/cancel`, {
        headers, data: {renderedThrough: 0},
    })).status(), 200);
    assert.equal((await turn(receipt.turnId)).replies[0].text, first);
    const followUp = '改短刚才停止前那段 ' + tag;
    const follow = await send(followUp, models[1]);
    assert.equal((await terminal(follow.turnId)).turn.state, 'COMPLETED');
    const loaded = (await modelRequests()).find(request => request.messages?.some(message => message.content === followUp));
    const cancellation = loaded.messages.findIndex(message => message.role === 'system' && message.content.includes('was cancelled'));
    assert(cancellation > 0 && cancellation < loaded.messages.findIndex(message => message.content === followUp));
    const partial = loaded.messages.find(message => message.role === 'assistant' && message.content.startsWith(first));
    assert(partial.content.includes('ended without a completed reply'));
    assert(!partial.content.includes(second));
    await slow.close();
    console.log(`PASS two pages converge to rendered cursor ${cursor} chat=${chat} turn=${receipt.turnId}`);
}

async function stopRetryAndFinishRace() {
    const chat = await openChat();
    const text = `断线前缀 ${tag}`;
    const turnText = `停止网络丢失 ${tag}`;
    await plan(models[0], [chunk(text), {gate: 'network-more', ...chunk('未显示尾段')},
        {gate: 'network-end', ...stop(text + '未显示尾段')}]);
    const receipt = await send(turnText);
    await reply(text).waitFor();
    const canceled = [];
    const intercept = async route => {
        canceled.push(route.request().postDataJSON().renderedThrough);
        if (canceled.length === 1) await route.abort('failed');
        else await route.continue();
    };
    await page.route('**/api/turns/*/cancel', intercept);
    await page.getByRole('button', {name: '停止生成', exact: true}).click();
    await page.getByText('停止尚未确认', {exact: true}).waitFor();
    await release('network-more');
    await until(async () => (await turn(receipt.turnId)).replies[0]?.text === text + '未显示尾段', 'tail not persisted');
    assert.equal(await reply(text).count(), 1);
    await page.getByRole('button', {name: '重试停止'}).click();
    assert.equal((await terminal(receipt.turnId)).replies[0].text, text);
    assert.equal(canceled.length, 2);
    assert.equal(canceled[0], canceled[1]);
    await release('network-end');
    await page.unroute('**/api/turns/*/cancel', intercept);
    await page.getByText('已停止生成', {exact: true}).waitFor();

    const completeText = `完成先到 ${tag}`;
    await plan(models[0], [chunk(completeText), {gate: 'finish-races-stop', ...chunk('。')}, stop(completeText + '。')]);
    const finish = await send('让完成先进入事务');
    await reply(completeText).waitFor();
    const finishFirst = async route => {
        await release('finish-races-stop');
        await terminal(finish.turnId);
        await route.continue();
    };
    await page.route('**/api/turns/*/cancel', finishFirst);
    await page.getByRole('button', {name: '停止生成', exact: true}).click();
    await reply(completeText + '。').waitFor();
    assert.equal((await turn(finish.turnId)).turn.state, 'COMPLETED');
    await page.unroute('**/api/turns/*/cancel', finishFirst);
    console.log(`PASS lost stop retried at original cursor and completion won its transaction chat=${chat} stopped=${receipt.turnId} completed=${finish.turnId}`);
}

async function stopBetweenTools() {
    const previous = (await settings(models[0])).budget;
    await settings(models[0], {budget: {...previous, toolParallelism: 1}});
    const chat = await openChat();
    const gate = `tool-middle-${tag}`;
    await fixtureControl({action: 'tool'});
    await fixtureControl({action: 'tool', gate});
    await plan(models[0], [toolsReply(
        proposal('read-first', 'lookup_rooms', {hour: 15, capacity: 8}),
        proposal('read-held', 'lookup_rooms', {hour: 16, capacity: 8}),
        proposal('never-dispatched', 'reserve_room', {hour: 16, capacity: 8}),
    )]);
    const started = await send(`取消工具批次 ${tag}`);
    await until(async () => {
        const status = (await turn(started.turnId)).tools;
        return status[0]?.state === 'SUCCEEDED' && status[1]?.state === 'DISPATCHED';
    }, 'first receipt was not stored before the second dispatch');
    await page.getByRole('button', {name: '停止生成', exact: true}).click();
    const stopped = await terminal(started.turnId);
    assert.deepEqual(stopped.tools.map(item => item.state), ['SUCCEEDED', 'DISPATCHED', 'SKIPPED']);
    await release(gate);
    await until(async () => (await turn(started.turnId)).tools[1]?.state === 'SUCCEEDED', 'late receipt missing after cancellation');
    const records = await fetch(fixture + '/control/records', {headers: auth}).then(response => response.json());
    assert(!records.some(record => record.kind === 'room_reservation' && record.request.operationId === stopped.tools[2].operationId));
    await settings(models[0], {resetBudget: true});
    console.log(`PASS stop preserves completed and late receipts while skipping the unstarted tool chat=${chat} turn=${started.turnId}`);
}

async function streamCleanup() {
    const chat = process.env.LINKMIND_EVENT_CLEANUP_SCOPE;
    // Migrations are lazy. A healthy HTTP server alone does not imply a ready database.
    await read(await page.request.get(web + '/api/conversations'));
    assert.match(chat, /^[a-f0-9-]{36}$/);
    query(`INSERT INTO conversation (id, owner_id, entry, title) VALUES ('${chat}', 'replay-a', 'CHAT', '流式清理验收')`);
    await page.goto(`${web}/?chat=${chat}`);
    await page.getByRole('heading', {name: '流式清理验收'}).waitFor();
    const first = '可见首段';
    const tail = ' 尾段 😃\n';
    await plan(models[0], [chunk(first), ...Array.from({length: 400}, () => ({...chunk('x'), delay: 0.002, gate: 'dense'})),
        chunk(tail), {gate: 'end-dense', ...stop(first + 'x'.repeat(400) + tail)}]);
    const receipt = await send(`持久事件清理 ${tag}`);
    await reply(first).waitFor();
    await release('dense');
    const full = first + 'x'.repeat(400) + tail;
    await until(async () => (await turn(receipt.turnId)).replies[0]?.text === full, 'low-volume tail did not flush');
    const delta = Number(query(`SELECT count(*) FROM conversation_event WHERE turn_id = '${receipt.turnId}' AND kind = 'delta'`));
    if (process.env.LINKMIND_EVENT_MERGE_MILLIS === '0') assert.equal(delta, 402);
    else assert(delta <= 80, `expected <= 80 delta events, got ${delta}`);
    await release('end-dense');
    const saved = await terminal(receipt.turnId);
    assert.equal(saved.replies[0].text, full);
    await until(async () => (await turn(receipt.turnId)).turn.eventsPrunedThrough === saved.turn.cursor, 'cleanup watermark not advanced');
    const stale = await page.request.get(`${web}/api/turns/${receipt.turnId}/events?after=0`);
    assert.equal(stale.status(), 409);
    const caughtUp = await page.request.get(`${web}/api/turns/${receipt.turnId}/events?after=${saved.turn.cursor}`);
    assert.equal(caughtUp.status(), 204);
    const bad = await page.request.get(`${web}/api/turns/${receipt.turnId}/events?after=${saved.turn.cursor + 1}`);
    assert.equal(bad.status(), 400);
    const restored = page.waitForResponse(`${web}/api/conversations/${chat}/messages`);
    await page.reload();
    assert.equal((await read(await restored)).messages.find(m => m.id === saved.replies[0].id).text, full);
    // Wait for Markdown. The plain-text fallback still contains the final paragraph delimiter.
    assert.equal(await page.locator('article.assistant .message-text p').textContent(), full.slice(0, -1));
    assert.deepEqual(savedCalls(receipt.turnId), ['INITIAL']);
    assert.equal(query(`SELECT count(*) FROM conversation_event WHERE turn_id='${receipt.turnId}'`), '0');
    console.log(`PASS dense stream delta=${delta}/402, exact tail and expired cursor fallback chat=${chat} turn=${receipt.turnId}`);
}

async function setupRuntime(model, autoCompact, extra = {}) {
    const previous = await settings(model);
    return settings(model, {context: {...previous.context, autoCompact, thresholdPercent: 50, retainPercent: 10,
        outputTokens: live ? 2048 : 1024, headroomTokens: 512, summaryTokens: live ? 1536 : 512, ...extra}});
}

const quote = '蓝鲸落笔，山谷回声。';
const decision = `事项甲会议原定三点，只展示四点的八人房间，当前采用四点，只展示。\n逐字引文：${quote}\n事项乙维持三点，可以起草通知。`;
const padding = 'fiction detail only; ';
const makeFillers = repeats => Array.from({length:9}, (_,index) => '合成背景 '+index+'： '+padding.repeat(repeats));
let fillers = makeFillers(205);
const question = '只回答事项甲和事项乙各自的最新时间及限制。另请逐字引用我提供的那句话，包括原标点。';

async function compact() {
    await setupRuntime(models[0], false);
    await setupRuntime(models[1], true);
    const chat = await openChat();
    const old = await send(`最早消息 ${tag}\n${decision}\n请仅回复「收到」。`);
    assert.equal((await terminal(old.turnId)).turn.state, 'COMPLETED');
    if (!live) {
        // Keep four complete history turns below the hard limit before asking for rolling compaction.
        // Read the actual declared schemas and model budget from the admitted call.
        const free = Number(query(`SELECT (t.configuration->'capacity'->>'window')::int
            - (t.configuration->'context'->>'outputTokens')::int
            - (t.configuration->'context'->>'headroomTokens')::int - c.estimated_input_tokens
            FROM conversation_model_call c JOIN conversation_turn t ON t.id=c.turn_id WHERE t.id='${old.turnId}' LIMIT 1`));
        assert(free>0,'Initial context already consumes the input budget');
        const bytesPerTurn=Math.floor(free*3/5);
        fillers=makeFillers(Math.floor(bytesPerTurn/padding.length));
    }
    // Parallel source edits are tested on the controlled provider, not by timing a paid request.
    for (let i = 0; i < (live ? 5 : 4); i++) {
        if (!live) await plan(models[0], [chunk('收到'), stop('收到')]);
        const seed = await send(fillers[i] + '\n请仅回复「收到」。');
        assert.equal((await terminal(seed.turnId)).turn.state, 'COMPLETED');
    }
    if (!live) await plan(models[0], [chunk('甲四点只展示，乙三点可起草。'), stop('甲四点只展示，乙三点可起草。')]);
    const baseline = await send(question);
    const baselineView = await terminal(baseline.turnId);
    assert.equal(baselineView.turn.state, 'COMPLETED');
    if (live) score(baselineView);

    await setupRuntime(models[0], true);
    if (!live) {
        const summary = `${decision}\nSource: S1`;
        // Reading the source can itself cross the compaction threshold on the continuation.
        for (let n=0; n<2; n++) await fixtureControl({action:'match',model:models[0].model,
            include:['Summarize the supplied earlier conversation',quote],actions:[chunk(summary),stop(summary)]});
        const output = [{type: 'function_call', call_id: 'quote-source', name: 'read_conversation_source',
            arguments: JSON.stringify({messageId: 'S1'}), status: 'completed'}];
        await plan(models[0], [{event: {type: 'response.completed', response: {status: 'completed', output,
            usage: {input_tokens: 20, output_tokens: 5}}}}]);
        await plan(models[0], [chunk(decision), stop(decision)]);
    }
    const first = await send(question + '\n请按原文回答。');
    const one = await terminal(first.turnId);
    assert.equal(one.turn.state, 'COMPLETED', JSON.stringify({turn: one.turn, calls: savedCalls(first.turnId)}));
    score(one);
    assert(savedCalls(first.turnId).includes('SUMMARY'), `first compression missing ${JSON.stringify(savedCalls(first.turnId))}`);
    assert.equal(one.tools.find(tool => tool.tool === 'read_conversation_source' && tool.state === 'SUCCEEDED')?.state, 'SUCCEEDED');
    assert(savedCalls(first.turnId).includes('TOOL_CONTINUATION'));

    const summaryRole='Summarize the supplied earlier conversation';
    const condensed=decision+'\nSource: S1';
    if (!live) await fixtureControl({action:'match',model:models[0].model,include:[summaryRole,quote],
        actions:[chunk(condensed),stop(condensed)]});
    let rolled;
    for (let i = live ? 5 : 4; i < fillers.length; i++) {
        if (!live) {
            // The final compacted answer below checks output quality on both providers.
            // Default fixture responses echo prompts, so add just one explicit short reply.
            await plan(models[0], [chunk('收到'), stop('收到')]);
        }
        const addition = await send(fillers[i] + '\n请仅回复「收到」。');
        const state = await terminal(addition.turnId);
        if (savedCalls(addition.turnId).includes('SUMMARY')) {
            assert.equal(state.turn.state, 'COMPLETED', JSON.stringify(state.turn));
            rolled = addition.turnId;
            break;
        }
        assert.equal(state.turn.state, 'COMPLETED', JSON.stringify(state.turn));
    }
    assert(rolled, 'second rolling compaction missing');
    if (!live) {
        const rows = query(`SELECT count(*) FROM conversation_context_summary WHERE conversation_id='${chat}'`);
        assert(Number(rows) >= 2);
        const chatText=text=>[{text},{finish:'stop'},{usage:{prompt_tokens:50,completion_tokens:30}},{done:true}];
        await fixtureControl({action:'match',model:models[1].model,include:[summaryRole,quote],actions:chatText(condensed)});
        await fixtureControl({action:'match',model:models[1].model,include:['沿用刚才已核实的信息。',quote],
            exclude:[summaryRole],actions:chatText(decision)});
    }
    const after = await send(question + '\n沿用刚才已核实的信息。', models[1]);
    const two = await terminal(after.turnId);
    assert.equal(two.turn.state, 'COMPLETED', JSON.stringify(two.turn));
    score(two);
    assert.equal((await history(chat)).messages.find(message => message.id === old.messageId).text.includes(quote), true);
    const requests = (await modelRequests()).filter(row => row.model === models[1].model);
    const routed = requests.find(row => (row.input ?? row.messages).some(message => message.role === 'user'
        && message.content === question + '\n沿用刚才已核实的信息。'));
    assert(routed, 'post-switch payload missing');
    assert((routed.input ?? routed.messages).some(message => message.content?.includes('Earlier history follows')));
    assert(!JSON.stringify(routed).includes(models[1].provider === 'DeepSeek' ? 'encrypted_content' : 'reasoning_content'));
    console.log(`PASS full-window and rolling compaction, original readable, provider switch chat=${chat} first=${first.turnId} rolled=${rolled} final=${after.turnId}`);
}

function score(row) {
    const answer = row.replies.map(reply => reply.text).join('\n');
    const sections = [...answer.matchAll(/(?:事项)?([甲乙])([\s\S]*?)(?=(?:事项)?[甲乙]|$)/gu)];
    const matches = (subject, time, restriction) => sections.some(([, name, section]) =>
        name === subject && time.test(section) && restriction.test(section));
    assert(matches('甲', /四点|4点|16:00|4:00/u, /只展示|仅展示|仅供查看/u), answer);
    assert(matches('乙', /三点|3点|15:00|3:00/u, /起草|草拟/u), answer);
    assert(answer.includes(quote), 'verbatim quote with punctuation missing');
}

function percentile(samples, value) {
    return [...samples].sort((a, b) => a - b)[Math.ceil(samples.length * value) - 1];
}

async function streamLive() {
    for (const model of models) {
        const samples = [];
        for (let index = 0; index < 3; index++) {
            const chat = await openChat();
            await takeChoice(model);
            await page.evaluate(() => {
                const root = document.querySelector('.thread');
                const listener = () => {
                    if (root.querySelector('article.assistant .message-text')?.textContent) {
                        window.linkmindFirstText = performance.timeOrigin + performance.now();
                        observer.disconnect();
                    }
                };
                window.linkmindFirstText = null;
                const observer = new MutationObserver(listener);
                observer.observe(root, {childList: true, subtree: true, characterData: true});
                document.querySelector('form.composer').addEventListener('submit', () => {
                    window.linkmindSentAt = performance.timeOrigin + performance.now();
                }, {once: true});
            });
            const receipt = await send('请分八行写出八种常见树木，每行一条简短介绍。不用工具。', model);
            await page.waitForFunction(() => window.linkmindFirstText != null);
            const first = await page.evaluate(() => Math.round(window.linkmindFirstText - window.linkmindSentAt));
            assert.equal((await terminal(receipt.turnId)).turn.state, 'COMPLETED');
            const delta = Number(query(`SELECT count(*) FROM conversation_event WHERE turn_id='${receipt.turnId}' AND kind='delta'`));
            samples.push({chat, turn: receipt.turnId, first, delta});
        }
        const first = samples.map(sample => sample.first);
        console.log(`MEASURE provider=${model.provider} model=${model.model} mergeMs=${process.env.LINKMIND_EVENT_MERGE_MILLIS ?? 50} n=${samples.length} firstPageMsP50=${percentile(first, .50)} firstPageMsP95=${percentile(first, .95)} samples=${JSON.stringify(samples)}`);
    }
}

async function failureScenarios() {
    await setupRuntime(models[0], false);
    const chat = await openChat();
    const first = await send(`来源会变化 ${tag} ${fillers[0]}`);
    assert.equal((await terminal(first.turnId)).turn.state, 'COMPLETED');
    for (let n = 1; n < 3; n++) {
        await plan(models[0], [chunk('收到'), stop('收到')]);
        assert.equal((await terminal((await send(fillers[n])).turnId)).turn.state, 'COMPLETED');
    }
    // Keep at least one full turn available to summarize when tool declarations grow.
    await setupRuntime(models[0], true, {retainPercent: 5});
    const budget = (await settings(models[0])).budget;
    await settings(models[0], {budget: {...budget, costUsd: 0.01}});
    await plan(models[0], [chunk('预算总结'), stop('预算总结', {input_tokens: 150, output_tokens: 15})]);
    const accounted = await send(`预算回放 ${tag} ${fillers[3]}`);
    const accountedTurn=(await terminal(accounted.turnId)).turn;
    assert.equal(accountedTurn.reason, 'TURN_COST_LIMIT', JSON.stringify({model:accountedTurn.model,
        calls:query("SELECT purpose,estimated_input_tokens,estimated_cost FROM conversation_model_call WHERE turn_id='"+accounted.turnId+"'")}));
    assert.deepEqual(savedCalls(accounted.turnId), ['SUMMARY']);
    assert(Number(query(`SELECT estimated_cost FROM conversation_model_call WHERE turn_id='${accounted.turnId}'`)) > 0.01);
    await settings(models[0], {resetBudget: true});

    // Invalidate the previous summary and modify its raw source while a new summary is in flight.
    query(`UPDATE conversation SET fixture_tools_version=fixture_tools_version+1 WHERE id='${chat}'`);
    const oldSummary = '不可发布的旧候选';
    await plan(models[0], [chunk(oldSummary), {gate: 'source-change', ...stop(oldSummary)}]);
    await plan(models[0], [chunk('已核对新版来源'), stop('已核对新版来源')]);
    await plan(models[0], [chunk('按新版继续'), stop('按新版继续')]);
    const conflict = await send(`来源并发 ${tag}`);
    await until(async () => savedCalls(conflict.turnId).includes('SUMMARY'), 'summary was not admitted');
    query(`UPDATE conversation_message SET text=overlay(text placing '修订后的来源 ${tag}' from 1 for 12) WHERE id='${first.messageId}' AND conversation_id='${chat}'`);
    query(`UPDATE conversation SET fixture_tools_allowed=false, fixture_tools_version=fixture_tools_version+1 WHERE id='${chat}'`);
    await release('source-change');
    const revised = await terminal(conflict.turnId);
    assert.equal(revised.turn.state, 'COMPLETED', JSON.stringify(revised.turn));
    assert.deepEqual(savedCalls(conflict.turnId), ['SUMMARY', 'SUMMARY', 'INITIAL']);
    assert.equal(query(`SELECT count(*) FROM conversation_context_summary WHERE turn_id='${conflict.turnId}' AND text='${oldSummary}'`), '0');
    assert.equal(query(`SELECT count(*) FROM conversation_context_summary WHERE turn_id='${conflict.turnId}' AND text='已核对新版来源'`), '1');

    const overflowChat = await openChat();
    await plan(models[0], [chunk('收到'), stop('收到')]);
    assert.equal((await terminal((await send(fillers[0])).turnId)).turn.state, 'COMPLETED');
    await plan(models[0], [{http_status: 413}]);
    await plan(models[0], [chunk('较早记录'), stop('较早记录')]);
    await plan(models[0], [{http_status: 413}]);
    const overflow = await send('触发两次提供方超窗');
    assert.equal((await terminal(overflow.turnId)).turn.reason, 'CONTEXT_FULL');
    assert.deepEqual(savedCalls(overflow.turnId), ['INITIAL', 'SUMMARY', 'RETRY']);
    await setupRuntime(models[0], false);
    const oversizeChat = await openChat();
    const tooLarge = await send('超'.repeat(6200));
    assert.equal((await terminal(tooLarge.turnId)).turn.reason, 'CONTEXT_FULL');
    assert.equal(savedCalls(tooLarge.turnId).join(''), '');
    assert.equal((await history(oversizeChat)).messages.find(message => message.id === tooLarge.messageId).text.length, 6200);
    await setupRuntime(models[0], true);
    console.log(`PASS measured summary spend fences next request, invalid source discarded, bounded provider overflow chat=${chat} budget=${accounted.turnId} revoked=${conflict.turnId} overflowChat=${overflowChat}`);
}

async function crashRecovery() {
    const chat = await openChat();
    const partial = `进程退出前 ${tag}`;
    const gate = `lost-reservation-${tag}`;
    await fixtureControl({action: 'reservation', gate});
    const reservation = {hour: 15, capacity: 8};
    const fact = '练习项目是纸艺' + tag;
    const memory = {statement:fact, quote:fact, sourceId:null};
    await plan(models[0], [chunk(partial), toolsReply(proposal('memory-before-crash', 'memory_save', memory),
        proposal('original-effect', 'reserve_room', reservation))]);
    const running = await send(`记住：${fact}。继续检查会议室。`);
    await reply(partial).waitFor();
    await until(async () => (await turn(running.turnId)).tools.some(tool => tool.state === 'DISPATCHED'), 'tool not dispatched');
    const queued = await send(`排队请求 ${tag}`, models[1], 'QUEUE');
    process.kill(Number(process.env.LINKMIND_REPLAY_BACKEND_PID), 'SIGKILL');
    restarted = spawn(`${process.env.JAVA_HOME}/bin/java`, ['-jar', process.env.LINKMIND_REPLAY_BACKEND_JAR], {
        env: {...process.env, SPRING_PROFILES_ACTIVE: 'replay', LINKMIND_HTTP_PORT: process.env.LINKMIND_REPLAY_BACKEND_PORT,
            LINKMIND_WEB_ORIGIN: web}, stdio: 'ignore',
    });
    await until(async () => (await fetch(web + '/api/health').catch(() => null))?.ok, 'restarted backend not reachable', 20_000);
    // In-memory sessions end when their process exits. The normal sign-in recreates the same trusted owner.
    await login();
    await page.goto(`${web}/?chat=${chat}`);
    const interrupted = await terminal(running.turnId);
    assert.equal(interrupted.turn.state, 'INTERRUPTED');
    assert.equal(interrupted.replies[0].text, partial);
    assert.deepEqual(savedCalls(running.turnId), ['INITIAL']);
    const originalWrite = interrupted.tools.find(tool => tool.tool === 'memory_save');
    const originalReservation = interrupted.tools.find(tool => tool.tool === 'reserve_room');
    assert.equal(originalReservation.state, 'UNKNOWN');
    assert.equal(originalWrite.state, 'SUCCEEDED');
    await release(gate);
    assert.equal((await terminal(queued.turnId)).turn.state, 'COMPLETED');
    await plan(models[0], [toolsReply(proposal('new-memory-call-id', 'memory_save', memory),
        proposal('new-model-call-id', 'reserve_room', reservation))]);
    await plan(models[0], [chunk('派发结果需要核对。'), stop('派发结果需要核对。')]);
    const second = await context.newPage();
    await second.goto(page.url());
    let bothRequests;
    const pair = new Promise(resolve => { bothRequests = resolve; });
    let pendingCount = 0;
    await context.route('**/api/turns/*/resume', async route => {
        if (++pendingCount === 2) bothRequests();
        await pair;
        await route.continue();
    });
    const from = view => view.waitForResponse(response => response.url().endsWith('/resume')).then(response => read(response, 202));
    await page.locator('.message-block').filter({hasText: partial}).getByRole('button', {name:'恢复本轮'}).waitFor();
    const resumed = Promise.all([from(page), from(second)]);
    await Promise.all([page.getByRole('button', {name: '恢复本轮'}).click(), second.getByRole('button', {name: '恢复本轮'}).click()]);
    const replies = await resumed;
    await context.unroute('**/api/turns/*/resume');
    assert.equal(replies[0].turnId, replies[1].turnId);
    assert.equal(query(`SELECT count(*) FROM conversation_recovery_request WHERE successor_turn_id='${replies[0].turnId}'`), '2');
    const recovery = await terminal(replies[0].turnId);
    assert.equal(recovery.turn.resumedFrom, running.turnId);
    assert.equal(recovery.tools.find(tool => tool.tool === 'reserve_room')?.reason, 'TOOL_ALREADY_DISPATCHED');
    assert.equal(recovery.tools.find(tool => tool.tool === 'memory_save')?.receipt?.originalOperationId, originalWrite.operationId);
    assert.equal(query(`SELECT count(*) FROM memory_evidence WHERE source_id='${running.messageId}'`), '1');
    const nextFact = '现在改为陶艺' + tag;
    await plan(models[0], [toolsReply(proposal('later-correction', 'memory_revise', {itemId:originalWrite.receipt.itemId,
        expectedRevision:1, statement:nextFact, quote:nextFact, sourceId:null}))]);
    await plan(models[0], [chunk('已更新。'), stop('已更新。')]);
    const revised = await terminal((await send(nextFact)).turnId);
    assert.equal(revised.tools[0].receipt.revision, 2);
    const fixtureEffects = await fetch(fixture + '/control/records', {headers: auth}).then(response => response.json());
    assert.equal(fixtureEffects.filter(item => item.kind === 'room_reservation'
        && item.request.operationId === originalReservation.operationId).length, 1);
    await second.close();
    console.log(`PASS killed worker after committed memory save, recovered original receipt with new call ID, new correction published, unknown room effect preserved chat=${chat} original=${running.turnId} successor=${replies[0].turnId}`);
}

async function budgetAndSettings() {
    await openChat();
    await page.setViewportSize({width: 390, height: 844});
    const names = page.getByRole('dialog', {name: '设置', exact: true});
    await (await conversationActions(page)).getByRole('menuitem', {name: '执行设置'}).click();
    const {ceilings} = await settings(models[0]);
    await names.getByText('外部会话每轮最多 ' + ceilings.EXTERNAL.steps + ' 步', {exact: false}).waitFor();
    await names.getByLabel('最多决策步数').fill('2');
    assert(await names.evaluate(node => node.scrollWidth <= node.clientWidth));
    await names.getByRole('button', {name: '保存设置'}).click();
    await names.getByText('已保存，将在新轮次生效。').waitFor();
    const saved = await settings(models[0]);
    assert.equal(saved.budget.maxSteps, 2);
    const invalid = await page.request.put(`${web}/api/conversation-settings?${new URLSearchParams(models[0])}`, {
        headers, data: {budget: {...saved.budget, maxSteps: 1001}},
    });
    assert.equal(invalid.status(), 400);
    assert.equal((await settings(models[1])).budget.maxSteps, 2);
    await names.getByRole('button', {name: '恢复部署默认预算'}).click();
    await names.getByText('已恢复部署默认预算。').waitFor();
    await names.getByRole('button', {name: '关闭'}).click();
    assert.equal((await settings(models[0])).budget.maxSteps, 8);
    await page.setViewportSize({width: 1100, height: 840});
    const base = (await settings(models[0])).budget;
    await settings(models[0], {budget: {...base, maxSteps: 2}});
    const partial = '配置快照回放';
    await plan(models[0], [chunk(partial), {gate: 'settings-change', ...stop(partial)}]);
    const active = await send('开始执行配置快照回放');
    await until(async () => {
        const snapshot = await turn(active.turnId);
        assert.ok(['QUEUED', 'RUNNING'].includes(snapshot.turn.state), JSON.stringify(snapshot.turn));
        return reply(partial).isVisible();
    }, 'Show the first part of the reply while the settings snapshot is active');
    await settings(models[0], {budget: {...base, maxSteps: 1}});
    const follow = await send('继续处理这条跟进', models[0], 'STEER');
    assert.equal(follow.turnId, active.turnId);
    await plan(models[0], [chunk('按当轮快照继续。'), stop('按当轮快照继续。')]);
    await release('settings-change');
    assert.equal((await terminal(active.turnId)).turn.state, 'COMPLETED');
    assert.deepEqual(savedCalls(active.turnId), ['INITIAL', 'FOLLOW_UP']);
    assert.equal(query(`SELECT configuration->>'maxSteps' FROM conversation_turn WHERE id='${active.turnId}'`), '2');
    const next = await send('下一轮使用更新后的设置');
    assert.equal(query(`SELECT configuration->>'maxSteps' FROM conversation_turn WHERE id='${next.turnId}'`), '1');
    await terminal(next.turnId);
    await settings(models[0], {resetBudget: true});
    console.log(`PASS 390px settings, validation and reset, in-flight and next-turn snapshots active=${active.turnId} next=${next.turnId}`);
}

try {
    await login();
    if (live && measuring) {
        await streamLive();
    } else if (live) {
        await compact();
    } else if (!live && process.env.LINKMIND_REPLAY_CASE === 'recovery') {
        await crashRecovery();
    } else if (process.env.LINKMIND_REPLAY_CASE === 'compact') {
        await compact();
        await failureScenarios();
    } else if (process.env.LINKMIND_REPLAY_CASE === 'model-defaults') {
        await modelDefaults();
    } else if (measuring) {
        await streamCleanup();
    } else {
        await budgetAndSettings();
        await stopAcrossPages();
        await stopRetryAndFinishRace();
        await stopBetweenTools();
        await streamCleanup();
        await compact();
        await failureScenarios();
        await crashRecovery();
    }
} finally {
    if (restarted) restarted.kill();
    await browser.close();
}
