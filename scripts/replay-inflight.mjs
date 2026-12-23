import {openMain} from './replay-entry.mjs';
import {openModelControl, selectChatEffort, selectChatModel} from './replay-workspace-controls.mjs';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import {createRequire} from 'node:module';
import {setTimeout as pause} from 'node:timers/promises';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const live = process.argv[2] === '--inflight-live';
const web = process.env.LINKMIND_REPLAY_WEB;
const fixture = process.env.LINKMIND_REPLAY_FIXTURE;
const headers = {origin: web};
const controlHeaders = {
    authorization: `Bearer ${process.env.LINKMIND_REPLAY_CONTROL_KEY}`, 'content-type': 'application/json',
};
const models = [
    {provider: 'OpenAI', model: process.env.LINKMIND_MODEL_ID},
    {provider: 'DeepSeek', model: process.env.LINKMIND_ALT_MODEL_ID},
];
const timeout = live ? 120_000 : 10_000;
const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {});

async function waitFor(check, description) {
    const deadline = Date.now() + timeout;
    while (Date.now() < deadline) {
        const result = await check();
        if (result) return result;
        await pause(120);
    }
    assert.fail(description);
}

async function body(response, status = 200) {
    assert.equal(response.status(), status, await response.text());
    return response.json();
}

async function control(action) {
    if (live) return;
    assert.equal((await fetch(fixture + '/control', {method: 'POST', headers: controlHeaders, body: JSON.stringify(action)})).status, 200);
}

async function envelopes(model) {
    const stored = live
        ? (await readFile(process.env.LINKMIND_MODEL_TRACE, 'utf8')).trim().split('\n').filter(Boolean).map(line => JSON.parse(line))
        : (await (await fetch(fixture + '/control/records', {headers: controlHeaders})).json())
            .filter(row => row.kind === 'model').map(row => row.request);
    return stored.filter(row => row.model === model.model);
}

async function requests(model) {
    return (await envelopes(model)).map(row => row.messages ?? row.input);
}

const users = input => input.filter(item => item.role === 'user').map(item => item.content);
const only = (marker, rows) => rows.filter(row => users(row).at(-1)?.includes(marker));
const reply = page => page.locator('article.assistant .message-text');
const tag = () => randomUUID().slice(0, 12);

function answer(model, text) {
    if (model.provider === 'DeepSeek') {
        return [{text}, {finish: 'stop'}, {usage: {prompt_tokens: 12, completion_tokens: 4}}, {done: true}];
    }
    return [
        {event: {type: 'response.output_text.delta', delta: text}},
        {event: {type: 'response.completed', response: {status: 'completed',
            output: [{type: 'message', role: 'assistant', content: [{type: 'output_text', text}]}],
            usage: {input_tokens: 12, output_tokens: 4}}}},
    ];
}

async function rules(model, marker, actions, exclude = []) {
    await control({action: 'match', model: model.model, include: [marker], exclude, actions});
}
const release = gate => control({action: 'release', gate});

async function open(model, useMain = false, width = 1200) {
    const page = await browser.newPage({viewport: {width, height: 900}});
    await page.goto(web);
    await page.getByLabel('用户名', {exact: true}).fill(live ? 'model-check-a' : 'replay-a');
    await page.getByLabel('密码', {exact: true}).fill(process.env.LINKMIND_REPLAY_PASSWORD_A);
    await page.getByRole('button', {name: '登录', exact: true}).click();
    await page.locator('#chat-title').waitFor();
    if (width <= 1000) await page.getByRole('button', {name: '会话列表'}).click();
    if (useMain) await openMain(page);
    else {
        const before = page.url();
        await page.getByRole('button', {name: /新建对话/}).click();
        await page.waitForURL(url => url.href !== before && url.searchParams.has('chat'));
        assert.equal((await body(await page.request.get(path(page, 'messages')))).conversation.entry, 'CHAT');
    }
    await selectChatModel(page, model.provider, model.model);
    return page;
}

