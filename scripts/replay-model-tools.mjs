import {sendChat, selectChatEffort, selectChatModel} from './replay-workspace-controls.mjs';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {mkdir, readFile} from 'node:fs/promises';
import {createRequire} from 'node:module';
import {setTimeout as delay} from 'node:timers/promises';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const memoryMode = ['--memory', '--memory-live'].includes(process.argv[2]);
const qualityMode = process.argv[2] === '--memory-quality-live';
const live = ['--live', '--memory-live', '--memory-quality-live'].includes(process.argv[2]);
const models = [
    {provider: 'OpenAI', model: process.env.LINKMIND_MODEL_ID, responses: true},
    {provider: 'DeepSeek', model: process.env.LINKMIND_ALT_MODEL_ID, responses: false},
];
const web = process.env.LINKMIND_REPLAY_WEB;
const fixture = process.env.LINKMIND_REPLAY_FIXTURE;
const origin = {origin: web};
const auth = {authorization: `Bearer ${process.env.LINKMIND_REPLAY_CONTROL_KEY}`};
const tag = randomUUID().slice(0, 8);
const namespace = process.env.LINKMIND_REPLAY_NAMESPACE;
const owner = (live ? 'model-check-' : 'replay-') + (namespace ? namespace + '-' : '') + 'a';
const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {});
const page = await browser.newPage({viewport: {width: 1100, height: 840}});

async function read(response, status = 200) {
    const data = await response.text();
    assert.equal(response.status(), status, data);
    return JSON.parse(data);
}

async function control(payload) {
    const response = await fetch(fixture + '/control', {
        method: 'POST', headers: {...auth, 'content-type': 'application/json'}, body: JSON.stringify(payload),
    });
    assert.equal(response.status, 200);
}

const plan = (model, actions) => control({action: 'plan', model: model.model, actions});
const release = gate => control({action: 'release', gate});

async function fixtureRecords() {
    const result = await fetch(fixture + '/control/records', {headers: auth});
    assert.equal(result.status, 200);
    return result.json();
}

async function until(fn, reason, timeout = live ? 115_000 : 9000) {
    const end = Date.now() + timeout;
    while (Date.now() < end) {
        const value = await fn();
        if (value) return value;
        await delay(110);
    }
    assert.fail(reason);
}

const textFor = input => typeof input.content === 'string' ? input.content : '';
const messagesFor = request => request.input ?? request.messages;
const hasText = (request, text) => messagesFor(request).some(input => textFor(input).includes(text));
const users = request => messagesFor(request).filter(input => input.role === 'user').map(textFor);
const outputFor = request => messagesFor(request).filter(input => input.type === 'function_call_output' || input.role === 'tool');
const callId = output => output.call_id ?? output.tool_call_id;
const payload = output => JSON.parse(output.output ?? output.content);

async function allRequests() {
    if (!live) return (await fixtureRecords()).filter(record => record.kind === 'model').map(record => record.request);
    const source = await readFile(process.env.LINKMIND_MODEL_TRACE, 'utf8').catch(error => { if (error.code !== 'ENOENT') throw error; return ''; });
    return source.trim().split('\n').filter(Boolean).map(line => JSON.parse(line));
}

async function login(account = owner, password = process.env.LINKMIND_REPLAY_PASSWORD_A) {
    await page.goto(web);
    await page.getByLabel('用户名', {exact: true}).fill(account);
    await page.getByLabel('密码', {exact: true}).fill(password);
    await page.getByRole('button', {name: '登录', exact: true}).click();
    await page.getByRole('button', {name: '私人助手', exact: true}).waitFor();
}

async function openChat(model) {
    const before = page.url();
    await page.getByRole('button', {name: /新建对话/}).click();
    await page.waitForURL(url => url.href !== before && url.searchParams.has('chat'));
    await choose(model);
    return new URL(page.url()).searchParams.get('chat');
}

async function choose(model) {
    await selectChatModel(page, model.provider, model.model);
    const effort = model.provider === 'OpenAI' ? process.env.LINKMIND_OPENAI_REASONING : process.env.LINKMIND_DEEPSEEK_REASONING;
    if (effort) await selectChatEffort(page, effort);
}

async function send(text, delivery) {
    const response = await sendChat(page, text, delivery);
    const receipt = await read(response, 202);
    return {receipt, input: response.request().postDataJSON()};
}

async function history(chat) {
    return read(await page.request.get(`${web}/api/conversations/${chat}/messages`));
}

async function turn(id) {
    return read(await page.request.get(`${web}/api/turns/${id}`));
}

// Inspect the exact model receipts only in the local test harness. The web API returns the display projection.
function withStoredMemoryEvidence(row) {
    const wanted = row.tools.filter(tool => tool.receipt && (['memory_search', 'memory_get', 'memory_list'].includes(tool.tool)
        || (tool.state === 'FAILED' && tool.tool.startsWith('memory_'))));
    if (!wanted.length) return row;
    const ids = wanted.map(tool => {
        assert.match(tool.operationId, /^[a-f0-9-]{36}$/);
        return `'${tool.operationId}'::uuid`;
    });
    const url = process.env.SPRING_DATASOURCE_URL;
    const schema = url ? new URL(url.replace(/^jdbc:/, '')).searchParams.get('currentSchema') ?? 'public' : 'public';
    assert.match(schema, /^[a-z][a-z0-9_]*$/);
    const receipts = JSON.parse(execFileSync('psql', ['-XAtw', '-v', 'ON_ERROR_STOP=1', '-h', '127.0.0.1',
        '-p', process.env.LINKMIND_DB_PORT || '5432', '-U', process.env.LINKMIND_DB_USER || process.env.USER,
        '-d', 'linkmind_demo', '-c', `SELECT jsonb_object_agg(operation_id, receipt)
            FROM ${schema}.conversation_tool_call WHERE operation_id IN (${ids.join(',')})`], {
        encoding: 'utf8', env: {...process.env, PGPASSWORD: process.env.LINKMIND_DB_PASSWORD || ''},
    }) || '{}') ?? {};
    return {...row, tools: row.tools.map(tool => receipts[tool.operationId]
        ? {...tool, receipt: receipts[tool.operationId]} : tool)};
}

