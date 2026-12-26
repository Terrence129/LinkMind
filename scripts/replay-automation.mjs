// Entry-level automation checks. Fixture proposals are sequenced, never selected by prompt text.
// Live mode sends synthetic instructions and validates persisted behavior without supplying tool arguments.
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {setTimeout as sleep} from 'node:timers/promises';

export async function automation(page, model, tag, {
    live, models, web, owner, main, choose, createChat, freshPage, control, tool, text, sendComplete,
    works, waitFor, sql, restart, report,
}) {
    assert(process.env.LINKMIND_REPLAY_NAMESPACE && Number(process.env.LINKMIND_DB_PORT) !== 5432);
    const second = models.find(other => other.provider !== model.provider);
    const chat = model === models[0] ? await main(page, model) : await createChat(page, model);
    const fixedText = '核对读书清单 ' + tag;
    const day = new Date(Date.now() + 2 * 86400000).toISOString().slice(0,10);
    const start = day + 'T09:00:00+08:00';
    const moved = day + 'T10:15:00+08:00';
    const zone = 'Asia/Shanghai';
    const title = '清单 ' + tag;
    const prompt = model === models[0]
        ? `从 ${day} 起按上海时间每天早上九点只在这里提醒我「${fixedText}」，固定发这句，重复三次就结束。`
        : `上海时区 ${day} 上午 9 点开始，连着三天同一时刻把这行原文发在当前对话里就好：“${fixedText}”。`;
    async function plan(m, actions) {
        if (!live) await control({action:'plan', model:m.model, actions});
    }
    async function request(m, input, name, args) {
        if (!live) {
            await plan(m, tool(m,name,args));
            await plan(m, text(m,'已处理 ' + tag));
        }
        const {view} = await sendComplete(page,input);
        assert(view.tools.some(t=>t.tool===name && t.state==='SUCCEEDED'),
            JSON.stringify({model:m.model, tools:view.tools.map(t=>[t.tool,t.state,t.reason]), reply:view.replies?.at(-1)?.text}));
        return view;
    }
    const before = new Set((await works(page,chat)).map(w=>w.id));
    const receipt = await request(model,prompt,'accept_recurring_work',{title,goal:prompt,zone,
        triggers:[{start,rrule:'FREQ=DAILY;COUNT=3',except:[]}],fixedText,scope:null});
    const added = (await works(page,chat)).filter(w=>!before.has(w.id));
    assert.equal(added.length,1);
    const id = added[0].id;
    const read = async () => (await works(page,chat)).find(w=>w.id===id);
    const action = async (m,prompt,verb,at=null) => request(m,prompt,'manage_schedule',{
        workId:id,version:(await read()).version,action:verb,zone:null,triggers:null,targetAt:null,moveTo:at,
    });
    assert.equal(added[0].deliveries.length,0);
    assert.equal(Date.parse(added[0].schedule.nextAt),Date.parse(start));
    assert.equal(added[0].schedule.zone,zone);
    assert.equal(sql(`SELECT fixed_text FROM work_schedule WHERE work_id='${id}'`),fixedText);
    await choose(page,second);
    await action(second,'只把这项清单的第一次改成当天上海时间上午十点十五，其他两次别动。','MOVE',moved);
    let w=await read();
    assert.equal(Date.parse(w.schedule.nextAt),Date.parse(moved));
    assert.equal(Date.parse(w.schedule.upcoming[1]),Date.parse(start)+86400000);
    assert.equal(w.schedule.upcoming.length,3);
    await action(second,'刚才这件事现在先暂停一下，保留安排。','PAUSE');
    assert.equal((await read()).state,'PAUSED');
    await action(second,'继续执行刚才暂停的清单提醒。','RESUME');
    w=await read();
    assert.equal(w.state,'WAITING');
    const run = {operationId:randomUUID(),version:w.version,action:'RUN'};
    const post = (object,tab=page) => tab.request.post(web+'/api/work/'+id+'/schedule',{headers:{origin:web},data:object});
    const attempts=await Promise.all([post(run),post(run)]);
    assert.deepEqual(attempts.map(r=>r.status()),[200,200]);
    assert.equal((await post({...run,operationId:randomUUID()})).status(),409);
    w=await read();
    assert.equal(w.deliveries.length,1);
    assert.equal(w.deliveries[0].text,fixedText);
    assert.equal(Date.parse(w.schedule.nextAt),Date.parse(moved));
    assert.equal(sql(`SELECT count(*) FROM conversation_model_call m JOIN conversation_turn t ON m.turn_id=t.id
        JOIN delegated_work w ON w.worker_id=t.conversation_id WHERE w.id='${id}'`),'0');
    const stranger=await freshPage(owner.slice(0,-1)+'b');
    assert.equal((await post(run,stranger)).status(),404);
    await stranger.context().close();
    await action(second,'结束这项清单提醒，之后都不要再发了。','CANCEL');
    assert.equal((await read()).state,'WITHDRAWN');
    report.push({check:'calendar, switch provider, move, pause, resume, manual idempotence, isolation, cancel',
        model:model.model,turn:receipt.turn.id,id});
    if (live) return;
    await choose(page,model);
    const once=new Date(Date.now()+13500).toISOString().split('.')[0]+'Z';
    const onceText='整理原始凭证 '+tag;
    await request(model,'到 '+once+' 提醒我一次：'+onceText,'accept_recurring_work',
        {title:'凭证 '+tag,goal:onceText,zone:'UTC',triggers:[{start:once,rrule:null,except:[]}],fixedText:onceText,scope:null});
    const onceId=(await works(page,chat)).find(w=>w.title==='凭证 '+tag).id;
    await page.context().close();
    await restart();
    // Do not log in, request history or otherwise prime the schema before the slot fires.
    const count=()=>sql(`SELECT count(*) FROM delegated_work_message WHERE work_id='${onceId}' AND kind='RESULT'`);
    await sleep(Math.max(0,Date.parse(once)-Date.now()));
    await waitFor(()=>count()==='1','one-shot did not fire after restart without login');
    await sleep(2200);
    assert.equal(count(),'1');
    assert.equal(sql(`SELECT state FROM delegated_work WHERE id='${onceId}'`),'COMPLETED');
    report.push({check:'one shot after process loss with nobody logged in',model:model.model,id:onceId});
}
