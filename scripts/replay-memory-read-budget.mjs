import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';

export async function memoryReadBudget({models, page, openChat, send, plan, textReply, toolsReply, terminal, allRequests, until, release}) {
    const tag = randomUUID().slice(0, 8);
    const fact = '排练地点为青松厅' + tag;
    for (const model of models) {
        await openChat(model);
        await plan(model, toolsReply(model, [{id: randomUUID(), name: 'memory_save', args: JSON.stringify({
            statement: fact, quote: fact
        })}]));
        await plan(model, textReply(model, '已记录。'));
        const saved = await terminal((await send('请记住：' + fact)).receipt.turnId);
        assert(saved.tools.some(t => t.tool === 'memory_save' && t.state === 'SUCCEEDED'));

        for (const scenario of ['available', 'unknown', 'cancel']) {
            await openChat(model);
            const prompt = '核实这次排练，并按已有资料作答。' + randomUUID();
            const query = scenario === 'available' ? fact : 'unmatched' + tag;
            const reply = scenario === 'available' ? fact : '目前没有这项记录。';
            for (let decision = 1; decision < 8; decision++) {
                await plan(model, toolsReply(model, [{id: randomUUID(), name: 'memory_search',
                    args: JSON.stringify({query})}]));
            }
            const final = textReply(model, reply);
            const gate = 'stop-read-' + randomUUID();
            if (scenario === 'cancel') final[0] = {...final[0], gate};
            await plan(model, final);
            const {turnId} = (await send(prompt)).receipt;
            const requests = () => allRequests().then(rows => rows.filter(row => row.model === model.model &&
                (row.input ?? row.messages).some(m => m.role === 'user' && m.content === prompt)));
            if (scenario === 'cancel') {
                try {
                    await until(async () => (await requests()).length === 8, 'Last decision was not reached');
                    await page.getByRole('button', {name: '停止生成'}).click();
                    assert.equal((await terminal(turnId)).turn.state, 'CANCELLED');
                } finally {
                    await release(gate);
                }
            }
            const row = await terminal(turnId);
            const calls = await requests();
            assert.equal(calls.length, 8);
            const declared = calls[0].tools.map(t => t.function ?? t);
            const search = declared.find(t => t.name === 'memory_search');
            assert.deepEqual(search.parameters.required, ['query']);
            assert.deepEqual(Object.keys(search.parameters.properties).sort(), ['asOf', 'namedSubject', 'query', 'scopeBasis', 'until']);
            assert.notEqual(search.strict, true);
            const save=declared.find(t=>t.name==='memory_save').parameters;
            assert(!('relationship' in save.properties));
            assert.deepEqual(save.required, ['statement','quote']);
            assert.deepEqual(declared.find(t=>t.name==='memory_revise').parameters.required, ['itemId','expectedRevision','statement','quote']);
            const declaresRead = request => request.tools?.some(t => ['memory_search', 'memory_get'].includes(t.name ?? t.function?.name));
            assert(calls.slice(0, -1).every(declaresRead));
            assert(!declaresRead(calls.at(-1)));
            assert((calls.at(-1).input ?? calls.at(-1).messages).some(m => m.role === 'system' &&
                m.content.includes('final decision')));
            assert.equal(row.tools.length, 7);
            assert(row.tools.every(t => t.tool === 'memory_search' && t.state === 'SUCCEEDED'));
            const found = row.tools.some(t => JSON.stringify(t.receipt.revisions).includes(fact));
            assert.equal(found, scenario === 'available');
            const answer = row.replies.map(r => r.text).join('');
            assert.equal(answer, scenario === 'cancel' ? '' : reply);
            assert.equal(row.turn.state, scenario === 'cancel' ? 'CANCELLED' : 'COMPLETED');
            console.log('PASS read budget', model.provider, scenario, turnId);
        }
    }
}