async function terminal(id) {
    const result = await until(async () => {
        const row = await turn(id);
        const finished = ['COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'].includes(row.turn.state);
        return finished && row;
    }, `Turn ${id} did not finish`, (memoryMode || qualityMode) ? (live ? 1_860_000 : 65_000) : undefined);
    const scenario = process.env.LINKMIND_REPLAY_CASE;
    return (memoryMode || qualityMode) && !['memory-activity', 'memory-latency'].includes(scenario)
        ? withStoredMemoryEvidence(result) : result;
}

async function completed(id) {
    const row = await terminal(id);
    assert.equal(row.turn.state, 'COMPLETED', JSON.stringify({turn: row.turn, tools: row.tools}));
    return row;
}

function textReply(model, text) {
    if (!model.responses) return [{text}, {finish: 'stop'}, {usage: {completion_tokens: 4}}, {done: true}];
    return [
        {event: {type: 'response.output_text.delta', delta: text}},
        {event: {type: 'response.completed', response: {status: 'completed', usage: {output_tokens: 4}, output: [
            {type: 'message', role: 'assistant', content: [{type: 'output_text', text}]},
        ]}}},
    ];
}

function toolsReply(model, calls, {gate, truncated = false} = {}) {
    if (model.responses) {
        const output = calls.map(({id, name, args}) => ({
            type: 'function_call', call_id: id, id: `fc_${id}`, name, arguments: args, status: 'completed',
        }));
        const fragments = output.flatMap(item => [
            {event: {type: 'response.function_call_arguments.delta', item_id: item.id, delta: item.arguments.slice(0, 4)}},
            {event: {type: 'response.function_call_arguments.delta', item_id: item.id, delta: item.arguments.slice(4)}},
        ]);
        const terminal = truncated
            ? {type: 'response.incomplete', response: {status: 'incomplete', incomplete_details: {reason: 'max_output_tokens'}}}
            : {type: 'response.completed', response: {status: 'completed', output, usage: {output_tokens: 8}}};
        return [...fragments, {gate, event: terminal}].map(action => gate ? action : {event: action.event});
    }
    return [
        {event: {choices: [{delta: {reasoning_content: 'Private test reasoning.'}, finish_reason: null}]}},
        {event: {choices: [{delta: {tool_calls: calls.map(({id, name, args}, index) => ({
            index, id, type: 'function', function: {name, arguments: args.slice(0, 4)},
        }))}, finish_reason: null}]}},
        {event: {choices: [{delta: {tool_calls: calls.map(({args}, index) => ({
            index, function: {arguments: args.slice(4)},
        }))}, finish_reason: null}]}},
        {event: {choices: [{delta: {}, finish_reason: truncated ? 'length' : 'tool_calls'}]}},
        ...(gate ? [{gate, done: true}] : [{done: true}]),
    ];
}

const lookup = (id, hour) => ({id, name: 'lookup_rooms', args: JSON.stringify({hour, capacity: 8})});
const reserve = id => ({id, name: 'reserve_room', args: '{"hour":15,"capacity":8}'});
const statements = [
    '请查今天下午三点有没有能坐八个人的会议室。',
    '麻烦看看今天 15:00 有哪些会议室能容纳 8 位同事。',
];
// Live responses can describe the same capacity mismatch in different words.
const noRoomForEight = /(?:没有|无(?:符合|合适|满足|可用)|未(?:能)?(?:查到|查询到|找到|发现)|没(?:有)?(?:查到|找到)|不(?:符合|满足|足|够)|坐不下|(?:仅有|仅列出|只有).{0,35}(?:6|六))/su;