function path(page, suffix) {
    return `${web}/api/conversations/${new URL(page.url()).searchParams.get('chat')}/${suffix}`;
}
const history = page => page.request.get(path(page, 'messages')).then(body);
const view = (page, id) => page.request.get(`${web}/api/turns/${id}`).then(body);

async function interruptAndSend(page) {
    await page.getByRole('button', {name: '更多发送方式'}).click();
    await page.getByRole('menuitem', {name: '打断后发送'}).click();
}

async function send(page, text, mode = '发送', key) {
    await page.getByLabel('消息', {exact: true}).fill(text);
    // The server may already be running while the browser is still displaying QUEUED.
    if (mode !== '发送') await page.getByRole('button', {name: '更多发送方式'}).waitFor({timeout});
    const sent = page.waitForResponse(response => response.url() === path(page, 'turns') && response.request().method() === 'POST');
    if (mode === '打断后发送') await interruptAndSend(page);
    else await page.locator('#message').press(key ?? (mode === '排队发送' ? 'ControlOrMeta+Enter' : 'Enter'));
    const response = await sent;
    return {receipt: await body(response, 202), input: response.request().postDataJSON()};
}

async function repeat(page, operation) {
    const response = await page.request.post(path(page, 'turns'), {headers, data: operation.input});
    assert.deepEqual(await body(response, 202), operation.receipt);
}

async function state(page, id, value) {
    return waitFor(async () => {
        const current = await view(page, id);
        return current.turn.state === value && current;
    }, `Turn ${id} must be ${value}`);
}

async function startLong(page, model, marker, gate) {
    const first = `旧前缀 ${marker}`;
    const late = `旧尾段 ${marker}`;
    const full = answer(model, first);
    const actions = [full[0], {gate}, answer(model, late)[0], ...answer(model, first + late).slice(1)];
    await rules(model, marker, actions);
    const input = live
        ? `做逐行抄写测试。直接输出 120 行。每行只写 ${marker} 和从 001 开始的递增行号。不用工具。`
        : marker;
    const sent = await send(page, input);
    const prefix = reply(page).getByText(live ? marker : first, {exact: !live}).last();
    await waitFor(async () => {
        const current = await view(page, sent.receipt.turnId);
        assert(!['FAILED', 'CANCELLED', 'INTERRUPTED'].includes(current.turn.state),
            `Long output ended before the operation: ${current.turn.reason}`);
        return current.turn.state === 'RUNNING' && await prefix.isVisible();
    }, 'Long output must become visible while still running');
    return {...sent.receipt, first, late};
}

async function composerPreferences(model) {
    const page = await open(model);
    const initial = tag(), queued = tag(), correction = tag();
    try {
        await page.locator('.settings-entry').click();
        await page.getByLabel('生成时追加消息').selectOption('QUEUE');
        await page.getByLabel('发送快捷键').selectOption('multiline');
        await page.keyboard.press('Escape');
        await page.reload();
        await selectChatModel(page, model.provider, model.model);
        const old = await startLong(page, model, initial, initial);
        const editor = page.locator('#message');
        assert(await editor.evaluate(element => element === document.activeElement));
        assert.match(await page.locator('.composer-keys').innerText(), /Enter 排队发送.*Shift\+Enter 当轮改向/);
        await editor.fill(queued);
        await editor.press('Shift+Enter');
        await editor.press('Enter');
        assert.equal(await editor.inputValue(), queued + '\n\n');
        await rules(model, queued, answer(model, queued));
        const next = await send(page, queued + '\n第二行', '排队发送', 'ControlOrMeta+Enter');
        assert.equal(next.input.delivery, 'QUEUE');
        await rules(model, correction, answer(model, correction));
        const steer = await send(page, correction, '当轮改向', 'ControlOrMeta+Shift+Enter');
        assert.equal(steer.input.delivery, 'STEER');
        assert.equal(steer.input.targetTurnId, old.turnId);
        await state(page, old.turnId, 'COMPLETED');
        await state(page, next.receipt.turnId, 'COMPLETED');
        await release(initial);
        const marker = tag();
        const stop = await startLong(page, model, marker, marker);
        await editor.fill('保留草稿');
        await editor.press('Escape');
        await state(page, stop.turnId, 'CANCELLED');
        assert.equal(await editor.inputValue(), '保留草稿');
        await release(marker);
        console.log('PASS persisted follow-up preference, multiline shortcut inversion and Escape with draft');
    } finally {
        await page.close();
    }
}

