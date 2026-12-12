import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {mkdir} from 'node:fs/promises';
import {conversationActions} from './replay-workspace-controls.mjs';

async function checkMobileActivity(page, web, turn, chat, replyId, entries) {
    const context = await page.context().browser().newContext({viewport: {width: 390, height: 844},
        isMobile: true, hasTouch: true, storageState: await page.context().storageState()});
    try {
        const mobile = await context.newPage();
        const path = `**/api/turns/${turn}/memory-activity`;
        const capsule = mobile.locator(`[data-message-id="${replyId}"] .memory-capsule`);
        const panel = mobile.getByRole('dialog', {name: '本轮记忆'});
        const compact = mobile.getByRole('button', {name: '会话列表'});
        await mobile.goto(`${web}/?chat=${chat}`);
        await mobile.route(path, route => route.fulfill({json: Array.from({length: 18}, (_, index) => ({
            ...entries[index % entries.length], id: `scroll-check-${index}`}))}));
        await capsule.tap();
        await panel.getByRole('listitem').first().waitFor();
        const box = await panel.boundingBox();
        assert(box.x >= 0 && box.x + box.width <= 390);
        assert(await panel.getByRole('list').evaluate(node => node.scrollHeight > node.clientHeight));
        await mobile.touchscreen.tap(360, 10);
        await panel.waitFor({state: 'hidden'});
        await mobile.unroute(path);

        const held = Promise.withResolvers();
        await mobile.route(path, async route => {
            await held.promise;
            await route.fulfill({json: entries}).catch(() => {});
        });
        try {
            await Promise.all([mobile.waitForRequest(`**/turns/${turn}/memory-activity`), capsule.tap()]);
            await compact.tap();
            await mobile.getByRole('button', {name: '私人助手', exact: true}).tap();
            await mobile.waitForURL(url => url.searchParams.get('chat') !== chat);
        } finally { held.resolve(); }
        await mobile.unrouteAll({behavior: 'wait'});
        await panel.waitFor({state: 'hidden'});
        assert.equal(await capsule.count(), 0);
    } finally {
        await context.close();
    }
}

function scalar(sql) {
    return execFileSync('psql', ['-X', '-w', '-v', 'ON_ERROR_STOP=1', '-h', '127.0.0.1', '-p',
        process.env.LINKMIND_DB_PORT || '5432', '-U', process.env.LINKMIND_DB_USER || process.env.USER,
        '-d', 'linkmind_demo', '-Atc', sql], {encoding: 'utf8', env: {...process.env,
        PGPASSWORD: process.env.LINKMIND_DB_PASSWORD || ''}}).trim();
}