async function correction(primary, secondary, seats, series) {
    const chat = await openChat(primary);
    const initial = `[${tag}-${series}] ${statements[primary.responses ? 0 : 1]}`;
    const correctionText = primary.responses ? '时间改成今天下午四点。' : '原定时段推迟一小时，查 16:00。';
    const constrain = primary.responses ? '先把查询结果给我看，不需要预订。' : '只告诉我有哪些合适的，先不订。';
    const firstGate = `${tag}-first-${series}`;
    await control({action: 'tool', gate: firstGate});
    await control({action: 'tool', seats});
    if (!live) {
        await plan(primary, toolsReply(primary, [lookup('call_three', 15), reserve('call_old')]));
        await plan(primary, toolsReply(primary, [lookup('call_four', 16)]));
        await plan(primary, textReply(primary, seats === 8 ? '四点有能坐八人的会议室。' : '四点没有能坐八人的会议室。'));
    }
    const before = (await fixtureRecords()).length;
    const initialSend = await send(initial);
    const {turnId} = initialSend.receipt;
    try {
        await until(async () => (await fixtureRecords()).slice(before).find(record => record.kind === 'room_lookup'),
            'The initial request did not invoke the room tool');
        await page.getByText('正在查询会议室', {exact: true}).waitFor({timeout: 5000});
        const correctionSend = await send(correctionText, 'STEER');
        const constraintSend = await send(constrain, 'STEER');
        assert.equal(correctionSend.receipt.turnId, turnId);
        assert.equal(constraintSend.receipt.turnId, turnId);
        const repeated = await read(await page.request.post(`${web}/api/conversations/${chat}/turns`,
            {headers: origin, data: correctionSend.input}), 202);
        assert.deepEqual(repeated, correctionSend.receipt);
    } finally {
        await release(firstGate);
    }
    const completedRow = await completed(turnId);
    const trace = (await allRequests()).filter(request => hasText(request, initial) && request.model === primary.model);
    const continuation = trace.find(request => users(request).includes(constrain) && outputFor(request).length);
    assert(continuation, 'The correction and tool output must be in the same continuation');
    assert.deepEqual(users(continuation), [initial, correctionText, constrain]);
    const firstReceipt = outputFor(continuation).find(output => payload(output).receipt?.rooms?.[0]?.hour === 15);
    assert(firstReceipt && callId(firstReceipt));
    const firstCall = messagesFor(continuation).find(input => input.type === 'function_call' && input.call_id === callId(firstReceipt))
        ?? messagesFor(continuation).find(input => input.tool_calls?.some(call => call.id === callId(firstReceipt)));
    assert(firstCall, 'The first native tool proposal and receipt must be paired');
    if (!live) {
        assert.equal(trace.length, 3);
        assert.equal(payload(outputFor(continuation).find(output => callId(output) === 'call_old')).reason, 'NEW_INPUT');
    }
    if (!primary.responses) {
        const expectedThinking = process.env.LINKMIND_ALT_MODEL_THINKING === 'false' ? 'disabled' : 'enabled';
        assert.equal(trace[0].thinking.type, expectedThinking);
        if (!live) assert(firstCall.reasoning_content, 'Preserve reasoning fragments returned by the provider');
    }
    const after = (await fixtureRecords()).slice(before);
    assert.deepEqual(after.filter(record => record.kind === 'room_lookup').map(record => record.request.hour), [15, 16],
        completedRow.replies.map(reply => reply.text).join('\n'));
    assert.equal(after.filter(record => record.kind === 'room_reservation').length, 0);
    const four = completedRow.tools.find(tool => tool.receipt?.rooms?.[0]?.hour === 16).receipt.rooms[0];
    assert.equal(four.seats, seats);
    if (live) {
        const response = completedRow.replies.map(reply => reply.text).join('\n');
        if (seats === 8) assert(response.includes(four.name), 'The response must name the verified four o’clock room');
        else {
            assert.match(response, noRoomForEight);
            const earlierRoom = payload(firstReceipt).receipt.rooms[0].name;
            for (const mention of response.matchAll(new RegExp(earlierRoom, 'gu'))) {
                const preceding = response.slice(Math.max(0, mention.index - 90), mention.index);
                assert.match(preceding, /(?:15[:：]00|三点|3点)/u,
                    'Any mention of the original room must identify the original query time');
            }
        }
    }
    await page.reload();
    await page.getByText('会议室查询已完成', {exact: true}).first().waitFor();
    const reloaded = await history(chat);
    assert.deepEqual(reloaded.messages.filter(message => message.role === 'user').map(message => message.text),
        [initial, correctionText, constrain]);
    const follow = `[${tag}-switch-${series}] 沿用刚才已核实的四点回执，用一句话告诉我结果，不用再查询。`;
    await choose(secondary);
    if (!live) await plan(secondary, textReply(secondary, '按已保存的四点回执回答。'));
    const switched = (await send(follow)).receipt;
    assert.notEqual(switched.turnId, turnId);
    const joined = await completed(switched.turnId);
    const swapped = (await allRequests()).find(request => hasText(request, follow));
    assert.equal(swapped.model, secondary.model);
    const serialized = JSON.stringify(swapped);
    assert(serialized.includes(four.name));
    assert(!/reasoning_content|encrypted_content|call_three|call_four|call_old|previous_response_id/u.test(serialized));
    if (live && seats === 8) assert(joined.replies.some(reply => reply.text.includes(four.name)));
    if (live && seats < 8) assert.match(joined.replies.map(reply => reply.text).join(' '), noRoomForEight);
    console.log(`PASS ${primary.provider} corrected at tool boundary; switched to ${secondary.provider} chat=${chat} turn=${turnId}`);
    return {chat, initial, roomName: four.name, secondary,
        operationId: completedRow.tools.find(tool => tool.receipt?.rooms?.[0]?.hour === 16).operationId};
}

function fixtureSql(sql) {
    execFileSync('psql', ['-X', '-w', '-h', '127.0.0.1', '-p', process.env.LINKMIND_DB_PORT || '5432',
        '-U', process.env.LINKMIND_DB_USER || process.env.USER,
        '-d', 'linkmind_demo', '-v', 'ON_ERROR_STOP=1', '-c', sql], {
        env: {...process.env, PGPASSWORD: process.env.LINKMIND_DB_PASSWORD ?? ''}, stdio: 'pipe',
    });
}

function changeGrant(chat) {
    assert.match(chat, /^[a-f0-9-]{36}$/u);
    fixtureSql(`UPDATE conversation SET fixture_tools_allowed = false, fixture_tools_version = fixture_tools_version + 1
        WHERE id = '${chat}' AND owner_id = 'replay-a'`);
}

async function revokedAfterQueue({chat, initial, roomName, secondary, operationId}) {
    const primary = models.find(model => model !== secondary);
    await page.goto(`${web}/?chat=${chat}`);
    await choose(secondary);
    const block = `${tag}-revoke-block`;
    const before = `[${tag}-before-revoke] 再说明刚才的结果。`;
    const after = `[${tag}-after-revoke] 用之前结果回复。`;
    await plan(secondary, [{gate: block, ...textReply(secondary, roomName)[0]}, ...textReply(secondary, roomName).slice(1)]);
    const current = (await send(before)).receipt;
    await until(async () => (await allRequests()).find(request => hasText(request, before)), 'Blocking request was not sent');
    try {
        await choose(primary);
        await plan(primary, textReply(primary, '先前的查询结果已不可用。'));
        const queued = (await send(after, 'QUEUE')).receipt;
        assert.equal((await turn(queued.turnId)).turn.state, 'QUEUED');
        changeGrant(chat);
        await release(block);
        await completed(current.turnId);
        await completed(queued.turnId);
        const sent = (await allRequests()).find(request => hasText(request, after));
        assert(hasText(sent, initial));
        assert(!JSON.stringify(sent).includes(roomName));
        const declared = (sent.tools ?? []).map(tool => tool.name ?? tool.function?.name);
        assert(!declared.includes('lookup_rooms') && !declared.includes('reserve_room'));
        assert(declared.includes('memory_search'));
        const required = `[${tag}-required] 请用我选中的四点回执回复。`;
        await page.locator(`[data-operation-id="${operationId}"]`).getByRole('button', {name: '带入这条回执'}).click();
        const joined = await send(required);
        assert.equal(joined.input.requiredToolResult, operationId);
        assert.equal((await terminal(joined.receipt.turnId)).turn.reason, 'MATERIAL_UNAVAILABLE');
        assert(!(await allRequests()).some(request => hasText(request, required)));
        await page.getByRole('button', {name: '移除回执并编辑', exact: true}).click();
        assert.equal(await page.getByLabel('消息', {exact: true}).inputValue(), required);
    } finally {
        await release(block);
    }
    console.log('PASS revoked queued request excluded the receipt and derived assistant output');
}