async function steerAndQueue(model, useMain) {
    const page = await open(model, useMain);
    const initial = tag(), correction = tag(), queued = tag(), edited = tag(), promoted = tag(), removed = tag();
    const token = tag();
    try {
        const old = await startLong(page, model, initial, initial);
        const defer = await send(page, live ? `只回复 ${queued}` : queued, '排队发送');
        assert.notEqual(defer.receipt.turnId, old.turnId);
        assert.equal((await view(page, defer.receipt.turnId)).turn.state, 'QUEUED');
        let wanted = [queued];
        let firstQueued = defer.receipt.turnId;
        if (!live) {
            const ahead = await send(page, promoted, '排队发送');
            const gone = await send(page, removed, '排队发送');
            const list = page.getByRole('region', {name: '待发送队列'});
            const entry = id => list.locator(`[data-queue-message-id="${id}"]`);
            await entry(defer.receipt.messageId).getByRole('button', {name: '编辑', exact: true}).click();
            await page.getByLabel('编辑排队消息').fill(edited);
            await entry(defer.receipt.messageId).getByRole('button', {name: '保存', exact: true}).click();
            await entry(defer.receipt.messageId).getByText(edited).waitFor();
            await entry(ahead.receipt.messageId).getByRole('button', {name: '上移', exact: true}).click();
            await waitFor(async () => (await history(page)).queue[0]?.messageId === ahead.receipt.messageId, 'Reordered queue');
            await entry(gone.receipt.messageId).getByRole('button', {name: '撤回', exact: true}).click();
            await entry(gone.receipt.messageId).waitFor({state: 'detached'});
            await repeat(page, defer);
            await repeat(page, gone);
            assert.equal((await view(page, gone.receipt.turnId)).turn.reason, 'QUEUE_WITHDRAWN');
            wanted = [promoted, edited];
            firstQueued = ahead.receipt.turnId;
        }
        const before = await requests(model);
        assert.equal(only(initial, before).length, 1);
        assert.equal(wanted.flatMap(marker => only(marker, before)).length, 0);

        await rules(model, correction, answer(model, token));
        const steer = await send(page, live ? `立即按改后的要求，只回复 ${correction}。不要再写笔记。` : correction, '当轮改向');
        assert.equal(steer.receipt.turnId, old.turnId);
        await repeat(page, steer);
        await reply(page).getByText(live ? correction : token, {exact: !live}).last().waitFor({timeout});
        const previous = await state(page, old.turnId, 'COMPLETED');
        assert(!previous.replies.some(message => message.text.includes(old.late)));
        await state(page, firstQueued, 'COMPLETED');
        await state(page, defer.receipt.turnId, 'COMPLETED');
        await release(initial);

        const rows = await requests(model);
        const changed = only(correction, rows);
        assert.equal(changed.length, 1);
        assert.equal(users(changed[0]).filter(text => text.includes(correction)).length, 1);
        assert(!users(changed[0]).some(text => wanted.some(marker => text.includes(marker))));
        assert.equal(only(initial, rows).length, 1);
        for (const marker of wanted) assert.equal(only(marker, rows).length, 1);
        if (!live) {
            assert.deepEqual(users(only(edited, rows)[0]).slice(-2), [promoted, edited]);
            assert.equal(rows.filter(request => users(request).includes(removed)).length, 0);
            const stale = await page.request.post(path(page, `queue/${defer.receipt.messageId}`),
                {headers, data: {action: 'EDIT', version: 0, text: 'too late'}});
            assert.equal(stale.status(), 409);
        }
        console.log(`PASS ${model.provider} ${useMain ? 'MAIN' : 'CHAT'} steer and FIFO/queue control ${old.turnId}`);
    } finally {
        await release(initial);
        await page.close();
    }
}

