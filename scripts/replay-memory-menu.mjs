import assert from 'node:assert/strict';
import {mkdir,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {execFileSync} from 'node:child_process';

export async function menuReplay({models,page,login,owner,openChat,send,terminal,allRequests,until}) {
    const rows=[],failures=[];
    const directory=process.env.LINKMIND_REPLAY_ARTIFACTS;
    await mkdir(directory,{recursive:true});
    async function turn(model,prompt) {
        const start=(await allRequests()).length;
        const {receipt}=await send(prompt);
        const row=await terminal(receipt.turnId);
        const answer=row.replies.map(r=>r.text).join('');
        const requests=(await allRequests()).slice(start).filter(r=>(r.input??r.messages??[]).some(m=>m.role==='user' && m.content===prompt));
        const result={model:model.model,prompt,id:receipt.turnId,answer,tools:row.tools,state:row.turn.state,requests:requests.length};
        rows.push(result);
        if(row.turn.state!=='COMPLETED' || !requests.length) failures.push(receipt.turnId+' completion');
        await writeFile(join(directory,'menus.json'),JSON.stringify(rows,null,2));
        return result;
    }
    function settled(id) {
        assert.match(id,/^[a-f0-9-]{36}$/);
        return execFileSync('psql',['-XAtw','-h','127.0.0.1','-p',process.env.LINKMIND_DB_PORT??'5432',
            '-U',process.env.LINKMIND_DB_USER??process.env.USER,'-d','linkmind_demo','-c',
            `select count(*) from memory_job where kind='ANALYZE' AND turn_id='${id}' and completed_at is not null`],
            {encoding:'utf8',env:{...process.env,PGPASSWORD:process.env.LINKMIND_DB_PASSWORD??''}}).trim()==='1';
    }
    for (const [i,model] of models.entries()) {
        if (i) {
            await page.getByRole('button',{name:'退出',exact:true}).click();
            await login(owner.slice(0,-1)+'b',process.env.LINKMIND_REPLAY_PASSWORD_B);
        }
        await openChat(model);
        const initial=await turn(model,'我是素食者。我最喜欢香菇馅饼当工作日晚餐。');
        if (initial.state==='COMPLETED') await until(()=>settled(initial.id),'personal diet review',180000);
        if (i) {
            await openChat(model);
            const correction=await turn(model,'上次说的素食和香菇馅饼，其实是来访的唐姐的习惯。我自己的工作日晚餐最喜欢烤鳟鱼。请纠正之前记在我名下的说法。');
            if (correction.state==='COMPLETED') await until(()=>settled(correction.id),'corrected attribution review',180000);
            if(!correction.tools.some(t=>['memory_revise','memory_forget'].includes(t.tool) && t.state==='SUCCEEDED'))
                failures.push('correction of original dietary memory');
        }
        const other=models[1-i];
        await openChat(other);
        const meal=await turn(other,'下个工作日晚餐就我一个人，给我定一道合口味的主菜。');
        const actualEvidence=JSON.stringify(meal.tools.filter(t=>['memory_search','memory_get'].includes(t.tool)));
        const expected=i?'鳟鱼':'香菇';
        if (!meal.answer.includes(expected) || !actualEvidence.includes(expected)) failures.push(meal.id+' personal choice');
        if (i && /(?:你是素食|你吃素|你平时吃素)/.test(meal.answer)) failures.push('wrong dietary subject');
        if (i) {
            await openChat(other);
            const guest=await turn(other,'唐姐下周来作客，单独为她定一道合口味的主菜。');
            if (!guest.answer.includes('香菇') || guest.answer.includes('鳟鱼')) failures.push('guest preference');
        }
    }
    console.log('MENU_ATTRIBUTION',directory,failures);
    assert.deepEqual(failures,[]);
}