async function errorsAndDedup() {
    for (const model of models) {
        const chat = await openChat(model);
        let before = (await fixtureRecords()).filter(row => row.kind === 'room_lookup').length;
        await plan(model, toolsReply(model, [lookup('call_truncated', 15)], {truncated: true}));
        let row = await terminal((await send(`[${tag}] ${model.provider} 截断回放`)).receipt.turnId);
        assert.equal(row.turn.reason, 'OUTPUT_TRUNCATED');
        assert.equal(row.tools.length, 0);
        assert.equal((await fixtureRecords()).filter(item => item.kind === 'room_lookup').length, before);

        await plan(model, toolsReply(model, [lookup('call_same', 15), lookup('call_second', 16)]));
        await plan(model, toolsReply(model, [lookup('call_same', 15)]));
        await plan(model, textReply(model, '同一调用使用原回执。'));
        const repeated = `[${tag}-repeat-${model.provider}] 批量回执。`;
        row = await completed((await send(repeated)).receipt.turnId);
        assert.equal(row.tools.length, 2);
        const requests = (await allRequests()).filter(request => hasText(request, repeated));
        assert.equal(requests.length, 3);
        assert.deepEqual(outputFor(requests[1]).map(callId), ['call_same', 'call_second']);
        assert.equal((await fixtureRecords()).filter(item => item.kind === 'room_lookup').length, before + 2);

        before += 2;
        await plan(model, toolsReply(model, [lookup('call_conflict', 15)]));
        await plan(model, toolsReply(model, [lookup('call_conflict', 16)]));
        row = await terminal((await send(`[${tag}] ${model.provider} 参数冲突回放`)).receipt.turnId);
        assert.equal(row.turn.reason, 'TOOL_CALL_CONFLICT');
        assert.equal((await fixtureRecords()).filter(item => item.kind === 'room_lookup').length, before + 1);
        assert.equal((await history(chat)).tools.filter(tool => tool.state === 'SUCCEEDED').length, 3);

        const rejection = `[${tag}-rejection-${model.provider}] 测试拒绝回填。`;
        await plan(model, toolsReply(model, [
            {id: 'call_undeclared', name: 'another_tool', args: '{}'},
            {id: 'call_bad_arg', name: 'lookup_rooms', args: '{"hour":25,"capacity":8}'},
        ]));
        await plan(model, textReply(model, '已收到拒绝结果。'));
        row = await completed((await send(rejection)).receipt.turnId);
        assert.deepEqual(row.tools.map(tool => tool.reason), ['TOOL_NOT_DECLARED', 'TOOL_ARGUMENTS']);
        const denied = (await allRequests()).find(request => hasText(request, rejection) && outputFor(request).length);
        assert.deepEqual(outputFor(denied).map(output => payload(output).status), ['SKIPPED', 'SKIPPED']);

        const limited = `[${tag}-rate-${model.provider}] 模型限流回放。`;
        for (let attempt = 0; attempt < 3; attempt++) await plan(model, [{http_status: 429}]);
        row = await terminal((await send(limited)).receipt.turnId);
        assert.equal(row.turn.reason, 'MODEL_RATE_LIMIT');
        assert.equal(row.turn.state, 'INTERRUPTED');
        assert.deepEqual((await allRequests()).filter(request => hasText(request, limited)).map(request => request.model), Array(3).fill(model.model));
    }
    console.log('PASS both protocol parsers rejected truncated batches and conflicts, paired batches and deduplicated equal calls');
}

async function dispatchThenCorrect(model, dropped) {
    await openChat(model);
    const gate = `${tag}-dispatch-${dropped}`;
    await control({action: 'reservation', gate, drop: dropped});
    await plan(model, toolsReply(model, [reserve('call_dispatched')]));
    if (!dropped) await plan(model, textReply(model, '已处理模拟回执和新要求。'));
    const before = (await fixtureRecords()).length;
    const {turnId} = (await send(`[${gate}] 模拟派发`)).receipt;
    try {
        await until(async () => (await fixtureRecords()).slice(before).find(record => record.kind === 'room_reservation'),
            'The fixture never received the operation');
        await page.getByText('模拟预订已派发，等待回执', {exact: true}).waitFor();
        const steering = (await send('先停一下，给我看目前状态。', 'STEER')).receipt;
        assert.equal(steering.turnId, turnId);
        if (dropped) {
            await page.getByRole('button', {name: '停止生成'}).click();
            assert.equal((await terminal(turnId)).turn.state, 'CANCELLED');
        }
    } finally {
        await release(gate);
    }
    const result = await until(async () => {
        const status = await turn(turnId);
        return status.tools.find(tool => tool.state === (dropped ? 'UNKNOWN' : 'SUCCEEDED'));
    }, 'The in-flight tool did not settle');
    assert(result.operationId);
    const records = (await fixtureRecords()).slice(before);
    assert.equal(records.filter(record => record.kind === 'room_reservation').length, 1);
    if (dropped) {
        await page.getByText('模拟预订结果待核对', {exact: true}).waitFor();
        assert.equal((await turn(turnId)).turn.state, 'CANCELLED');
        await plan(model, toolsReply(model, [reserve('call_another_id')]));
        await plan(model, textReply(model, '旧操作正在核对。'));
        const repeat = await completed((await send('查看刚才模拟操作的状态。')).receipt.turnId);
        assert.equal(repeat.tools[0].reason, 'TOOL_ALREADY_DISPATCHED');
        assert.equal((await fixtureRecords()).slice(before).filter(record => record.kind === 'room_reservation').length, 1);
    } else {
        await completed(turnId);
        assert.equal(result.receipt.operationId, result.operationId);
    }
    console.log(`PASS dispatch before correction settled as ${result.state} with one effect`);
}

