import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {mkdir,writeFile} from 'node:fs/promises';
import {join} from 'node:path';

export async function memoryLatency({live,models,page,send,openChat,plan,textReply,toolsReply,terminal}) {
    const baseline=Boolean(process.env.LINKMIND_LATENCY_BASELINE_JAR);
    const schema=process.env.LINKMIND_LATENCY_SCHEMA;
    assert.match(schema,/^mem_latency_[a-f0-9]+$/);
    const stats=[];
    const samples=live ? 3 : 20;
    const directory=process.env.LINKMIND_REPLAY_ARTIFACTS;
    await mkdir(directory,{recursive:true});
    const prompts=['为下次陶艺作品写一句介绍，自选措辞。','只改错字并原样返回这一句：陶土放在工做台上。'];
    for (const model of models) {
        for(let i=0;i<samples*(live || !baseline ? 2 : 1);i++) {
            const task=live ? i%2 : 0;
            await openChat(model);
            if (!live) {
                if (!baseline && i%2) await plan(model,toolsReply(model,[{id:randomUUID(),name:'memory_search',
                    args:JSON.stringify({query:'陶艺作品',kind:'revisions',targetPeriod:null})}]));
                await plan(model,textReply(model,'陶土在掌心慢慢成形。'));
            }
            await page.evaluate(()=>{
                window.lmFirst=null;
                document.addEventListener('submit',()=>{
                    const start=performance.now();
                    window.lmStart=start;
                    const observer=new MutationObserver(()=>{
                        if (!document.querySelector('article.assistant .message-text')?.textContent.trim()) return;
                        window.lmFirst=performance.now()-start;
                        observer.disconnect();
                    });
                    observer.observe(document.body,{childList:true,subtree:true,characterData:true});
                },{once:true,capture:true});
            });
            const {receipt}=await send(prompts[task]);
            const row=await terminal(receipt.turnId);
            assert.equal(row.turn.state,'COMPLETED');
            await page.waitForFunction(()=>window.lmFirst!==null,{},{timeout:10000});
            const browserTime=await page.evaluate(()=>({firstMs:window.lmFirst,endMs:performance.now()-window.lmStart}));
            assert.match(receipt.turnId,/^[0-9a-f-]{36}$/);
            const timings=JSON.parse(execFileSync('psql',['-XqAtw','-h','127.0.0.1','-p',process.env.LINKMIND_DB_PORT || '5432',
                '-U',process.env.LINKMIND_DB_USER || process.env.USER,'-d','linkmind_demo','-c',
                `SELECT json_build_object('calls',(SELECT json_agg(json_build_object('call',sequence,
                    'durationMs',extract(epoch FROM finished_at-started_at)*1000,'usage',usage) ORDER BY sequence)
                    FROM ${schema}.conversation_model_call WHERE turn_id='${receipt.turnId}'),
                   'lookups',(SELECT coalesce(json_agg(json_build_object('tool',t.tool,
                     'settlementMs',extract(epoch FROM t.settled_at-t.proposed_at)*1000,
                     'continuationMs',extract(epoch FROM next.started_at-t.proposed_at)*1000) ORDER BY t.step,t.batch_index),'[]')
                     FROM ${schema}.conversation_tool_call t LEFT JOIN ${schema}.conversation_model_call next
                       ON next.turn_id=t.turn_id AND next.sequence=t.step+1
                     WHERE t.turn_id='${receipt.turnId}' AND t.tool IN ('memory_search','memory_get')))`],
                {encoding:'utf8',env:{...process.env,PGPASSWORD:process.env.LINKMIND_DB_PASSWORD || ''}}));
            stats.push({provider:model.provider,model:model.model,trial:i+1,task:['open','edit'][task],turn:receipt.turnId,baseline,
                read:row.tools.some(t=>t.tool==='memory_search' || t.tool==='memory_get'),firstUseOfProvider:i===0,...timings,
                ...browserTime});
            await writeFile(join(directory,'latency.json'),JSON.stringify(stats,null,2));
        }
    }
    for (const provider of models.map(m=>m.provider)) {
        for (const task of new Set(stats.map(s=>s.task))) for (const read of [false,true]) {
            const group=stats.filter(x=>x.provider===provider && x.task===task && x.read===read);
            if(!group.length) continue;
            const measure=key=>{const times=group.map(x=>x[key]).sort((a,b)=>a-b);
                return {median:Math.round(times[Math.ceil(times.length/2)-1]),p95:times.length>=20?Math.round(times[Math.ceil(times.length*.95)-1]):null};};
            console.log('MEMORY_LATENCY',JSON.stringify({provider,task,baseline,read,n:group.length,firstMs:measure('firstMs'),endMs:measure('endMs')}));
        }
    }
}