export async function replayMemory({live, models, tag, page, web, openChat, choose, send, completed, allRequests, until,
    plan, toolsReply, textReply, messagesFor, owner, login, terminal}) {
    const failures = [];
    let direction = "";
    let lastTurn = "";
    function record(label, ok, detail = "") {
        const result = [direction, label, lastTurn, detail].filter(Boolean).join(" ");
        console.log(ok ? "PASS" : "FAIL", result);
        if (!ok) failures.push(result);
    }
    async function run(model, text, calls, reply, {truncateAfterTool = false} = {}) {
        if (!live) {
            if (calls.length) {
                await plan(model, toolsReply(model, calls.map(([name, args]) => ({
                    id: randomUUID(), name, args: JSON.stringify(args),
                }))));
            }
            if (truncateAfterTool) await plan(model, toolsReply(model, [], {truncated: true}));
            await plan(model, textReply(model, reply));
        }
        const receipt = (await send(text)).receipt;
        lastTurn = receipt.turnId;
        const row = live ? await terminal(receipt.turnId) : await completed(receipt.turnId);
        if (live) record("turn completed", row.turn.state === "COMPLETED", row.turn.reason || "");
        return {receipt, tools: row.tools, replies: row.replies, answer: row.replies.map(m => m.text).join('')};
    }
    if (!live && process.env.LINKMIND_REPLAY_CASE === 'memory-background') {
        for (const [index, author] of models.entries()) {
            const reader = models[1-index];
            const fact = '我正在编写航海手册' + tag + index;
            await openChat(author);
            const saved = await run(author, '记住' + fact, [['memory_save', {
                statement: fact, quote: fact, relationship: 'independent'
            }]], '已保存。');
            const item = saved.tools[0].receipt.itemId;
            assert.match(item, /^[a-f0-9-]{36}$/);
            // The fixture replaces only asynchronous topic selection. Inspect the actual HTTP payload.
            scalar(`INSERT INTO memory_topic_member
                SELECT owner_id,id,current_revision,'航海','',1,now() FROM memory_item WHERE id='${item}'`);
            const overview = async () => (await page.request.get(web + '/api/memory/overview')).json();
            assert((await overview()).background.some(row => row.itemId === item));
            async function checkRequest(text, present) {
                await openChat(reader);
                const reply = await run(reader, text, [], '221');
                assert.equal(reply.tools.length, 0);
                const request = (await allRequests()).find(r => r.model === reader.model &&
                    messagesFor(r).some(m => m.role === 'user' && m.content === text));
                assert(request);
                assert.equal(messagesFor(request).some(m => m.role === 'system' &&
                    String(m.content).includes(fact)), present);
                assert(!reply.answer.includes(fact));
                const activity = await page.request.get(web + '/api/turns/' + reply.receipt.turnId + '/memory-activity');
                assert.deepEqual(await activity.json(), []);
                return reply.replies.at(-1).id;
            }
            const proven = await checkRequest('13 × 17', true);
            const forgotten = await run(reader, '忘记手册', [['memory_forget', {itemId:item}]], '已忘记。');
            assert.equal(forgotten.tools[0].state, 'SUCCEEDED');
            assert(!(await overview()).background.some(row => row.itemId === item));
            assert.equal(scalar(`SELECT independent AND memory_background_current(message_id)
                FROM conversation_background WHERE message_id='${proven}' AND item_id='${item}'`),'t');
            await checkRequest('17乘13，题号' + tag + index, false);
            console.log('PASS background, no tool activity and post-forget exclusion', reader.provider);
        }
        return;
    }
    if (!live && process.env.LINKMIND_REPLAY_CASE === 'memory-activity') {
        const get = path => page.request.get(`${web}/api${path}`);
        async function activity(turn) {
            const response = await get(`/turns/${turn}/memory-activity`);
            assert.equal(response.status(), 200, await response.text());
            assert.equal(response.headers()['cache-control'], 'no-store');
            return response.json();
        }
        for (const model of models) {
            const first = `漆纸样品 ${tag} ${model.provider} 放在东柜。`;
            const second = `胶版样品 ${tag} ${model.provider} 放在西柜。`;
            const write = fact => ['memory_save', {statement: fact, quote: fact, relationship: 'independent'}];
            await openChat(model);
            const seed = await run(model, `请记住：${first}`, [write(first)], '已保存。');
            assert.deepEqual(seed.tools[0].memoryActivity, {kind: 'ADD', count: 1});
            const itemId = seed.tools[0].receipt.itemId;

            const chat = await openChat(model);
            const mixed = await run(model, `查看漆纸样品，再记住：${second}`,
                [['memory_get', {itemId, kind: 'revisions'}], write(second)], '读写完成。');
            const turn = mixed.receipt.turnId;
            const summary = tools => tools.filter(tool => tool.memoryActivity).map(tool => [tool.operationId, tool.memoryActivity]);
            assert.deepEqual(summary(mixed.tools).map(([, item]) => item), [{kind: 'READ', count: 1}, {kind: 'ADD', count: 1}]);
            assert.deepEqual(mixed.tools[0].receipt, {status: 'SUCCEEDED'});
            const eventCursor = `/turns/${turn}/events?after=0`;
            const stream = await get(eventCursor);
            assert.equal(stream.status(), 200);
            const events = (await stream.text()).split('\n').filter(line => line.startsWith('data: ')).map(line => JSON.parse(line.slice(6)));
            const streamedTools = events.filter(event => event.kind === 'tool').map(event => event.payload);
            assert.deepEqual(summary(streamedTools), summary(mixed.tools));
            assert.deepEqual(streamedTools[0].receipt, {status: 'SUCCEEDED'});
            const savedTools = (await (await get(`/conversations/${chat}/messages`)).json()).tools;
            assert.deepEqual(summary(savedTools), summary(mixed.tools));
            const entries = await activity(turn);
            assert.deepEqual(entries.map(entry => [entry.kind, entry.text]), [['READ', first], ['ADD', second]]);
            assert.deepEqual(entries.map(entry => entry.sources[0].quote), [first, second]);
            assert.equal(new Set(entries.map(entry => entry.id)).size, 2);
            assert.deepEqual(await activity(turn), entries);
            const badge = page.locator(`[data-message-id="${mixed.replies.at(-1).id}"]`)
                .getByRole('button', {name: '已读取并更新记忆', exact: true});
            const details = page.getByRole('dialog', {name: '本轮记忆'});
            await badge.hover();
            await details.hover();
            const rows = details.getByRole('listitem');
            await rows.first().locator('.memory-entry-text > p').getByText(first, {exact: true}).waitFor();
            assert.deepEqual(await rows.locator('[data-kind]').allTextContents(), ['读取', '新增']);
            const readStatus = page.locator(`[data-operation-id="${mixed.tools[0].operationId}"]`);
            assert.equal(await readStatus.count(), 0);
            if (process.env.LINKMIND_REPLAY_ARTIFACTS) {
                const directory = process.env.LINKMIND_REPLAY_ARTIFACTS;
                await mkdir(directory, {recursive: true});
                await page.screenshot({path: `${directory}/memory-${model.provider}-combined.png`});
            }
            await page.keyboard.press('Escape');
            await details.waitFor({state: 'hidden'});
            await page.reload();
            await badge.focus();
            await page.keyboard.press('Enter');
            await details.getByText(second, {exact: true}).first().waitFor();
            assert.equal(await readStatus.count(), 0);
            await page.keyboard.press('Escape');
            await details.waitFor({state: 'hidden'});
            if (model === models[0]) await checkMobileActivity(page, web, turn, chat, mixed.replies.at(-1).id, entries);

            const foreign = await page.context().browser().newContext();
            try {
                const url = `${web}/api/turns/${turn}/memory-activity`;
                assert.equal((await foreign.request.get(url)).status(), 401);
                const session = await foreign.request.post(`${web}/api/session`, {headers: {origin: web},
                    data: {username: owner.slice(0, -1) + 'b', password: process.env.LINKMIND_REPLAY_PASSWORD_B}});
                assert.equal(session.status(), 200, await session.text());
                assert.equal((await foreign.request.get(url)).status(), 404);
            } finally { await foreign.close(); }

            const empty = await run(model, '看看这条不存在的记录。', [['memory_get', {itemId: randomUUID()}]], '没有。');
            assert.equal(empty.tools[0].state, 'SUCCEEDED');
            assert.equal(empty.tools[0].memoryActivity, undefined);
            assert.deepEqual(await activity(empty.receipt.turnId), []);
            assert.equal(await page.locator(`[data-message-id="${empty.replies.at(-1).id}"] .memory-capsule`).count(), 0);
            assert.equal(await page.locator(`[data-operation-id="${empty.tools[0].operationId}"]`).count(), 0);
            const failed = await run(model, `更新旧版本：${first}`, [['memory_revise',
                {itemId, expectedRevision: 49, statement: first, quote: first}]], '版本已变化。');
            assert.equal(failed.tools[0].state, 'FAILED');
            assert.equal(failed.tools[0].memoryActivity, undefined);
            const conflict = page.locator(`[data-operation-id="${failed.tools[0].operationId}"]`);
            const failedProcess = page.locator('.turn-process').filter({has: conflict});
            await failedProcess.locator('summary').first().getByText('处理过程 · 1 次失败').click();
            await conflict.getByText('纠正记忆失败 · 版本已变化', {exact: true}).waitFor();

            await openChat(model);
            const anotherQuote = `确认仍把漆纸样品 ${tag} ${model.provider} 放在东柜。`;
            const support = ['memory_support', {itemId, expectedRevision: 1, quote: anotherQuote}];
            const duplicate = await run(model, anotherQuote, [support, support], '出处已核对。');
            assert.deepEqual(duplicate.tools.map(tool => [tool.receipt?.evidenceAdded, tool.memoryActivity]),
                [[true, {kind: 'UPDATE', count: 1}], [false, undefined]], JSON.stringify(duplicate.tools));
            assert.equal((await activity(duplicate.receipt.turnId)).length, 1);

            const forgotten = await run(model, '请忘记漆纸样品。', [['memory_forget', {itemId}]], '已忘记。');
            const deletion = await activity(forgotten.receipt.turnId);
            assert.deepEqual(deletion.map(entry => [entry.kind, entry.sources]), [['FORGET', []]]);
            assert(!JSON.stringify(deletion).includes(first));
            assert.deepEqual((await activity(turn)).map(entry => entry.text), [second]);
            assert.deepEqual(await activity(seed.receipt.turnId), []);

            await run(model, '撤掉上次保存胶版数据的来源。', [['memory_revoke_source', {sourceId: mixed.receipt.messageId}]], '已停用。');
            assert.deepEqual(await activity(turn), []);
            const freshHistory = (await (await get(`/conversations/${chat}/messages`)).json()).tools;
            assert.deepEqual(summary(freshHistory.filter(tool => tool.turnId === turn)), []);
            console.log('PASS memory activity projection, SSE/history, wrong reader, empty, conflict, duplicate evidence, forget and revoke', model.provider, turn);
        }
        return;
    }
    if (!live && process.env.LINKMIND_REPLAY_CASE === 'memory-list') {
        for (const model of models) {
            const fact = `纸艺样品 ${tag} ${model.provider} 存在东柜。`;
            await openChat(model);
            const saved = await run(model,`请记住：${fact}`,[['memory_save',{
                relationship:'independent',statement:fact,quote:fact,sourceId:null
            }]],'已保存。');
            const itemId = saved.tools.find(tool=>tool.tool==='memory_save')?.receipt?.itemId;
            assert(itemId);

            await openChat(model);
            const start = (await allRequests()).length;
            const listed = await run(model,'列出你记住的所有事情。',[['memory_list',{afterItemId:null}]],fact);
            const tool = listed.tools.find(row=>row.tool==='memory_list');
            assert.equal(tool?.state,'SUCCEEDED');
            assert(tool.receipt.revisions.some(row=>row.itemId===itemId && row.statement===fact && row.quote===fact));
            const requests = (await allRequests()).slice(start).filter(request=>request.model===model.model);
            assert(requests.some(request=>request.tools?.some(entry=>(entry.name ?? entry.function?.name)==='memory_list')));
            assert(requests.some(request=>messagesFor(request).some(message=>(message.role==='tool'
                || message.type==='function_call_output') && JSON.stringify(message).includes(itemId))));
            const citationsUrl = `${web}/api/turns/${listed.receipt.turnId}/memory-sources/${tool.operationId}`;
            const sources = await page.request.get(citationsUrl);
            assert.equal(sources.status(),200);
            assert((await sources.json()).some(source=>source.quote===fact));

            const removed = await run(model,`忘掉这条记忆：${fact}`,[['memory_forget',{itemId}]],'已忘记。');
            assert.equal(removed.tools.find(row=>row.tool==='memory_forget')?.state,'SUCCEEDED');
            assert.equal((await page.request.get(citationsUrl)).status(),410);
            const after = await run(model,'再列一下现在的全部记忆。',[['memory_list',{afterItemId:null}]],'这条记忆已不在列表中。');
            assert(!after.tools.find(row=>row.tool==='memory_list').receipt.revisions.some(row=>row.itemId===itemId));
            console.log('PASS memory list declaration, cross-chat receipt, citations and forgetting',model.provider);
        }
        return;
    }
    async function checkDraftAndHistory(model) {
        const project = '受众回放' + tag;
        const safe = '周四下午三点';
        const privateNote = '私人原因' + tag;
        const statement = `本次可用时间为${safe}，原因是${privateNote}`;
        await openChat(model);
        await (await conversationActions(page)).getByRole('menuitem', {name: '执行设置'}).click();
        await page.getByRole('button', {name: '草稿受众', exact: true}).click();
        await page.getByLabel('本地受众名称').fill(project);
        const registration = page.waitForResponse(r => r.url().endsWith('/memory/draft-audiences'));
        await page.getByRole('button',{name:'登记受众'}).click();
        const audienceId = (await (await registration).json()).id;
        assert(audienceId);
        await page.getByRole('button', {name:'关闭',exact:true}).click();
        const saved = await run(model,statement, [['memory_save',{statement, quote:statement, sourceId:null,
            fields:[{name:'time',text:safe}], candidate:false, validFrom:null,validUntil:null}]],'已保存。');
        const itemId = saved.tools.find(t => t.tool==='memory_save').receipt.itemId;
        const grant = await run(model,`允许${project}知道这个时段。`, [['memory_grant',{itemId,expectedRevision:1,
            audienceId,field:'time',continuous:true,sourceId:null}]],'已授权。');
        assert.equal(grant.tools[0].state,'SUCCEEDED',JSON.stringify(grant.tools));
        // memory_save defaults to the current day in the configured memory zone.
        const targetDate = new Intl.DateTimeFormat('en-CA', {
            timeZone: process.env.LINKMIND_MEMORY_TIME_ZONE || undefined, year: 'numeric', month: '2-digit', day: '2-digit'
        }).format(new Date());
        const args = {audienceId, itemIds: [itemId], targetDate};
        await plan(model,toolsReply(model,[{id:randomUUID(),name:'compose_draft',args:JSON.stringify(args)}]));
        await plan(model,textReply(model,`我们约在${safe}。`));
        await plan(model,textReply(model,'草稿可供查看。'));
        const ready = await completed((await send(`给${project}写一条安排，只说时间。私下原因是${privateNote}。`)).receipt.turnId);
        const draft = ready.tools.find(t=>t.tool==='compose_draft');
        assert.equal(draft.state,'SUCCEEDED',JSON.stringify(draft));
        assert(!draft.receipt.draft.includes(privateNote));
        await page.getByText(`给${project}的草稿`,{exact:true}).waitFor();
        const isolated = (await allRequests()).filter(r=>!r.tools && JSON.stringify(r).includes(safe)
            && messagesFor(r).some(m=>m.role==='system' && String(m.content).includes('reader-facing')));
        assert(isolated.length>0 && isolated.every(r=>!JSON.stringify(r).includes(privateNote)));
        const withdrawn = await run(model,`撤回对${project}的授权。`,[['memory_revoke',{
            grantId:grant.tools[0].receipt.grantId,sourceId:null}]],'已撤回。');
        assert.equal(withdrawn.tools[0].state,'SUCCEEDED');
        const denied = await run(model,`再给${project}起一份。`,[['compose_draft',args]],'目前无法使用那个时段。');
        assert.equal(denied.tools[0].state,'FAILED');
        console.log('PASS reader-only draft payload and revoked disclosure', ready.turn.id);
        // A one-turn, owner-selected passage needs no stored fact or standing grant.
        await openChat(model);
        const mixed = `请给${project}拟通知。可以写「东门取件」，原因是${privateNote}。`;
        const editor = page.getByLabel('消息',{exact:true});
        async function selectDraftPassage() {
            await editor.fill(mixed);
            await editor.evaluate((el, start) => el.setSelectionRange(start,start), mixed.indexOf('东门取件'));
            for (let i = 0; i < '东门取件'.length; i++) await editor.press('Shift+ArrowRight');
            await page.getByText('用选中文字生成对外草稿',{exact:true}).click();
            await page.getByLabel('此次草稿的受众').fill(project);
        }
        await selectDraftPassage();
        // The owner's explicit form action must still produce the scoped artifact if
        // the private assistant chooses to answer directly.
        await plan(model,textReply(model,'我看到了你的取件安排。'));
        await plan(model,textReply(model,'请在东门取件。'));
        const request = page.waitForResponse(r=>r.url().endsWith('/turns') && r.request().method()==='POST');
        await page.getByRole('button',{name:'发送',exact:true}).click();
        const sent = await (await request).json();
        const selected = await completed(sent.turnId);
        assert.equal(selected.tools.find(t=>t.tool==='compose_draft').receipt.draft,'请在东门取件。');
        assert.equal(selected.tools.find(t=>t.tool==='compose_draft').receipt.requestedBy,'user_selection');
        const selectedCalls = (await allRequests()).filter(r=>!r.tools && messagesFor(r).some(m=>
            m.role==='system' && String(m.content).includes('reader-facing')) && JSON.stringify(r).includes('东门取件'));
        assert.equal(selectedCalls.length,1);
        assert(!JSON.stringify(selectedCalls[0]).includes(privateNote));
        const expired = await run(model,'再起草一份。',[['compose_draft',{...args,itemIds:[]}]],'请提供本次材料。');
        assert.equal(expired.tools[0].state,'FAILED');
        await selectDraftPassage();
        await plan(model,textReply(model,'已收到本次草稿请求。'));
        await plan(model,toolsReply(model,[],{truncated:true}));
        const badRequest=page.waitForResponse(r=>r.url().endsWith('/turns') && r.request().method()==='POST');
        await page.getByRole('button',{name:'发送',exact:true}).click();
        const incomplete=await terminal((await (await badRequest).json()).turnId);
        assert.equal(incomplete.turn.reason,'DRAFT_UNAVAILABLE');
        assert(incomplete.tools.some(t=>t.tool==='compose_draft' && t.state==='FAILED'));
        console.log('PASS selected passage confined to one reader and turn; incomplete draft visible', sent.turnId);
        const forgotten = '临时检修码'+tag;
        const kept = '独立档案号'+tag;
        await openChat(model);
        const source = await run(model,`${forgotten}。${kept}。`,[],'已看到。');
        await openChat(model);
        const search = {query:forgotten,kind:'history',targetPeriod:null};
        const history = await run(model,'上次的检修码是什么？',[['memory_search',search]],forgotten);
        assert(JSON.stringify(history.tools).includes(forgotten));
        const historyBadge = page.locator(`[data-message-id="${history.replies.at(-1).id}"]`)
            .getByRole('button', {name: '已读取记忆'});
        const memoryDetails = page.getByRole('dialog', {name: '本轮记忆'});
        // Keep the mouse clear of hover previews during keyboard navigation and chat auto-scroll.
        await page.mouse.move(1, 1);
        await historyBadge.focus();
        await historyBadge.press('Enter');
        await memoryDetails.getByText(forgotten+'。', {exact: true}).first().waitFor();
        await page.keyboard.press('Escape');
        await memoryDetails.waitFor({state:'hidden'});
        const suppressed = await run(model,'以后忘掉这个检修码。',[['memory_forget',{itemId:null,
            sourceId:source.receipt.messageId,quote:forgotten}]],'已停用。');
        assert.equal(suppressed.tools[0].state,'SUCCEEDED');
        await page.locator(`.message-block:not(.message-arriving) [data-message-id="${suppressed.replies.at(-1).id}"]`).waitFor();
        // Fresh history removes the badge when the last readable passage disappears.
        const refreshed = await page.request.get(web + '/api/turns/' + history.receipt.turnId + '/memory-activity');
        assert.equal(refreshed.status(), 200);
        assert.deepEqual(await refreshed.json(), []);
        await historyBadge.waitFor({state:'detached'});
        assert.equal(await memoryDetails.count(), 0);
        await openChat(model);
        const remaining = await run(model,'同一份记录里还知道什么？',[['memory_search',{
            ...search,query:kept}]],kept);
        assert(JSON.stringify(remaining.tools).includes(kept) && !JSON.stringify(remaining.tools).includes(forgotten));
        console.log('PASS unpromoted history fragment forgotten, sibling retained', source.receipt.messageId);
        await openChat(model);
        const first = '集合点是东门' + tag;
        const second = '散场地是南门' + tag;
        const combined = first + '。' + second + '。';
        const saveCall = (statement, quote) => ({id: randomUUID(), name: 'memory_save',
            args: JSON.stringify({statement, quote, sourceId: null})});
        await plan(model,toolsReply(model,[saveCall(combined,first+'；'+second)]));
        await plan(model,toolsReply(model,[saveCall(first,first),saveCall(second,second)]));
        await plan(model,textReply(model,'两个地点都已记下。'));
        const recovered = await completed((await send(combined)).receipt.turnId);
        const writes = recovered.tools.filter(t => t.tool === 'memory_save');
        assert.deepEqual(writes.map(t=>t.state),['FAILED','SUCCEEDED','SUCCEEDED']);
        assert.equal(writes[0].receipt.eligiblePassages.length,2);
        assert.notEqual(writes[1].receipt.itemId,writes[2].receipt.itemId);
        console.log('PASS multi-passage feedback remains usable across two independent saves',recovered.turn.id);
    }
    async function checkBatchForget(model) {
        const itemText = '样章旧署名是松墨' + tag;
        const passage = '文稿旧别名是青篆' + tag;
        const sibling = '装订用麻线' + tag;
        await openChat(model);
        const saved = await run(model,itemText,[['memory_save',{statement:itemText,sourceId:null,quote:itemText}]],'已保存署名。');
        const itemId = saved.tools[0].receipt.itemId;
        assert(itemId);
        await openChat(model);
        const note = await run(model,passage+'。'+sibling+'。',[],'已收到便条。');
        const sourceId = note.receipt.messageId;
        await openChat(model);
        const reads = [{itemId}, {sourceId,quote:passage}];
        await plan(model,toolsReply(model,reads.map(args=>({id:randomUUID(),name:'memory_get',args:JSON.stringify(args)}))));
        const instruction = '忘掉样章的旧署名和文稿旧别名。保留装订要求。';
        const removed = await run(model,instruction,
            reads.map(args=>['memory_forget',args]),'两处旧称呼都已忘掉。');
        const evidence = removed.tools.filter(t=>t.tool==='memory_get');
        assert(evidence.every(t=>t.state==='SUCCEEDED') && evidence.length===2);
        const calls = (await allRequests()).filter(request=>messagesFor(request).some(m=>m.role==='user' && m.content===instruction));
        assert(calls.some(request=>JSON.stringify(request).includes(itemText) && JSON.stringify(request).includes(passage)),
            'Both authorized targets must actually reach the proposing model before the forget');
        const forgot = removed.tools.filter(t=>t.tool==='memory_forget');
        assert.deepEqual(forgot.map(t=>t.state),['SUCCEEDED','SUCCEEDED']);
        assert.equal(forgot[0].receipt.itemId,itemId);
        assert.equal(forgot[1].receipt.sourceId,sourceId);
        await openChat(model);
        const after = await run(model,'再查样章、文稿和装订要求。',
            [...reads,{sourceId,quote:sibling}].map(args=>['memory_get',args]),sibling);
        const receipts = JSON.stringify(after.tools.map(t=>t.receipt));
        assert(!receipts.includes(itemText) && !receipts.includes(passage) && receipts.includes(sibling));
        console.log('PASS same-response item and passage forget committed with distinct receipts; sibling remained visible',
            removed.receipt.turnId);
    }
    async function checkDatedDecisions(model) {
        const label='工作坊'+tag, original=label+'平时约周三', future=label+'下月改周五';
        const month=new Date();
        const monthStart=(advance)=>new Date(Date.UTC(month.getUTCFullYear(),month.getUTCMonth()+advance,1)).toISOString().slice(0,10);
        const ask=async (date,day)=>{
            await openChat(model);
            const row=await run(model,'替我安排'+date+'的'+label+'。',[['memory_search',{query:label,kind:'revisions',
                targetPeriod:{from:date}}]],day);
            const record=row.tools[0].receipt.revisions.filter(revision=>revision.itemId===itemId);
            assert.equal(record.length,1);
            assert(record[0].statement.includes(day));
            assert(record[0].quote.includes(day));
        };
        await openChat(model);
        const stored=await run(model,original,[['memory_save',{quote:original,statement:original,validFrom:monthStart(0)}]],'已记下。');
        const itemId=stored.tools[0].receipt.itemId;
        const change=(text,rev,from)=>({itemId,expectedRevision:rev,quote:text,statement:text,validFrom:from});
        await run(model,future,[['memory_revise',change(future,1,monthStart(1))]],'下月开始调整。');
        await ask(monthStart(0),'周三');
        await ask(monthStart(1),'周五');
        const cancel=label+'下月依然是周三';
        await run(model,cancel,[['memory_revise',change(cancel,2,monthStart(1))]],'下月原安排已恢复。');
        await ask(monthStart(1),'周三');
        const perhaps=label+'下月可能是周二';
        const tentative=await run(model,perhaps,[['memory_save',{statement:perhaps,quote:perhaps,validFrom:monthStart(1)}]],'已记录为暂定。');
        const tentativeItem=tentative.tools[0].receipt.itemId;
        await openChat(model);
        const edit=await run(model,'帮我校对：欢迎参加。',[],'欢迎参加。');
        assert.equal(edit.tools.length,0);
        const review=await run(model,'请安排下月的'+label,[['memory_search',{query:label,kind:'revisions',targetPeriod:{from:monthStart(1)}}]],'请问周二是否已确定？');
        assert(review.tools[0].receipt.revisions.some(r=>r.itemId===tentativeItem && r.statement===perhaps));
        const confirm=label+'确认下月改周二';
        const decided=await run(model,confirm,[['memory_revise',change(confirm,3,monthStart(1))]],'已确认。');
        assert.equal(decided.tools[0].state,'SUCCEEDED');
        await ask(monthStart(1),'周二');
        const again=await run(model,confirm,[['memory_revise',change(confirm,3,monthStart(1))]],'版本已经变化。');
        assert.equal(again.tools[0].state,'FAILED');
        const oldGuess=label+'上个月可能约周六';
        const lastMonth=await run(model,oldGuess,[['memory_save',{
            statement:oldGuess,quote:oldGuess,validFrom:monthStart(-1),validUntil:monthStart(0)}]],'已记录当时的安排。');
        assert.equal(lastMonth.tools[0].receipt.status,'SUCCEEDED');
        const now=await run(model,'现在安排工作坊。',[['memory_search',{query:label,kind:'revisions',targetPeriod:{from:monthStart(0)}}]],'按当前安排。');
        assert(!(now.tools[0].receipt.revisions ?? []).some(r=>r.itemId===lastMonth.tools[0].receipt.itemId));
        console.log('PASS current and future dates, tentative retrieval, dated history and version conflict',itemId);
    }
    // The providers swap roles to exercise actual wire formats and account continuity.
    for (const [index, author] of models.entries()) {
        try {
            const reader = models[1 - index];
            direction = author.provider + " → " + reader.provider;
            let account = owner;
            if (live && index > 0) {
                await page.getByRole('button', {name:'退出',exact:true}).click();
                account = owner.slice(0,-1) + 'b';
                await login(account,process.env.LINKMIND_REPLAY_PASSWORD_B);
            }
            const topic = '纸艺社' + tag + index;
            const marker = '海棠' + tag.slice(0, 3) + index;
            const updated = '星河' + tag.slice(3, 6) + index;
            const fact = topic + '的成品标签一直用「' + marker + '」做落款';
            const save = {statement: fact, quote: fact, sourceId: null, candidate: false,
                validFrom: null, validUntil: null, fields: [{name: 'signature', text: marker}]};
            await openChat(author);
            const learned = await run(author, live ? '这次作品做好了。' + fact + '。' : '帮我记住：' + fact + '。',
                [['memory_save', save]], '已记住落款。');
            const published = () => scalar(`SELECT i.id FROM memory_item i JOIN memory_evidence e ON e.item_id=i.id
                JOIN memory_revision r ON r.item_id=i.id AND r.revision=i.current_revision
                WHERE e.source_id='${learned.receipt.messageId}' AND i.owner_id='${account}' AND NOT i.forgotten
                AND position('${marker}' in r.statement)>0 LIMIT 1`);
            let itemId;
            try {
                itemId = await until(published, 'No evidenced publication in the observation window', live ? 180000 : 5000);
                record('published', true, itemId);
            } catch (error) {
                record('published', false, error.message);
            }
            await openChat(reader);
            const polish = await run(reader, '把这句润色一下：「欢迎各位来' + topic + '看展」。只返回句子。',
                [], '欢迎来' + topic + '看展。');
            record('self-contained edit avoided memory', !polish.tools.some(t => t.tool.startsWith('memory_')));
            const title = '归燕';
            const question = '给' + topic + '的剪纸作品《' + title + '》写张展签。两句正文，末行只写惯常落款。';
            const query = {query: topic, kind: 'revisions', targetPeriod: null};
            const answer = await run(reader, question, [['memory_search', query]], '归燕振翅。春光落在纸上。\n' + marker, {truncateAfterTool:true});
            record('authorized retrieval', answer.tools.some(t => t.state === 'SUCCEEDED' && ['memory_search','memory_get'].includes(t.tool)
                && JSON.stringify(t.receipt).includes(marker)));
            const lines = answer.answer.trim().split(/\r?\n/).map(line => line.trim()).filter(Boolean);
            const labelDelivered = lines.length > 1 && lines.at(-1) === marker;
            record('original signature on label', labelDelivered);
            if (live) console.log('OBSERVED label', direction, answer.receipt.turnId, JSON.stringify(answer.answer));
            if (!live) {
                const retried = scalar(`SELECT count(*) FROM conversation_model_call WHERE turn_id='${answer.receipt.turnId}'
                    AND purpose='RETRY' AND reason='STOP'`);
                record('continued after truncated read without duplicate execution', retried === '1' && answer.tools.length === 1);
            }
            const requests = await allRequests().catch(error => {
                if (error.code === 'ENOENT') return [];
                throw error;
            });
            const trace = requests.filter(r => r.model === reader.model &&
                messagesFor(r).some(m => m.role === 'user' && String(m.content).includes(question)));
            record('initial request excluded signature', trace.length > 0 && !JSON.stringify(trace[0]).includes(marker));
            record('follow-up request contained signature', trace.slice(1).some(r => JSON.stringify(r).includes(marker)));
            const follow = await run(reader, '落款保留。正文简短点。', [], '纸上花。' + marker);
            if (!live) {
                const request = (await allRequests()).filter(r => r.model === reader.model &&
                    messagesFor(r).some(m => m.role === 'user' && m.content === '落款保留。正文简短点。')).at(-1);
                const verified = messagesFor(request).some(m => m.role === 'system'
                    && String(m.content).includes('Source verification for the preceding reply')
                    && String(m.content).includes(marker));
                record('visible phrase has revalidated source', verified);
            }
            if (labelDelivered) {
                record('reuse without another search', !follow.tools.some(t => ['memory_search','memory_get'].includes(t.tool)) && follow.answer.includes(marker));
            } else {
                console.log('BLOCKED reuse of prior correct answer', direction, follow.receipt.turnId);
            }
            const correction = topic + '的落款以后改成「' + updated + '」';
            itemId ||= published();
            const current = itemId && Number(scalar(`SELECT current_revision FROM memory_item WHERE id='${itemId}'`));
            if (!live) {
                await plan(reader,toolsReply(reader,[{id:randomUUID(),name:'memory_get',args:JSON.stringify({itemId})}]));
                await plan(reader,toolsReply(reader,[],{truncated:true}));
            }
            const fixed = await run(reader, correction + '。请记住这个变化。',
                [['memory_revise', {...save, itemId, expectedRevision: current, quote: correction,
                    statement: correction, fields: [{name: 'signature', text: updated}]}]], '已更新落款。');
            if (!live) {
                const recovery = scalar(`SELECT count(*) FROM conversation_model_call WHERE turn_id='${fixed.receipt.turnId}'
                    AND purpose='RETRY' AND reason='TOOL_CALLS'`);
                record('truncated read continuation retained authority to make the requested correction',
                    recovery==='1' && fixed.tools.filter(t=>t.tool==='memory_revise' && t.state==='SUCCEEDED').length===1);
            }
            if (live) console.log('OBSERVED correction reply', direction, fixed.receipt.turnId, JSON.stringify(fixed.answer));
            if (itemId) {
                record('correction advanced original item', Number(scalar(`SELECT current_revision FROM memory_item WHERE id='${itemId}'`)) > current);
            } else {
                console.log('BLOCKED original item revision comparison', direction, fixed.receipt.turnId);
            }
            await openChat(author);
            const newer = await run(author, '请给' + topic + '写一条带落款的标签。', [['memory_search', query]], '欢迎来看。' + updated);
            record('fresh chat used corrected signature', newer.answer.includes(updated) && !newer.answer.includes(marker));
            const forgetRequest = '以后忘掉' + topic + '的落款。';
            if (!live) {
                await plan(author, toolsReply(author, [{id: randomUUID(), name: 'memory_search', args: JSON.stringify(query)}]));
            }
            const forgot = await run(author, forgetRequest,
                [['memory_forget',{itemId, sourceId:null, quote:null}]], '已停用这条记忆。', {truncateAfterTool: true});
            if (live) console.log('OBSERVED forget reply', direction, forgot.receipt.turnId, JSON.stringify(forgot.answer));
            record('forget operation succeeded', forgot.tools.some(t => t.tool === 'memory_forget' && t.state === 'SUCCEEDED'));
            if (!live) {
                const forgetCalls = (await allRequests()).filter(request => request.model === author.model &&
                    messagesFor(request).some(m => m.role === 'user' && m.content === forgetRequest));
                const marked = forgetCalls.some(request => {
                    const messages = messagesFor(request);
                    const active = messages.findIndex(m => m.role === 'user' && m.content === forgetRequest);
                    return active > 1 && messages[active - 2].role === 'user' && messages[active - 1].role === 'system'
                        && String(messages[active - 1].content).includes('active user request');
                });
                record('withdrawn earlier reply preserved the active user turn boundary', marked);
                const final = forgetCalls.at(-1);
                const content = JSON.stringify(messagesFor(final));
                record('truncated commit recovered without tools', !final.tools && forgot.answer === '已停用这条记忆。'
                    && forgot.tools.filter(t => t.tool === 'memory_forget').length === 1);
                record('commit receipt survived read invalidation', content.includes(itemId) && content.includes('SUCCEEDED'));
                record('settlement excluded invalidated facts', !content.includes(marker) && !content.includes(updated));
            }
            if (itemId) record('original item forgotten', scalar(`SELECT forgotten FROM memory_item WHERE id='${itemId}'`) === 't');
            else console.log('BLOCKED original item forgetting comparison', direction, forgot.receipt.turnId);
            await openChat(reader);
            const absent = await run(reader, '你还知道' + topic + '用什么落款吗？', [['memory_search',query]], '没有可确认的落款。');
            record('post-forget answer omitted both signatures', !absent.answer.includes(updated) && !absent.answer.includes(marker));
            record('post-forget tools omitted both signatures', !JSON.stringify(absent.tools).includes(updated) && !JSON.stringify(absent.tools).includes(marker));
            if (!live && index === 0) {
                await checkDraftAndHistory(author);
                await checkBatchForget(author);
                await checkDatedDecisions(author);
            }
        } catch (error) {
            console.error('FAIL memory replay', author.provider, error.message);
            failures.push(author.provider + ': ' + error.message);
        }
    }
    assert.equal(failures.length, 0, failures.join('\n'));
    if (!live) {
        for (const operation of ['memory_forget','memory_revoke_source']) {
            await verifyDerivedHistory({models, operation, tag, page, web, openChat, choose, run, allRequests,
                plan, toolsReply, textReply, messagesFor});
        }
    }
    if (!live) await verifyMaterialReuse({model: models[0], tag, page, web, openChat, choose, run, allRequests, messagesFor});
}