async function interrupt(model, useMain = false) {
    const mobile = !live && model.provider === 'OpenAI';
    const page = await open(model, useMain, mobile ? 390 : 1200);
    const initial = tag(), next = tag(), waiting = tag();
    try {
        const old = await startLong(page, model, initial, initial);
        await rules(model, next, answer(model, next));
        await rules(model, waiting, answer(model, waiting));
        const kept = live ? null : await send(page, waiting, '排队发送');
        await page.getByLabel('消息', {exact: true}).fill(live ? `新任务。只回复 ${next}。` : next);

        // Lose the browser acknowledgement after the server commits. Retry the very same operation twice.
        let first;
        const pattern = '**/api/conversations/*/turns';
        await page.route(pattern, async route => {
            const input = route.request().postDataJSON();
            const response = await route.fetch();
            first = {input, receipt: await body(response, 202)};
            await route.abort('connectionreset');
        });
        await interruptAndSend(page);
        await waitFor(() => first, 'Replacement did not commit');
        await page.unroute(pattern);
        assert.equal(first.input.targetTurnId, old.turnId);
        assert.notEqual(first.receipt.turnId, old.turnId);
        await Promise.all([repeat(page, first), repeat(page, first)]);
        const stopped = await state(page, old.turnId, 'CANCELLED');
        const prefix = stopped.replies.map(message => message.text).join('');
        assert(prefix.includes(live ? initial : old.first));
        if (!live) assert.equal(prefix, old.first);
        await state(page, first.receipt.turnId, 'COMPLETED');
        if (kept) await state(page, kept.receipt.turnId, 'COMPLETED');
        await release(initial);
        await page.reload();
        await reply(page).getByText(live ? initial : old.first, {exact: !live}).first().waitFor({timeout});
        await reply(page).getByText(next, {exact: !live}).last().waitFor({timeout});
        const rows = await requests(model);
        const replacement = only(next, rows);
        assert.equal(replacement.length, 1);
        assert(replacement[0].some(item => item.role === 'assistant' && item.content.includes(prefix)));
        assert.equal(only(initial, rows).length, 1);
        if (kept) {
            assert.equal(only(waiting, rows).length, 1);
            assert(users(replacement[0]).includes(waiting));
        }
        if (mobile) assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 390);
        console.log(`PASS ${model.provider} ${useMain ? 'MAIN' : 'CHAT'} lost acknowledgement, exact target, preserved prefix and single replacement ${first.receipt.turnId}`);
    } finally {
        await release(initial);
        await page.close();
    }
}

async function steerDuringTool(model) {
    const page = await open(model);
    const initial = tag(), correction = tag(), queued = tag(), callId = `call_${tag()}`;
    try {
        await control({action: 'tool', gate: initial});
        await rules(model, initial, [{event: {type: 'response.completed', response: {
            status: 'completed', output: [{type: 'function_call', id: `fc_${callId}`, call_id: callId,
                name: 'lookup_rooms', arguments: '{"hour":15,"capacity":8}', status: 'completed'}],
            usage: {input_tokens: 12, output_tokens: 4},
        }}}]);
        await rules(model, correction, answer(model, correction));
        const first = (await send(page, initial)).receipt;
        await waitFor(async () => (await view(page, first.turnId)).tools[0]?.state === 'DISPATCHED', 'Tool must be waiting');
        const later = (await send(page, queued, '排队发送')).receipt;
        const steer = await send(page, correction, '当轮改向');
        assert.equal(steer.receipt.turnId, first.turnId);
        assert.equal((await view(page, first.turnId)).tools[0].state, 'DISPATCHED');
        assert.equal(only(correction, await requests(model)).length, 0);
        await release(initial);
        assert.equal((await state(page, first.turnId, 'COMPLETED')).tools[0].state, 'SUCCEEDED');
        await state(page, later.turnId, 'COMPLETED');
        const continued = only(correction, await requests(model));
        assert.equal(continued.length, 1);
        assert.equal(continued[0].filter(item => item.type === 'function_call_output' && item.call_id === callId).length, 1);
        assert(!users(continued[0]).includes(queued));
        console.log('PASS explicit steer waits for dispatched tool and carries its receipt once');
    } finally {
        await release(initial);
        await page.close();
    }
}