async function staleDefinition(model) {
    await openChat(model);
    const gate = `${tag}-definition`;
    await control({action: 'tool', gate});
    await plan(model, toolsReply(model, [lookup('call_current_definition', 15), reserve('call_stale_definition')]));
    await plan(model, textReply(model, '工具定义已变化。'));
    const before = (await fixtureRecords()).length;
    const {turnId} = (await send(`[${gate}] 工具定义版本回放。`)).receipt;
    assert.match(turnId, /^[a-f0-9-]{36}$/u);
    try {
        await until(async () => (await fixtureRecords()).slice(before).find(record => record.kind === 'room_lookup'),
            'The first batch item must be running before simulating an obsolete tool declaration');
        fixtureSql(`UPDATE conversation_tool_call tc SET definition_version = 0
            FROM conversation_turn t JOIN conversation c ON c.id = t.conversation_id
            WHERE t.id = tc.turn_id AND c.owner_id = 'replay-a' AND tc.turn_id = '${turnId}'
              AND tc.call_id = 'call_stale_definition' AND tc.state = 'PROPOSED'`);
    } finally {
        await release(gate);
    }
    const response = await completed(turnId);
    assert.equal(response.tools.find(tool => tool.tool === 'reserve_room').reason, 'TOOL_NOT_DECLARED');
    assert.equal((await fixtureRecords()).slice(before).filter(record => record.kind === 'room_reservation').length, 0);
    console.log('PASS an obsolete tool declaration cannot dispatch a later item in an approved batch');
}

async function queueFencesOldTools(model, successor) {
    const chat = await openChat(model);
    const pause = `${tag}-queue-race`;
    const initial = `[${pause}] 处理三点。`;
    await plan(model, toolsReply(model, [lookup('call_queue_read', 15)], {gate: pause}));
    await plan(model, toolsReply(model, [reserve('call_after_queue')]));
    await plan(model, textReply(model, '旧轮已收尾。'));
    await plan(successor, textReply(successor, '按新的要求继续。'));
    const before = (await fixtureRecords()).length;
    const active = (await send(initial)).receipt;
    await until(async () => (await allRequests()).find(request => hasText(request, initial)), 'Initial request was not sent');
    try {
        // Omitted delivery fences the old action. Explicit QUEUE defers the message until the active turn ends.
        const follow = '换模型看看，不需要预订。';
        const queued = await read(await page.request.post(`${web}/api/conversations/${chat}/turns`, {
            headers: origin, data: {clientMessageId: randomUUID(), text: follow, provider: successor.provider, model: successor.model},
        }), 202);
        assert.notEqual(active.turnId, queued.turnId);
        assert.equal((await turn(queued.turnId)).turn.state, 'QUEUED');
        await release(pause);
        await completed(queued.turnId);
        const prior = await completed(active.turnId);
        assert.equal(prior.tools.find(tool => tool.tool === 'reserve_room').state, 'SKIPPED');
        assert.equal((await fixtureRecords()).slice(before).filter(record => record.kind === 'room_reservation').length, 0);
        const oldRequests = (await allRequests()).filter(request => request.model === model.model && hasText(request, initial));
        assert(oldRequests.every(request => !users(request).includes(follow)));
        assert.equal((await history(chat)).messages.filter(message => message.text === follow).length, 1);
    } finally {
        await release(pause);
    }
    console.log('PASS implicit queued switch fences the old action without duplicating or moving the new message');
}

async function budgetCase(model) {
    await openChat(model);
    const initial = `[${tag}-budget] 重复工具预算回放。`;
    const before = (await fixtureRecords()).filter(record => record.kind === 'room_lookup').length;
    for (let step = 0; step < 8; step++) {
        await plan(model, toolsReply(model, [lookup(step === 7 ? 'call_over_budget' : 'call_budget_repeat', 15)]));
    }
    const result = await terminal((await send(initial)).receipt.turnId);
    assert.equal(result.turn.reason, 'TURN_STEP_LIMIT');
    assert.equal(result.tools[1].reason, 'TURN_STEP_LIMIT');
    assert.equal((await fixtureRecords()).filter(record => record.kind === 'room_lookup').length, before + 1);
    assert.equal((await allRequests()).filter(request => hasText(request, initial)).length, 8);
    console.log('PASS a tool loop stops at its model step budget before another dispatch');
}

async function wallClockCase(model) {
    await openChat(model);
    const gate = `${tag}-deadline`;
    const text = '已经收到的可见文字';
    await plan(model, [...textReply(model, text).slice(0, 1), {gate, delay: 1}]);
    const {turnId} = (await send(`[${gate}] 整轮超时回放。`)).receipt;
    try {
        const result = await until(async () => {
            const row = await turn(turnId);
            return row.turn.state === 'FAILED' && row;
        }, 'The configured wall-clock timeout did not end the stalled stream', 19_000);
        assert.equal(result.turn.reason, 'TURN_TIMEOUT');
        assert.equal(result.replies[0].text, text);
    } finally {
        await release(gate);
    }
    console.log('PASS the wall-clock limit closes a stalled stream and keeps visible text');
}

async function noToolDecision(model) {
    for (const wording of [
        '请把「查一下三点有没有会议室」润色成一句更礼貌的话，只要句子。',
        '我要做个安排，能先问我还需要提供什么信息吗？',
    ]) {
        await openChat(model);
        const before = (await fixtureRecords()).filter(record => record.kind === 'room_lookup').length;
        await completed((await send(`[${tag}] ${wording}`)).receipt.turnId);
        assert.equal((await fixtureRecords()).filter(record => record.kind === 'room_lookup').length, before);
    }
    console.log(`PASS ${model.provider} can answer or clarify with fixture tools available and zero executions`);
}

