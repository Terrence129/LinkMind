import assert from 'node:assert/strict';

export async function verifyReviewPassages({reviewPages,fixtureCalls,turn,until,status,sql,click}) {
    async function operate(prompt,name,args) {
        fixtureCalls.set(prompt,{name,args});
        const {id}=await turn(prompt);
        await until(()=>sql(`select state from conversation_turn where id='${id}'`)==='COMPLETED',name+' finished');
        const record=sql(`select jsonb_build_object('operation',operation_id,'receipt',receipt,'state',state)
            from conversation_tool_call where turn_id='${id}' and tool='${name}'`);
        assert(record,'model must attempt '+name);
        return {turn:id,...JSON.parse(record)};
    }
    for (const kind of ['primary','cited','uncited','otherPage']) {
        const label='工单'+kind;
        const primary=label+'移交了样件。', cited=label+'接收台在七楼。', uncited=label+'使用木箱。';
        const independent=label+'另行登记编号。';
        const claim=label+'的样件用木箱送至七楼。';
        const pages=[];
        reviewPages.set(primary,{cited,independent,claim,pages});
        const inputs=[primary,cited,uncited];
        if(kind==='otherPage') for(let i=0;i<5;i++) inputs.push(label+'填料'+i+'。');
        inputs.push(independent);
        const archived=await turn(inputs.join('\n'));
        await until(()=>status(archived.id)==='2','two actual review proposals');
        const src=sql(`select id from conversation_message where turn_id='${archived.id}' and role='user'`);
        const item=sql(`select item_id from memory_revision where statement='${claim}'`);
        const other=sql(`select item_id from memory_revision where statement='${independent}'`);
        assert(item && other && item!==other);
        if (kind==='otherPage') {
            assert(pages.every(p=>!p.includes(independent)));
            assert.equal(sql(`select reviewed_pages from memory_dream_job where turn_id='${archived.id}'`),'2');
            const approved=await operate('确认工单交接的结论。','memory_confirm',{itemId:item,candidateRevision:1,
                expectedRevision:0,sourceId:null,quote:'确认工单交接的结论。'});
            assert.equal(approved.state,'SUCCEEDED');
        }
        const before=await operate(label+'查看结论。','memory_get',{itemId:item});
        assert(JSON.stringify(before.receipt.revisions).includes(claim));
        const first=await click(before.turn,before.operation);
        assert.equal(first.status,200);
        const quotes=(await first.json()).map(c=>c.quote);
        assert.deepEqual(quotes.sort(),[primary,cited].sort(),'only specifically cited quotations should be displayed');
        const target={primary,cited,uncited,otherPage:independent}[kind];
        const removed=await operate(label+'撤回指定资料。','memory_forget',{sourceId:src,quote:target});
        assert.equal(removed.state,'SUCCEEDED');
        const after=await operate(label+'重新核对结论。','memory_get',{itemId:item});
        assert.equal(JSON.stringify(after.receipt).includes(claim),kind==='otherPage');
        assert.equal((await click(before.turn,before.operation)).status,kind==='otherPage'?200:410);
        if (kind!=='otherPage') {
            const retained=await operate(label+'查登记要求。','memory_get',{itemId:other});
            assert(JSON.stringify(retained.receipt.revisions).includes(independent),'independently quoted fact must remain available');
        }
        console.log('PASS review provenance',kind,'before and after withdrawal',archived.id);
    }
}