function thinking(model, text) {
    if (model.provider === 'DeepSeek') return {
        event: {choices: [{index: 0, delta: {reasoning_content: text}, finish_reason: null}]},
    };
    return {event: {type: 'response.reasoning_summary_text.delta', item_id: 'rs_fixture', summary_index: 0, delta: text}};
}

async function thinkingDelivery(model) {
    const page = await open(model, false, 390);
    const initial = tag(), corrected = tag(), moved = tag(), stop = tag(), next = tag();
    const visible = '思考-预览-' + initial;
    try {
        if (model.provider === 'DeepSeek') {
            const popup = await openModelControl(page);
            assert.equal(await popup.locator('[data-effort="medium"]').count(), 0);
            await page.keyboard.press('Escape');
        }
        await selectChatEffort(page, 'high');
        await rules(model, initial, [thinking(model, visible), {gate: initial}, ...answer(model, '旧正文')], [moved, corrected]);
        await rules(model, moved, [thinking(model, '改向后的思考'), {gate: moved}, ...answer(model, '已改向')], [corrected]);
        await rules(model, corrected, answer(model, '已采用最新要求'));
        await rules(model, stop, [thinking(model, '停止前的思考'), {gate: stop}, ...answer(model, '迟到的正文')]);
        await rules(model, next, answer(model, '后继回复'));
        const original = await send(page, initial);
        const thought = page.locator('[data-reasoning-call]').first();
        await thought.getByText('正在思考', {exact: true}).waitFor();
        assert.equal(await reply(page).count(), 0);
        await page.reload();
        await thought.getByText('正在思考', {exact: true}).waitFor();
        await thought.locator('summary').click();
        const snapshot = await view(page, original.receipt.turnId);
        assert.equal(snapshot.turn.reasoningEffort, 'high');
        assert.equal(snapshot.reasoning.length, 1);
        await thought.getByText(visible, {exact: true}).waitFor();

        await selectChatEffort(page, 'low');
        const queued = await send(page, moved, '排队发送');
        assert.equal((await view(page, queued.receipt.turnId)).turn.reasoningEffort, 'low');
        assert.equal(only(moved, await requests(model)).length, 0);
        await page.locator(`[data-queue-message-id="${queued.receipt.messageId}"]`)
            .getByRole('button', {name: '转为当轮改向'}).click();
        await waitFor(async () => (await view(page, original.receipt.turnId)).reasoning.some(part => part.call > 1),
            'Promoted input reaches the same turn');
        await page.locator('[data-reasoning-call]').getByText('思考 · 已改向', {exact: true}).waitFor();
        const direct = await send(page, corrected, '当轮改向');
        assert.equal(direct.receipt.turnId, original.receipt.turnId);
        await state(page, original.receipt.turnId, 'COMPLETED');
        const calls = (await envelopes(model)).filter(row => users(row.input ?? row.messages).some(value => value.includes(initial)));
        const effortOf = row => row.reasoning?.effort ?? row.reasoning_effort;
        assert.equal(calls.length, 3);
        assert(calls.every(row => effortOf(row) === 'high'));
        assert.equal((await history(page)).messages.filter(message => message.id === queued.receipt.messageId).length, 1);

        await selectChatEffort(page, 'high');
        const old = await send(page, stop);
        await page.locator(`[data-reasoning-call^="${old.receipt.turnId}:"]`).getByText('正在思考').waitFor();
        await selectChatEffort(page, model.provider === 'DeepSeek' ? 'none' : 'low');
        const successor = await send(page, next, '打断后发送');
        assert.notEqual(successor.receipt.turnId, old.receipt.turnId);
        assert.equal((await state(page, old.receipt.turnId, 'CANCELLED')).replies.every(message => !message.text), true);
        assert.equal((await state(page, successor.receipt.turnId, 'COMPLETED')).turn.reasoningEffort,
            model.provider === 'DeepSeek' ? 'none' : 'low');
        await repeat(page, successor);
        const sent = (await envelopes(model)).filter(row => users(row.input ?? row.messages).at(-1)?.includes(next));
        assert.equal(sent.length, 1);
        if (model.provider === 'DeepSeek') assert.equal(sent[0].thinking.type, 'disabled');
        else assert.equal(sent[0].reasoning.effort, 'low');

        const invalid = await page.request.post(path(page, 'turns'), {headers, data: {
            provider: model.provider, model: model.model, clientMessageId: randomUUID(),
            text: 'invalid effort ' + next, reasoningEffort: 'invalid',
        }});
        assert.equal(invalid.status(), 400);
        const limited = 'output-limit-' + tag();
        const exhausted = model.provider === 'DeepSeek' ? [{finish: 'length'}, {done: true}]
            : [{event: {type: 'response.incomplete', response: {status: 'incomplete',
                incomplete_details: {reason: 'max_output_tokens'}}}}];
        await rules(model, limited, [thinking(model, '只有思考时达到限制'), ...exhausted]);
        await selectChatEffort(page, 'high');
        const limitedTurn = await send(page, limited);
        assert.equal((await state(page, limitedTurn.receipt.turnId, 'FAILED')).turn.reason, 'OUTPUT_TRUNCATED');
        await page.getByRole('button', {name: '调整强度并重试', exact: true}).click();
        assert.equal(await page.getByLabel('消息', {exact: true}).inputValue(), limited);
        assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
        console.log(`PASS ${model.provider} reasoning stream, reload, effort snapshot, queue promotion, steer, interrupt and output limit before answer`);
    } finally {
        await release(initial);
        await release(moved);
        await release(stop);
        await page.close();
    }
}

