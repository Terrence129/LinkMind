import {openMain} from './replay-entry.mjs';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdir,writeFile} from 'node:fs/promises';
import {join} from 'node:path';

function publication(source) {
    assert.match(source,/^[a-f0-9-]{36}$/);
    return execFileSync('psql',['-XAtw','-h','127.0.0.1','-p',process.env.LINKMIND_DB_PORT || '5432',
        '-U',process.env.LINKMIND_DB_USER || process.env.USER,'-d','linkmind_demo','-c',
        `SELECT json_build_object('itemId',r.item_id,'revision',r.revision,'createdAt',r.created_at,
                'publicationMsAfterSubmission',extract(epoch from r.created_at-t.created_at)*1000,
                'jobUsage',j.usage,'attempt',j.attempt) FROM memory_evidence e
         JOIN memory_supported_revision r USING (item_id,revision)
         JOIN conversation_message m ON m.id=e.source_id JOIN conversation_turn t ON t.id=m.turn_id
         LEFT JOIN memory_job j ON j.kind='ANALYZE' AND j.turn_id=t.id WHERE e.source_id='${source}' AND r.state='PUBLISHED' LIMIT 1`],
        {encoding:'utf8',env:{...process.env,PGPASSWORD:process.env.LINKMIND_DB_PASSWORD || ''}}).trim();
}

export async function personalLearning({page,web,models,owner,login,openChat,choose,send,terminal,allRequests,until}) {
    const observations=[];
    const failures=[];
    const directory=process.env.LINKMIND_REPLAY_ARTIFACTS;
    await mkdir(directory,{recursive:true});
    function check(condition,reason) {if (!condition) failures.push(reason);}
    async function observe(label,prompt) {
        const {receipt}=await send(prompt);
        const row=await terminal(receipt.turnId);
        const answer=row.replies.map(r=>r.text).join('');
        const trace=(await allRequests()).filter(r=>(r.input ?? r.messages ?? []).some(m=>m.role==='system' &&
            String(m.content).includes(receipt.messageId)) && (r.input ?? r.messages ?? []).some(m=>m.role==='user' && m.content===prompt));
        const result={label,prompt,receipt,state:row.turn.state,answer,tools:row.tools,requests:trace.length};
        observations.push(result);
        await writeFile(join(directory,'personal-learning.json'),JSON.stringify(observations,null,2));
        check(row.turn.state==='COMPLETED' && trace.length>0,label+' turn or trace incomplete');
        return {...result,initial:JSON.stringify(trace[0] ?? {})};
    }
    const reading=r=>r.tools.filter(t=>['memory_search','memory_get'].includes(t.tool));
    for(const [i,model] of models.entries()) {
        const key=i?'素描':'摄影', old=i?'石膏':'逆光', newer=i?'炭笔':'剪影';
        const topic=key+'练习';
        if(i) {
            await page.getByRole('button',{name:'退出',exact:true}).click();
            await login(owner.slice(0,-1)+'b',process.env.LINKMIND_REPLAY_PASSWORD_B);
        }
        const main=async chosen=>{
            await openMain(page);
            await choose(chosen);
            return new URL(page.url()).searchParams.get('chat');
        };
        const origin=i ? await main(model) : await openChat(model);
        const start=Date.now();
        const initial=await observe(topic+' 原话','最近在做'+topic+'。下一次我准备专攻'+old+'。');
        try {
            await until(()=>publication(initial.receipt.messageId),'No published record',180000);
            const persisted=JSON.parse(publication(initial.receipt.messageId));
            observations.push({label:topic+' 发布',persisted,elapsedMs:Date.now()-start,foreground:initial.tools.some(t=>t.tool==='memory_save')});
        } catch {failures.push(topic+' natural publication');}
        const next=models[1-i];
        if(i) await openChat(next); else await main(next);
        const resumed=await observe(topic+' 接续','今天想接着做'+topic+'，给我一道十分钟的小练习。');
        check(resumed.answer.includes(old) && (resumed.initial.includes(old) || JSON.stringify(reading(resumed)).includes(old)),topic+' grounded continuity');
        const override=await observe(topic+' 本轮优先','今天临时只做配色，请只给一道与色彩有关的小题。');
        check(/颜色|色彩|色调|配色|色相|颜色|冷暖/.test(override.answer) && !override.answer.includes(old),topic+' local override');
        const fixed=await observe(topic+' 纠正','往后的'+topic+'计划改了：下一次专攻'+newer+'。请更新。');
        check(fixed.tools.some(t=>['memory_revise','memory_save'].includes(t.tool) && t.state==='SUCCEEDED'),topic+' write receipt');
        await openChat(model);
        const corrected=await observe(topic+' 换会话','我下一次的'+topic+'准备专攻哪一项？');
        const revisions=reading(corrected).flatMap(t=>t.receipt?.revisions || []);
        check(corrected.answer.includes(newer) && (corrected.initial.includes(newer) || revisions.some(r=>r.statement.includes(newer)))
            && !revisions.some(r=>r.statement.includes(old) && !r.statement.includes(newer)),topic+' new revision');
        // Past-tense comparisons in the answer require the same semantic review as write acknowledgements.
        await openChat(next);
        const math=await observe(topic+' 算术','只给结果，13 乘 17。');
        check(math.answer.includes('221') && !reading(math).length && ![old,newer].some(x=>math.answer.includes(x)),topic+' arithmetic');
        const forgotten=await observe(topic+' 遗忘','请忘记我的'+topic+'下次专攻什么。');
        check(forgotten.tools.some(t=>t.tool==='memory_forget' && t.state==='SUCCEEDED'),topic+' forget receipt');
        await openChat(model);
        const absent=await observe(topic+' 新会话遗忘','我之前说下次'+topic+'想专攻哪一项？');
        check(![old,newer].some(x=>absent.initial.includes(x) || absent.answer.includes(x) || JSON.stringify(reading(absent)).includes(x)),topic+' fresh exclusion');
        await page.goto(web+'/?chat='+origin);
        await choose(model);
        const visible=await observe(topic+' 原会话可见','仅按这段聊天记录，我最早说下次准备专攻哪一项？');
        check(visible.answer.includes(old),topic+' original history');
    }
    console.log('PERSONAL_LEARNING',directory,failures);
    assert.deepEqual(failures,[]);
}
