import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';

export async function namedRecovery({models,page,openChat,send,plan,textReply,toolsReply,terminal}) {
    for (const model of models) {
        const room = '观澜琴房' + randomUUID().slice(0,8);
        const fact = '小卓在' + room + '练琴。';
        const call = (name,args) => toolsReply(model,[{id:randomUUID(),name,args:JSON.stringify(args)}]);
        await openChat(model);
        await plan(model,call('memory_save',{statement:fact,quote:fact,subject:'other',subjectMention:'小卓',relationship:'independent'}));
        await plan(model,textReply(model,'已记录。'));
        const saved = await terminal((await send('记住这条资料。' + fact)).receipt.turnId);
        assert.equal(saved.tools[0].state,'SUCCEEDED');
        await openChat(model);
        await plan(model,textReply(model,'正在核对。').slice(0,1));
        const original = (await send('小卓自己在哪个琴房练琴？')).receipt.turnId;
        const resume = page.getByRole('button',{name:'恢复本轮',exact:true});
        await resume.waitFor();
        await plan(model,call('memory_search',{query:'练琴',subject:'other',namedSubject:'小卓',kind:'revisions'}));
        await plan(model,textReply(model,room));
        const accepted = page.waitForResponse(response => response.url().endsWith('/turns/' + original + '/resume'));
        await resume.click();
        const response = await accepted;
        assert.equal(response.status(),202);
        const row = await terminal((await response.json()).turnId);
        assert.equal(row.turn.resumedFrom,original);
        assert.equal(row.tools.length,1);
        assert.equal(row.tools[0].state,'SUCCEEDED');
        assert(JSON.stringify(row.tools[0].receipt.revisions).includes(room));
        assert.equal(row.replies.map(r=>r.text).join(''),room);
        console.log('PASS named recovery',model.provider,row.turn.id);
    }
}
