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

async function requests(model) {
    const stored = live
        ? (await readFile(process.env.LINKMIND_MODEL_TRACE, 'utf8')).trim().split('\n').filter(Boolean).map(line => JSON.parse(line))
        : (await (await fetch(fixture + '/control/records', {headers: controlHeaders})).json())
            .filter(row => row.kind === 'model').map(row => row.request);
    return stored.filter(row => row.model === model.model).map(row => row.messages ?? row.input);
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
    await page.getByLabel('身份').fill(live ? 'model-check-a' : 'replay-a');
    await page.getByLabel('密码').fill(process.env.LINKMIND_REPLAY_PASSWORD_A);
    await page.getByRole('button', {name: '登录', exact: true}).click();
    if (width <= 640) await page.getByRole('button', {name: '会话列表'}).click();
    await page.getByRole('button', {name: '私人助手', exact: true}).waitFor();
    await page.getByRole('button', {name: useMain ? '私人助手' : /新建对话/, exact: useMain}).click();
    await page.waitForURL(url => url.searchParams.has('chat'));
    await page.getByLabel('模型', {exact: true}).selectOption({label: `${model.provider} · ${model.model}`});
    return page;
}

function path(page, suffix) {
    return `${web}/api/conversations/${new URL(page.url()).searchParams.get('chat')}/${suffix}`;
}
const history = page => page.request.get(path(page, 'messages')).then(body);
const view = (page, id) => page.request.get(`${web}/api/turns/${id}`).then(body);

async function send(page, text, mode = '发送') {
    await page.getByLabel('消息', {exact: true}).fill(text);
    const sent = page.waitForResponse(response => response.url() === path(page, 'turns') && response.request().method() === 'POST');
    await page.locator('form.composer').getByRole('button', {name: mode, exact: true}).click();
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
        await page.locator('form.composer').getByRole('button', {name: '打断后发送', exact: true}).click();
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

try {
    for (const [index, model] of models.entries()) {
        await steerAndQueue(model, !live && index === 1);
        await interrupt(model, !live && index === 1);
    }
    if (!live) await steerDuringTool(models[0]);
} finally {
    await browser.close();
}