async function nativeThinking(model) {
    for (const kind of ['native-tool', 'native-drop']) {
        const page = await open(model);
        const initial = kind + tag();
        const correction = tag();
        try {
            const first = await send(page, initial);
            await page.locator(`[data-reasoning-call^="${first.receipt.turnId}:"]`).getByText('正在思考').waitFor();
            const second = await send(page, correction, '当轮改向');
            assert.equal(first.receipt.turnId, second.receipt.turnId);
            const result = await state(page, first.receipt.turnId, kind === 'native-drop' ? 'FAILED' : 'COMPLETED');
            const raw = await (await fetch(fixture + '/control/records', {headers: controlHeaders})).json();
            const deliveries = raw.filter(row => row.kind === 'socket_steer'
                && row.request.input.some(input => input.content === correction));
            assert.equal(deliveries.length, 1);
            assert.equal(only(correction, await requests(model)).length, 0);
            if (kind === 'native-drop') {
                assert.equal(result.turn.reason, 'MODEL_STEER_UNCERTAIN');
                assert.equal((await history(page)).messages.find(message => message.id === second.receipt.messageId).modelStep, null);
                await page.getByText('送达待核对', {exact: true}).waitFor();
                const next = '另发一轮-' + tag();
                const deepSeek = models[1];
                await selectChatModel(page, deepSeek.provider, deepSeek.model);
                await rules(deepSeek, next, answer(deepSeek, '新轮正常结束'));
                const followUp = await send(page, next);
                await state(page, followUp.receipt.turnId, 'COMPLETED');
                const [routed] = only(next, await requests(deepSeek));
                assert(routed);
                assert(!users(routed).includes(correction));
            } else {
                const sent = raw.find(row => row.kind === 'socket_required_input').request;
                assert.deepEqual(sent.input.map(input => [input.type, input.call_id, JSON.parse(input.output).reason]),
                    [['function_call_output', 'call_stale', 'NEW_INPUT']]);
                assert.equal(result.tools.length, 0);
                assert(result.replies.some(reply => reply.text === correction));
            }
            console.log(`PASS native steering ${kind} ${first.receipt.turnId}`);
        } finally {
            await page.close();
        }
    }
}