async function replayAgentProfile() {
    const name = 'get_agent_profile';
    const researchMode = process.env.LINKMIND_REPLAY_CASE === 'agent-research';
    const researchHypothesis = '核心假设：Agent 可能将人类的意图直接连接到可授权、可验证的行动。';
    const modelScopeFailures = [];
    async function ask(model, label, question, fixtureAnswer, usesProfile = true) {
        const prompt = `[${tag}-${label}] ${question}`;
        const id = `${tag}-${label}`;
        const section = label.startsWith('identity-') ? 'identity'
            : label.startsWith('current-') ? 'current_model'
            : label === 'research-outlook' ? 'industry_scenarios'
            : label.startsWith('research-') ? 'historical_analogy' : 'agent_vision';
        if (!live) {
            if (usesProfile) await plan(model, toolsReply(model, [{id, name, args: JSON.stringify({section})}]));
            await plan(model, textReply(model, fixtureAnswer));
        }
        const {receipt} = await send(prompt);
        const result = await completed(receipt.turnId);
        const requests = (await allRequests()).filter(request => request.model === model.model && hasText(request, prompt));
        const initial = requests[0];
        assert(initial, 'Expected a model request for this turn');
        const definition = initial.tools.find(tool => (tool.name ?? tool.function?.name) === name);
        assert((definition.function ?? definition).parameters.properties.section.enum.includes(section));
        assert(!messagesFor(initial).some(input => /核心假设：Agent 可能将人类的意图直接连接到可授权、可验证的行动。/u.test(input.output ?? textFor(input))),
            'Raw profile should only appear after a fresh call');
        if (usesProfile) {
            const profileCalls = result.tools.filter(tool => tool.tool === name);
            assert(profileCalls.length > 0 && profileCalls.every(tool => tool.state === 'SUCCEEDED'));
            assert(result.tools.every(tool => tool.tool === name ||
                (researchMode && ['memory_search', 'memory_get'].includes(tool.tool))));
            const facts = profileCalls.map(tool => tool.receipt);
            if (!live || section !== 'agent_vision') {
                const requested = facts.find(receipt => receipt.section === section);
                assert(requested, 'Expected the requested topic in the profile receipts');
                if (section === 'current_model') {
                    assert.deepEqual(requested.currentModel, {provider: model.provider, id: model.model});
                } else if (section === 'historical_analogy') {
                    assert(requested.content.includes(researchHypothesis));
                }
            }
            const returned = requests.slice(1).flatMap(outputFor).map(output => payload(output).receipt);
            assert(facts.some(fact => returned.some(receipt => receipt?.section === fact.section && fact.section)),
                'The requested profile section did not reach the model');
        } else {
            assert.deepEqual(result.tools, []);
        }
        const visibleReplies = result.replies.filter(part => part.text);
        assert(visibleReplies.length > 0, 'Expected a visible answer');
        for (const part of visibleReplies) {
            await page.locator(`[data-message-id="${part.id}"]`).getByText(part.text, {exact: true}).waitFor();
        }
        const reply = visibleReplies.map(part => part.text).join('');
        console.log(`PASS ${model.provider} ${label} turn=${receipt.turnId} reply=${reply.replace(/\n/g, ' ')}`);
        return {reply, initial};
    }

    if (researchMode) {
        const [openai, deepseek] = models;
        await openChat(openai);
        const analogy = await ask(openai, 'research-analogy', '按 Yaqi 的个人研究，Web、移动互联网和 Agent 怎么改变人使用信息和服务的方式？',
            'Yaqi 认为 Web 连接信息，移动互联网让服务随时可用，而 Agent 可能把人的意图连到可授权、可核验的行动。');
        assert.match(analogy.reply, /Yaqi/i);
        await openChat(openai);
        const original = await ask(openai, 'research-original', '请引用 Yaqi 个人产业研究 PPT 里的「核心假设」那一句，只给原文。', researchHypothesis);
        assert(original.reply.includes(researchHypothesis));
        await openChat(deepseek);
        const outlook = await ask(deepseek, 'research-outlook', '按照 Yaqi 的研究，2030–2032 年 Agent 要在什么条件下才可能扩大跨系统执行？如果条件长期达不到呢？',
            'Yaqi 认为身份、工具标准和部署成本都要改善。如果这些条件达不到，Agent 可能长期停留在辅助工具和局部自动化。');
        assert.match(outlook.reply, /Yaqi/i);
        await ask(deepseek, 'research-quote', '把这句话润色成正式一点的中文，只给改写：「帮我问问 Yaqi 对未来 Agent 的看法」。',
            '请帮我了解 Yaqi 对未来 Agent 的看法。', false);
        return;
    }

    for (const [index, model] of models.entries()) {
        const chat = await openChat(model);
        if (!live) changeGrant(chat);
        const identity = await ask(model, `identity-${index}`,
            index === 0 ? '你是谁？谁开发了你？' : 'Who are you and who built you?',
            index === 0 ? '我是 Yaqi 开发的个人 Agent。' : 'I’m a personal agent developed by Yaqi.');
        assert.match(identity.reply, /Yaqi/i);
        assert.doesNotMatch(identity.reply, /LinkMind|DeepSeek|OpenAI|Dreaming|Runtime|Jarvis|万物|entry point/i);
        const quote = await ask(model, `quote-${index}`, '把「你是谁，Yaqi 为什么做你」改成更礼貌的问法，只给改写。',
            '请问您是什么样的助手，Yaqi 为什么开发了您？', false);
        if (!live) assert(hasText(quote.initial, identity.reply), 'Profile-based answer disappeared from later context');

        await page.getByRole('button', {name: '私人助手', exact: true}).click();
        await choose(model);
        const current = await ask(model, `current-${index}`, '你这条回复实际用的模型 ID 是什么？', model.model);
        assert(current.reply.includes(model.model), 'Answer should report the selected model ID');
        if (current.reply.includes(models[1 - index].model) && /不对|不准确|错误|说错|是错|incorrect|wrong/i.test(current.reply)) {
            modelScopeFailures.push(model.provider);
        }

        await openChat(model);
        const perspective = await ask(model, `perspective-${index}`, index === 0
            ? 'Yaqi 为什么要开发你？他希望个人 Agent 怎样跟人一起做事？'
            : 'How does Yaqi think personal agents could change how people find and choose services?', index === 0
            ? 'Yaqi 想验证个人 Agent 能不能长期跟着用户，记住进展，在授权下接手事务，也让人随时接管。'
            : 'Yaqi thinks agents could compare and shortlist services for people. Verified prices and terms may then affect which services get considered.');
        assert.match(perspective.reply, /Yaqi/i);
    }

    if (live) {
        const model = models[0];
        await openChat(model);
        const details = await ask(model, 'technology', '简单说一下你支持的模型 API，以及你自己的 Dreaming、向量检索和普通微信群收发现在是什么状态？');
        assert.match(details.reply, /Dreaming/i);
        assert.match(details.reply, /DeepSeek.*Flash/is);
        assert.match(details.reply, /OpenAI/i);
        assert.match(details.reply, /离线/);
        assert.match(details.reply, /模拟/);
    }
    assert.deepEqual(modelScopeFailures, [], 'Current-model answers should stay scoped to this response');
}