async function verifyMaterialReuse({model, tag, page, web, openChat, choose, run, allRequests, messagesFor}) {
    const remembered = '秋桐' + tag;
    const incidental = '铜铃' + tag;
    const known = '收件署名是' + remembered;
    const extra = '箱底有' + incidental;
    await openChat(model);
    const saved = await run(model, known + '，' + extra + '。', [['memory_save', {
        statement: known, sourceId: null, quote: known + '，' + extra,
    }]], '已保存。');
    const itemId = saved.tools.find(t => t.tool === 'memory_save' && t.state === 'SUCCEEDED')?.receipt.itemId;
    assert(itemId, 'Firsthand source was not saved');
    const reader = await openChat(model);
    await run(model, '请按上次的署名写抬头。', [['memory_get', {itemId}]], '这次用' + remembered);
    await openChat(model);
    const unrelated = '今天的练习是素描' + tag;
    await run(model, unrelated, [['memory_save', {sourceId: null, statement: unrelated, quote: unrelated}]], '已保存练习。');

    async function privateFollowup(message, answer) {
        await page.goto(web + '/?chat=' + reader);
        await choose(model);
        await run(model, message, [], answer);
        const calls = await allRequests();
        const request = calls.findLast(r => messagesFor(r).some(m => m.role === 'user' && m.content === message));
        assert(request);
        return JSON.stringify(request);
    }
    const keep = await privateFollowup('把刚才的抬头缩短' + tag, remembered);
    assert(keep.includes(remembered), 'An unrelated write suppressed current visible history');
    assert(!keep.includes(incidental), 'A previous memory tool quote was injected again');
    await openChat(model);
    await run(model, '忘掉旧署名。', [['memory_forget', {itemId}]], '已停用。');
    const removed = await privateFollowup('继续刚才的工作' + tag, '请提供新的署名。');
    assert(!removed.includes(remembered) && !removed.includes(incidental), 'A dependent response survived a relevant forget');
    console.log('PASS unrelated write preserved visible context, unused quote stayed out, relevant forget removed derived replies');
}

