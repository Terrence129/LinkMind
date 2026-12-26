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
        const {view,reply} = await sendComplete(page,input);
        assert(view.tools.some(t=>t.tool===name && t.state==='SUCCEEDED'),
            JSON.stringify({model:m.model, tools:view.tools.map(t=>[t.tool,t.state,t.reason]), reply:view.replies?.at(-1)?.text}));
        return {...view,sourceMessageId:reply.messageId};
    }
    if (process.env.LINKMIND_REPLAY_PART==='automation-memory') {
        assert(!live);
        async function store(statement) {
            const saved=await request(model,statement,'memory_save',{statement,quote:statement,fields:[]});
            return saved.tools.find(t=>t.tool==='memory_save').receipt.itemId;
        }
        const unaffected='偏好的纸张是米白色 '+tag;
        const kept=await store(unaffected);
        const revised=process.env.LINKMIND_REPLAY_REVISE==='1';
        const old=(revised?'原定周四核对书单 ':'旧的提醒内容 ')+tag;
        const saved=await request(model,old,'memory_save',{statement:old,quote:old,fields:[]});
        const source=saved.tools.find(t=>t.tool==='memory_save').receipt.itemId;
        const replacement=(revised?'主人改到周二核对书单 ':'新内容独立确认 ')+tag;
        const weekday=day=>{
            const date=new Date();
            date.setUTCDate(date.getUTCDate()+7+day-date.getUTCDay());
            date.setUTCHours(9,0,0,0);
            return date.toISOString().split('.')[0]+'Z';
        };
        const origin=await createChat(page,model);
        await plan(model,tool(model,'memory_get',{itemId:source}));
        const original=revised?weekday(4):new Date(Date.now()+14000).toISOString().split('.')[0]+'Z';
        const receipt=await request(model,'用刚才保存的提醒内容，'+original+' 提醒我一次。',
            'accept_recurring_work',{title:old,goal:old,zone:'UTC',
                triggers:[{start:original,rrule:null,except:[]}],fixedText:old,scope:null});
        assert(receipt.tools.some(t=>t.tool==='memory_get' && t.state==='SUCCEEDED'));
        const first=(await works(page,origin)).find(w=>w.title===old), id=first.id;
        const read=async()=>(await works(page,origin)).find(w=>w.id===id);
        assert.equal(Date.parse(first.schedule.nextAt),Date.parse(original));
        assert.equal(sql(`SELECT count(*) FROM delegated_work w
            JOIN conversation_tool_call op ON op.operation_id=w.accepted_operation
            JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
            JOIN conversation_memory_material d ON d.message_id=mc.assistant_message_id
            JOIN conversation_tool_call r ON r.operation_id=d.operation_id AND r.tool='memory_get'
            WHERE w.id='${id}'`),'1','accepted instruction needs its actual read receipt');
        const current=()=>sql(`SELECT work_sources_current('${id}')`);
        assert.equal(current(),'t');
        const post=(tab,data)=>tab.request.post(web+'/api/work/'+id+'/schedule',{headers:{origin:web},data});
        const stale={operationId:randomUUID(),version:first.version,action:'RUN'};
        const edit=async(at)=>request(model,'这项安排改到 '+at,'manage_schedule',
            {workId:id,version:(await read()).version,action:'EDIT',zone:'UTC',
                triggers:[{start:at,rrule:null,except:[]}],targetAt:null,moveTo:null});
        await edit(revised?weekday(2):new Date(Date.now()+86400000).toISOString().split('.')[0]+'Z');
        await createChat(page,model);
        if (revised) {
            await request(model,replacement,'memory_revise',{itemId:source,expectedRevision:1,
                statement:replacement,quote:replacement});
            await request(model,'撤回原定安排的消息作为来源。','memory_revoke_source',{sourceId:saved.sourceMessageId});
            assert.equal(sql(`SELECT revision FROM memory_supported_revision WHERE item_id='${source}'`),'2');
        } else await request(model,'忘掉旧的提醒内容。','memory_forget',{itemId:source});
        assert.equal(current(),'f','a timing change must not reauthorize revoked material');
        assert(!JSON.stringify(await read()).includes(old),'do not expose the old title or goal');
        const denied={...stale,operationId:randomUUID(),version:(await read()).version};
        assert.equal((await post(page,denied)).status(),409);
        await page.goto(web+'/?chat='+origin);
        await page.locator('#chat-title').waitFor();
        await choose(page,model);
        await request(model,'改为只提醒这句话：'+replacement,'manage_work',
            {workId:id,version:(await read()).version,action:'revise',text:replacement});
        assert.equal(current(),'f','a new goal must not restore the earlier clock');
        const at=new Date(Math.max(Date.now()+13500,revised?0:Date.parse(original)+4000)).toISOString().split('.')[0]+'Z';
        await edit(revised?weekday(2):at);
        if (revised) {
            assert.equal(new Date((await read()).schedule.nextAt).getUTCDay(),2);
            // Advance the isolated due slot, keeping the actual calendar, revision and delivery path intact.
            sql(`UPDATE work_schedule SET next_at='${at}' WHERE work_id='${id}'`);
        }
        assert.equal(current(),'t','replacement needs fresh evidence for both goal and clock');
        assert(!JSON.stringify(await read()).includes(old),'old title must stay hidden after the replacement');
        await page.context().close();
        await restart();
        const resumed=await freshPage();
        try {
            const attempts=await Promise.all([post(resumed,stale),post(resumed,stale),post(resumed,denied)]);
            assert.deepEqual(attempts.map(r=>r.status()),[409,409,409]);
            await sleep(Math.max(0,Date.parse(at)-Date.now()));
            const deliveries=()=>sql(`SELECT text FROM delegated_work_message WHERE work_id='${id}' AND kind='RESULT'`);
            await waitFor(()=>deliveries()===replacement,'expected just one new reminder');
            await sleep(2000);
            assert.equal(deliveries(),replacement);
            assert.equal(sql(`SELECT count(*) FROM work_schedule_run WHERE work_id='${id}' AND scheduled_for<>'${at}'`),'0');
            page=resumed;
            await createChat(page,model);
            const other=await request(model,'我偏好什么纸张？','memory_get',{itemId:kept});
            // The owner's UI intentionally masks a memory read receipt. Inspect just the synthetic step.
            assert.equal(sql(`SELECT receipt#>>'{revisions,0,statement}' FROM conversation_tool_call
                WHERE turn_id='${other.turn.id}' AND tool='memory_get' AND state='SUCCEEDED'`),unaffected);
            assert.equal(sql(`SELECT count(*) FROM delegated_work w JOIN conversation_turn t ON t.conversation_id=w.worker_id
                WHERE w.id='${id}'`),'0','fixed tasks must never queue a model turn');
            if (revised) {
                assert.equal(sql(`SELECT statement FROM memory_supported_revision WHERE item_id='${source}'`),replacement);
                assert.equal(sql(`SELECT count(*) FROM work_schedule_run WHERE work_id='${id}'
                    AND scheduled_for='${at}' AND recorded_at>=scheduled_for`),'1');
            }
            report.push({check:revised?'Thursday to Tuesday, source withdrawn, restart, late duplicates, unrelated fact':
                'revoked memory, retime, replace, restart, late duplicates, unrelated fact',
                model:model.model,id,oldDeliveries:0,newDeliveries:1,workerTurns:0});
        } finally {
            await resumed.context().close();
        }
        return;
    }
    if (!live) {
        // On a fresh schema there must be no schedule capable of covering up the legacy alarm-only
        // startup bug. A second provider exercises the control with existing calendar work.
        const alarm='独立闹钟-'+tag;
        const at=new Date(Date.now()+12600).toISOString();
        const receiptMarker=model.provider==='OpenAI' ? 'function_call_output' : '"role": "tool"';
        const fixture=(include,actions,exclude=[])=>control({action:'match',model:model.model,include,actions,exclude});
        await fixture([alarm],tool(model,'accept_work',{title:alarm,goal:alarm,observation:null}),
            ['You are the worker',receiptMarker]);
        await fixture([alarm,receiptMarker],text(model,'已接单'),['You are the worker']);
        await fixture(['You are the worker',alarm],tool(model,'schedule_work',{at,reason:alarm}),['scheduledFor']);
        await fixture(['You are the worker',alarm,'scheduledFor'],tool(model,'report_work',{text:'复核完成'}));
        await sendComplete(page,'请到约定时间复核'+alarm);
        const item=await waitFor(async()=> (await works(page,chat)).find(w=>w.title===alarm && w.state==='WAITING'),
            'worker did not suspend at a durable alarm');
        assert.equal(item.activeTurnId,null);
        assert.equal(Date.parse(item.wakeAt),Date.parse(at));
        const future=sql('SELECT count(*) FROM work_schedule');
        if (report.length===0) assert.equal(future,'0','use a fresh isolated schema');
        await page.context().close();
        await restart();
        await sleep(Math.max(0,Date.parse(at)-Date.now()));
        const delivered=()=>sql(`SELECT count(*) FROM delegated_work_message WHERE work_id='${item.id}' AND kind='RESULT'`);
        await waitFor(()=>delivered()==='1','alarm did not wake its Worker before login');
        assert.equal(sql(`SELECT state FROM delegated_work WHERE id='${item.id}'`),'COMPLETED');
        report.push({model:model.model,check:'cold alarm, no workspace access',id:item.id,schedules:Number(future),
            observedAfterMs:Date.now()-Date.parse(at)});
        page=await freshPage();
        await page.goto(web+'/?chat='+chat);
        await page.locator('#chat-title').waitFor();
        await choose(page,model);
        assert.equal(delivered(),'1');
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
    // A provider once sent string placeholders. Reject them, let the model correct them in
    // the same turn, and prove that only the corrected proposal changed the assignment.
    const pausedVersion=(await read()).version;
    if (!live) await plan(second,tool(second,'manage_schedule',{workId:id,version:pausedVersion,
        action:'RESUME',zone:'null',triggers:[],targetAt:'',moveTo:'null'}));
    const resumed=await action(second,'继续执行刚才暂停的清单提醒。','RESUME');
    if (!live) assert(resumed.tools.some(t=>t.tool==='manage_schedule' && t.state==='SKIPPED' && t.reason==='TOOL_ARGUMENTS'));
    w=await read();
    assert.equal(w.version,pausedVersion+1);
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
    const watchTitle='变化观察 '+tag;
    const scope={threads:[],reads:[],web:false,followUp:false,until:null,changesOnly:true,quietStart:null,quietEnd:null};
    await request(model,'从指定日期开始每天复核这份清单，仅在首次符合或重新符合时提醒我。','accept_recurring_work',
        {title:watchTitle,goal:watchTitle,zone,triggers:[{start,rrule:'FREQ=DAILY',except:[]}],fixedText:null,scope});
    const watch=async()=>(await works(page,chat)).find(w=>w.title===watchTitle);
    const key=(await watch()).id;
    const check=async(condition,coverage,expected,finish=false)=>{
        const before=await watch();
        await plan(model,tool(model,'complete_work_check',{condition,coverage,note:'当前检查 '+tag,basis:[],
            text:condition==='MATCH'?'**有变化** '+tag:null,finish}));
        const running=await page.request.post(web+'/api/work/'+key+'/schedule',{headers:{origin:web},
            data:{operationId:randomUUID(),version:before.version,action:'RUN'}});
        assert.equal(running.status(),200,await running.text());
        const state=await waitFor(async()=>{
            const item=await watch();
            return item.version>before.version && item.state!=='ACTIVE' && item;
        },'condition did not settle');
        assert.equal(state.deliveries.length,expected,JSON.stringify(state.runs.slice(0,2)));
        assert.equal(state.state,finish?'COMPLETED':'WAITING');
    };
    await check('MATCH','COMPLETE',1);
    await check('MATCH','COMPLETE',1);
    await check('UNKNOWN','PARTIAL',1);
    await check('MATCH','COMPLETE',1);
    await check('CLEAR','COMPLETE',1);
    await check('MATCH','COMPLETE',2,true);
    assert.equal(sql(`SELECT count(*) FROM work_check_note WHERE work_id='${key}'`),'6');
    report.push({check:'confirmed transition, partial coverage, silence, reset and completion',model:model.model,id:key});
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