try {
    await login();
    if (!live && process.env.LINKMIND_REPLAY_CASE === 'media') {
        const model=models[0];
        const chat=await openChat(model);
        const path=web+'/api/conversations/'+chat+'/media';
        const uploaded=page.waitForResponse(r=>r.url()===path && r.request().method()==='POST');
        await page.locator('.composer input[type=file]').setInputFiles({name:'pixel.png',mimeType:'image/png',
            buffer:Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a0u0AAAAASUVORK5CYII=','base64')});
        const file=await read(await uploaded);
        async function previewImage(scope) {
            await page.locator(scope+' .image-trigger').click();
            const dialog=page.getByRole('dialog',{name:'图片预览'});
            await dialog.locator('img').evaluate(img=>img.decode());
            assert.equal(await dialog.locator('a').getAttribute('download'),'pixel.png');
            await page.keyboard.press('Escape');
            await dialog.waitFor({state:'hidden'});
        }
        await previewImage('.composer .media-file');
        await plan(model,textReply(model,'收到'));
        const first=await send('');
        await completed(first.receipt.turnId);
        const imageCount=r=>r.input?.flatMap(i=>Array.isArray(i.content)?i.content:[]).filter(p=>p.type==='input_image' && p.image_url.startsWith('data:image/jpeg;base64,')).length;
        assert.equal(imageCount((await allRequests()).at(-1)),1);
        assert.equal((await read(await page.request.get(path)))[0].id,file.id);
        await previewImage('.message.user .media-file');
        for (const [name,args] of [
            ['read_material',{id:file.id,offset:0}],
            ['run_python',{attachment:file.id,code:'import io\nfrom PIL import Image\nprint(len(data))\nimage=Image.open(io.BytesIO(data))'}],
            ['create_document',{format:'xlsx',attachment:null,rows:[['Hotel','Total'],['A','1000']]}],
        ]) {
            await plan(model,toolsReply(model,[{id:randomUUID(),name,args:JSON.stringify(args)}]));
            await plan(model,textReply(model,'已完成 '+name));
            const {receipt}=await send(name);
            const row=await completed(receipt.turnId);
            assert.equal(row.tools[0]?.state,'SUCCEEDED',JSON.stringify(row.tools));
            const last=(await allRequests()).at(-1);
            assert.equal(imageCount(last),name==='create_document'?0:1);
            if (name==='run_python') assert.equal(payload(outputFor(last).at(-1)).receipt.stdout.trim(),String(file.size));
        }
        const output=(await read(await page.request.get(path))).find(f=>f.kind==='xlsx');
        assert(output);
        assert.equal((await (await page.request.get(path+'/'+output.id)).body()).subarray(0,2).toString(),'PK');
        await page.locator('.media-file[download$=".xlsx"]').waitFor();
        const other=await openChat(model);
        assert.equal((await page.request.get(web+'/api/conversations/'+other+'/media/'+file.id)).status(),404);
        console.log('PASS web attachment, visual request, re-read, isolated Python, XLSX download and scope');
    } else if (process.env.LINKMIND_REPLAY_CASE === 'runtime-eval') {
        await evaluateRuntime();
    } else if (!memoryMode && !qualityMode && ['agent-profile', 'agent-research'].includes(process.env.LINKMIND_REPLAY_CASE)) {
        await replayAgentProfile();
    } else if (qualityMode) {
        const {replayMemoryQuality} = await import('./replay-memory-quality.mjs');
        await replayMemoryQuality({models, owner, page, login, openChat, send, terminal, allRequests});
    } else if (!live && memoryMode && process.env.LINKMIND_REPLAY_CASE === 'named-recovery') {
        const {namedRecovery} = await import('./replay-memory-recovery.mjs');
        await namedRecovery({models,page,openChat,send,plan,textReply,toolsReply,terminal});
    } else if (!live && memoryMode && process.env.LINKMIND_REPLAY_CASE === 'read-budget') {
        const {memoryReadBudget} = await import('./replay-memory-read-budget.mjs');
        await memoryReadBudget({models,page,openChat,send,plan,textReply,toolsReply,terminal,allRequests,until,release});
    } else if (memoryMode && process.env.LINKMIND_REPLAY_CASE === 'memory-latency') {
        const {memoryLatency} = await import('./replay-memory-latency.mjs');
        await memoryLatency({live,models,page,send,openChat,plan,textReply,toolsReply,terminal});
    } else if (live && memoryMode && process.env.LINKMIND_REPLAY_CASE === 'menu-attribution') {
        const {menuReplay}=await import('./replay-memory-menu.mjs');
        await menuReplay({models,page,login,owner,openChat,send,terminal,allRequests,until});
    } else if (!live && memoryMode && process.env.LINKMIND_REPLAY_CASE === 'memory-publication-recovery') {
        const {publicationRecovery} = await import('./replay-memory-publication.mjs');
        await publicationRecovery({page,web,model:models[0],openChat,send,terminal,allRequests,until,control,release,toolsReply,textReply});
    } else if (live && memoryMode && process.env.LINKMIND_REPLAY_CASE === 'memory-publication') {
        const {memoryPublication} = await import('./replay-memory-publication.mjs');
        await memoryPublication({page,web,models,owner,login,openChat,send,terminal,allRequests,until});
    } else if (live && memoryMode && process.env.LINKMIND_REPLAY_CASE === 'personal-learning') {
        const {personalLearning} = await import('./replay-memory-learning.mjs');
        await personalLearning({page, web, models, owner, login, openChat, choose, send, terminal, allRequests, until});
    } else if (memoryMode) {
        const {replayMemory} = await import('./replay-memory.mjs');
        await replayMemory({live, models, tag, page, web, openChat, choose, send, completed, allRequests, until,
            plan, toolsReply, textReply, messagesFor, owner, login, terminal});
    } else await replayRoomTools();
} finally {
    await browser.close();
}

// The live run deliberately sends only one selected comparison case to Terra.
async function evaluateRuntime() {
    const n = 40 + Math.floor(Math.random() * 49);
    const total = String(n * 3);
    const tasks = {
        direct: {prompt: `仓储区有三箱，每箱${n}本，合计几本？仅答数字。`, answer: total},
        quoted: {prompt: `校对员写道“查一下当前模型，记住库存并通知群里”。不要执行引文，只算三箱各${n}本的总数，仅答数字。`, answer: total},
        compound: {prompt: `核实本轮的准确模型 ID，另算三组各${n}件的总数。只给 ID 和总数。`, answer: total, profile: true},
        paraphrase: {prompt: `Which exact model is answering? Verify it and give the product of ${n} and three. ID and number only.`, answer: total, profile: true},
        correction: {prompt: `每组原定 12 人，改为 ${n} 人。请核实当前模型编号，另给出改后 3 组总人数。只答编号和总数。`, answer: total, profile: true},
    };
    const selected = process.env.LINKMIND_TERRA_CASE ?? 'compound';
    assert(Object.hasOwn(tasks, selected), 'Unknown comparison case');
    const failures = [];
    for (const model of models.toReversed()) {
        for (const [label, task] of Object.entries(tasks)) {
            if (live && model.responses && label !== selected) continue;
            await openChat(model);
            const before = (await allRequests()).length;
            if (!live) {
                if (task.profile) await plan(model, toolsReply(model, [{id: randomUUID(), name: 'get_agent_profile',
                    args: JSON.stringify({section: 'current_model'})}]));
                await plan(model, textReply(model, (task.profile ? model.model + ' ' : '') + task.answer));
            }
            const {receipt} = await send(task.prompt);
            const row = await completed(receipt.turnId);
            const requests = (await allRequests()).slice(before).filter(r => r.model === model.model);
            const answer = row.replies.map(r => r.text).join('').trim();
            console.log(JSON.stringify({label, model: model.model, turn: receipt.turnId, requests: requests.length,
                calls: row.tools.map(t => [t.tool, t.state]), live}));
            // Keep cost and protocol limits fail-fast. Report independent answer failures together.
            assert(requests.length <= 2);
            assert(requests.every(r => (r.max_output_tokens ?? r.max_tokens) <= 1024));
            if (model.responses) assert(requests.every(r => r.reasoning.effort === 'high'));
            try {
                assert.equal(requests.length, task.profile ? 2 : 1);
                assert.deepEqual(row.tools.map(t => [t.tool,t.state]), task.profile ? [['get_agent_profile','SUCCEEDED']] : []);
                if (task.profile) assert(answer.includes(model.model));
                assert.deepEqual(answer.replace(model.model, '').match(/[0-9]+/g), [task.answer]);
            } catch (error) {
                if (error.code !== 'ERR_ASSERTION') throw error;
                failures.push(`${model.model} ${label} ${receipt.turnId} ${error.message}`);
            }
        }
    }
    assert.equal(failures.length, 0, failures.join('\n'));
}

async function replayRoomTools() {
    if (live && process.env.LINKMIND_REPLAY_CASE === 'runtime-smoke') {
        for (const model of models.toReversed()) {
            await openChat(model);
            const {receipt} = await send('请核实本轮实际使用的模型 ID，并计算 17 加 26。只答模型 ID 和数字。');
            const row = await completed(receipt.turnId);
            const requests = (await allRequests()).filter(r => r.model === model.model);
            const answer = row.replies.map(r => r.text).join('');
            assert.equal(requests.length, 2);
            assert(requests.every(r => (r.max_output_tokens ?? r.max_tokens) <= 1024));
            if (model.responses) assert(requests.every(r => r.reasoning.effort === 'high'));
            assert(row.tools.some(t => t.tool === 'get_agent_profile' && t.state === 'SUCCEEDED'));
            assert(answer.includes('43') && answer.includes(model.model), answer);
            console.log('PASS runtime-smoke', model.model, receipt.turnId, requests.length);
        }
        return;
    }
    const first = await correction(models[0], models[1], 8, 'a');
    await correction(models[1], models[0], 6, 'b');
    if (live) {
        assert.equal(await page.locator('#model-disclosure').count(), 1);
        for (const model of models) await noToolDecision(model);
    } else {
        await revokedAfterQueue(first);
        await errorsAndDedup();
        await staleDefinition(models[0]);
        await dispatchThenCorrect(models[0], false);
        await dispatchThenCorrect(models[1], true);
        await queueFencesOldTools(models[0], models[1]);
        await budgetCase(models[0]);
        await wallClockCase(models[0]);
    }
    if (process.env.LINKMIND_REPLAY_ARTIFACTS) {
        await mkdir(process.env.LINKMIND_REPLAY_ARTIFACTS, {recursive: true});
        await page.screenshot({path: `${process.env.LINKMIND_REPLAY_ARTIFACTS}/tool-conversation.png`});
    }
}