// Read the private material through HTTP, then switch this same conversation
// to the socket route. The original socket receives an authorized reply in its history.
async function nativeMemoryRevocation(model) {
    const httpModel=models[1];
    async function tool(page, text, name, args, response) {
        const id=tag();
        await control({action:'plan',model:httpModel.model,actions:[
            {event:{choices:[{delta:{tool_calls:[{index:0,id,type:'function',function:{name,arguments:JSON.stringify(args)}}]},
                finish_reason:'tool_calls'}]}},{done:true}]});
        await control({action:'plan',model:httpModel.model,actions:answer(httpModel,response)});
        return state(page,(await send(page,text)).receipt.turnId,'COMPLETED');
    }
    const records=async ()=>(await fetch(fixture+'/control/records',{headers:controlHeaders})).json();
    for(const pending of [false,true]){
        const source=await open(httpModel);
        const page=await open(httpModel);
        const identifier=tag();
        const secret='墨竹'+identifier;
        const mode=(pending?'native-tool-memory-pending-':'native-memory-before-')+identifier;
        const change='clean-retry-'+identifier;
        try {
            const saved=await tool(source,secret,'memory_save',{statement:secret,quote:secret,sourceId:null},'已记住。');
            const itemId=saved.tools[0].receipt.itemId;
            await tool(page,'找回原先的名字。','memory_get',{itemId},secret);
            await selectChatModel(page, model.provider, model.model);
            const first=await send(page,mode);
            await waitFor(async()=>(await records()).some(r=>r.kind==='socket_create' &&
                r.request.input.at(-1)?.content===mode && JSON.stringify(r.request).includes(secret)), 'initial socket contains authorized material');
            const checkpoint=(await records()).length;
            if(pending) {
                await send(page,change,'当轮改向');
                await waitFor(async()=>(await records()).slice(checkpoint).some(r=>r.kind==='socket_steer'),'steer delivered before grant change');
            }
            await tool(source,'忘掉刚才的名字。','memory_forget',{itemId},'已停用。');
            if(pending) await release(mode);
            else await send(page,change,'当轮改向');
            await state(page,first.receipt.turnId,'COMPLETED');
            const after=(await records()).slice(checkpoint);
            assert.equal(after.filter(r=>r.kind==='socket_steer').length,pending?1:0);
            assert(!after.some(r=>r.kind==='socket_required_input'));
            const rebuilt=after.find(r=>r.kind==='socket_create' && r.request.input.at(-1)?.content===change);
            assert(rebuilt && !rebuilt.request.previous_response_id && !JSON.stringify(rebuilt.request).includes(secret));
            console.log('PASS memory revocation before',pending?'pending tool frame':'steer frame','rebuilt clean socket request',first.receipt.turnId);
        } finally {
            if(pending) await release(mode);
            await source.close();
            await page.close();
        }
    }
}

async function liveEfforts(model) {
    const page = await open(model, true, 390);
    try {
        for (const choice of ['', 'none', 'max']) {
            await selectChatEffort(page, choice);
            const marker = tag();
            const {receipt} = await send(page, `请只回复校验编号 ${marker}，不用工具。`);
            const result = await state(page, receipt.turnId, 'COMPLETED');
            assert(result.replies.some(reply => reply.text.includes(marker)));
            const calls = (await envelopes(model)).filter(row => only(marker, [row.messages ?? row.input]).length);
            assert.equal(calls.length, 1);
            if (model.provider === 'DeepSeek') {
                assert.equal(calls[0].thinking.type, choice === 'none' ? 'disabled' : 'enabled');
                assert.equal(calls[0].reasoning_effort, choice === 'max' ? 'max' : undefined);
            } else assert.equal(calls[0].reasoning?.effort, choice || undefined);
            console.log(`PASS LIVE EFFORT ${model.model} ${choice || 'default'} ${receipt.turnId}`);
        }
    } finally {
        await page.close();
    }
}