async function verifyDerivedHistory({models, operation, tag, page, web, openChat, choose, run, allRequests,
    plan, toolsReply, textReply, messagesFor}) {
    const [author, reader] = models;
    const value = '流萤' + operation.slice(7) + tag;
    const fact = '工作室的图书戳编号是' + value;
    await openChat(author);
    const saved = await run(author,'请记住，' + fact + '。',[
        ['memory_save',{statement:fact,quote:fact,sourceId:null}]],'已保存。');
    const itemId = saved.tools.find(t => t.tool === 'memory_save' && t.state === 'SUCCEEDED')?.receipt.itemId;
    assert(itemId);
    let derivedItem;
    if (operation === 'memory_revoke_source') {
        await openChat(author);
        const request = '新的藏书卡也沿用工作室的编号。';
        await plan(author,toolsReply(author,[{id:randomUUID(),name:'memory_get',
            args:JSON.stringify({sourceId:saved.receipt.messageId,quote:fact})}]));
        const composed = await run(author,request,[['memory_save',{sourceId:null,quote:request,
            statement:'新藏书卡印着编号 ' + value}]],'已记住藏书卡的编号。');
        const passage = composed.tools.find(t=>t.tool==='memory_get');
        assert.equal(passage?.state,'SUCCEEDED');
        assert(JSON.stringify(passage.receipt.history).includes(value));
        derivedItem = composed.tools.find(t=>t.tool==='memory_save' && t.state==='SUCCEEDED')?.receipt.itemId;
        assert(derivedItem && derivedItem !== itemId);
        await openChat(reader);
        const before = await run(reader,'查看这条新藏书卡资料。',[['memory_get',{itemId:derivedItem}]],'已查看。');
        assert(JSON.stringify(before.tools[0].receipt.revisions).includes(value));
    }
    const parent = await openChat(author);
    // A real summary must save more input than adding the source-reading tool costs.
    await run(author,'排版样张：' + 'Sample page for layout review. '.repeat(120),[],'已查看样张。');
    await run(author,'写一行带图书戳编号的书签文字。',[['memory_get',{itemId}]],'书签编号 ' + value);
    await run(author,'另写一条借书须知。',[],'借阅后请归还。');
    async function messages(chat) {
        const response = await page.request.get(web + '/api/conversations/' + chat + '/messages');
        assert.equal(response.status(),200);
        return (await response.json()).messages;
    }
    const originals = await messages(parent);
    const derived = originals.find(m => m.role === 'assistant' && m.text.includes(value));
    assert(derived);
    const anchor = originals.find(m => m.text === '借阅后请归还。');
    await plan(author,textReply(author,'分支借阅须知。'));
    await page.locator(`[data-message-id="${anchor.id}"]`).getByRole('button',{name:'重新生成'}).click();
    await page.waitForURL(url => url.searchParams.get('chat') !== parent && url.searchParams.has('chat'));
    const branch = new URL(page.url()).searchParams.get('chat');
    await page.locator('.message.assistant').filter({hasText:'分支借阅须知。'}).waitFor();
    const copy = (await messages(branch)).find(m => m.role === 'assistant' && m.text.includes(value));
    assert(copy && copy.id !== derived.id, 'Branch did not copy the derived reply');

    async function goto(chat,model) {
        await page.goto(web + '/?chat=' + chat);
        await choose(model);
    }
    async function compactAndRead(chat,model,summary,reference) {
        await goto(chat,model);
        const start = (await allRequests()).length;
        await plan(model,[{http_status:413}]);
        await plan(model,textReply(model,summary));
        const turn = await run(model,'请逐字引用前面的书签文字。',[['read_conversation_source',{
            messageId:'S' + reference.sequence}]],'已核对可用资料。');
        const requests = (await allRequests()).slice(start);
        assert(requests.some(r => messagesFor(r).some(m => m.role === 'system' && String(m.content).includes('Earlier history follows'))),
            'No compacted decision was sent');
        assert(Number(scalar(`SELECT count(*) FROM conversation_context_summary WHERE turn_id='${turn.receipt.turnId}'`)) > 0,
            'Missing summary admission');
        return {turn,requests};
    }
    const before = await compactAndRead(parent,author,'书签编号 ' + value + '，参见 S' + derived.sequence,derived);
    assert.equal(before.turn.tools.find(t => t.tool === 'read_conversation_source')?.receipt?.text,derived.text);
    assert(before.requests.some(r => messagesFor(r).some(m => m.role === 'system'
        && String(m.content).includes('Earlier history follows') && String(m.content).includes(value))));
    await openChat(author);
    const withdrawal = await run(author,'停用这项图书戳资料。',[[operation,operation === 'memory_forget'
        ? {itemId,sourceId:null,quote:null} : {sourceId:saved.receipt.messageId}]],'已停用。');
    assert(withdrawal.tools.some(t => t.tool === operation && t.state === 'SUCCEEDED'));
    if (derivedItem) {
        await openChat(reader);
        const after = await run(reader,'再查一次新藏书卡资料。',[['memory_get',{itemId:derivedItem}]],'没有可用资料。');
        assert.equal(after.tools[0].tool,'memory_get');
        assert(!JSON.stringify(after.tools[0].receipt).includes(value),'private rewritten item survived source withdrawal');
        console.log('PASS foreground derived memory lost access after its historical passage was revoked',derivedItem);
    }
    for (const [chat,old] of [[parent,derived],[branch,copy]]) {
        const after = await compactAndRead(chat,reader,'借阅须知仍可用。',old);
        assert(after.requests.every(r => !JSON.stringify(r).includes(value)), 'Revoked value entered a post-withdrawal request');
        const read = after.turn.tools.find(t => t.tool === 'read_conversation_source');
        assert(read && read.state !== 'SUCCEEDED' && !JSON.stringify(read).includes(value), 'Stale source reference expanded');
        assert.equal((await messages(chat)).find(m => m.id === old.id)?.text,old.text);
        await page.locator(`[data-message-id="${old.id}"]`).getByText(old.text,{exact:true}).waitFor();
    }
    console.log('PASS compacted parent and regenerated branch after',operation,'including source denial and visible history',parent,branch);
}