async function thinkingLive(model) {
    const page = await open(model, false, 390);
    const puzzle = mark => `计算一个组合计数题。一个 18×18 棋盘，每行和每列都恰好有两个被选中的格子。
在第 r 行第 c 列，若 (11*r + 7*c + r*c) mod 17 属于 {0,3,5,9,12} 则该格禁止选。
再限制被选中的格子不形成任何四个角全部选中的轴对齐矩形。求准确结果，认真推导并复核，不调用工具。
验收编号 ${mark}。`;
    const probe = async () => {
        await selectChatEffort(page, 'high');
        const {receipt} = await send(page, puzzle(tag()));
        const scope = page.locator(`[data-reasoning-call^="${receipt.turnId}:"]`);
        await waitFor(async () => {
            const status = await view(page, receipt.turnId);
            if (status.turn.state === 'QUEUED') return false;
            assert.equal(status.turn.state, 'RUNNING', status.turn.reason ?? 'Thinking probe ended too soon');
            return status.reasoning.some(part => !part.outcome) && await scope.getByText('正在思考', {exact: true}).count();
        }, 'Observe real thinking before any visible answer');
        assert(!(await view(page, receipt.turnId)).replies.some(item => item.text));
        return receipt;
    };
    try {
        const original = await probe();
        await selectChatEffort(page, 'low');
        const queue = await send(page, '跳过前一题，只回复这个新任务的编号 ' + tag(), '排队发送');
        assert.equal((await view(page, queue.receipt.turnId)).turn.state, 'QUEUED');
        const correction = tag();
        const corrected = await send(page, `改变当前任务。只回复 ${correction}，结束这次计算。`, '当轮改向');
        assert.equal(corrected.receipt.turnId, original.turnId);
        const final = await state(page, original.turnId, 'COMPLETED');
        assert(final.replies.some(message => message.text.includes(correction)));
        assert.equal(final.turn.reasoningEffort, 'high');
        assert.equal((await state(page, queue.receipt.turnId, 'COMPLETED')).turn.reasoningEffort, 'low');

        const old = await probe();
        await selectChatEffort(page, model.provider === 'DeepSeek' ? 'none' : 'low');
        const next = tag();
        const replacement = await send(page, `请只回复 ${next}`, '打断后发送');
        const stopped = await state(page, old.turnId, 'CANCELLED');
        assert(stopped.replies.every(message => !message.text));
        const after = await state(page, replacement.receipt.turnId, 'COMPLETED');
        assert(after.replies.some(message => message.text.includes(next)));
        assert.equal(after.turn.reasoningEffort, model.provider === 'DeepSeek' ? 'none' : 'low');
        console.log(`PASS LIVE THINKING ${model.provider} ${original.turnId} ${queue.receipt.turnId} ${old.turnId} ${after.turn.id}`);
    } finally {
        await page.close();
    }
}

try {
    if (!live && !process.env.LINKMIND_REPLAY_CASE) await composerPreferences(models[0]);
    if (process.env.LINKMIND_REPLAY_CASE === 'native-memory') await nativeMemoryRevocation(models[0]);
    if (process.env.LINKMIND_REPLAY_CASE === 'native-thinking') await nativeThinking(models[0]);
    for (const [index, model] of models.entries()) {
        if (['native-thinking','native-memory'].includes(process.env.LINKMIND_REPLAY_CASE)) break;
        if (live && process.env.LINKMIND_REPLAY_CASE === 'efforts') {
            await liveEfforts(model);
            continue;
        }
        if (live && process.env.LINKMIND_REPLAY_CASE === 'thinking') {
            await thinkingLive(model);
            continue;
        }

        if (!live && process.env.LINKMIND_REPLAY_CASE === 'thinking') {
            await thinkingDelivery(model);
            continue;
        }

        await steerAndQueue(model, !live && index === 1);
        await interrupt(model, !live && index === 1);
    }
    if (!live && !['thinking', 'native-thinking','native-memory'].includes(process.env.LINKMIND_REPLAY_CASE)) await steerDuringTool(models[0]);
} finally {
    await browser.close();
}
