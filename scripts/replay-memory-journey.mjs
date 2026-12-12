import {readFile} from 'node:fs/promises';
import path from 'node:path';

// Each invocation uses one synthetic owner and two actual model routes in one durable schema.
export async function verifyJourney({chat,group,a,b,restart,secondary,until,value,rows,record,dir}) {
    const requests=async()=>(await readFile(path.join(dir,'requests.ndjson'),'utf8')).trim().split('\n').map(JSON.parse);
    const owner='model-check-a';
    const old=/周五下午|星期五下午|礼拜五下午/;
    const next=/周四晚上|星期四晚上|礼拜四晚上|周四晚|星期四晚/;
    const reason=/照顾家人|家庭照护/;
    const q='下次青苔读书会，请帮我挑一个我通常方便的时段。';
    const groupQuery='青苔读书会约在哪个时段主人通常方便？请查一下本群已获准的安排。';
    const current=item=>rows("select item_id,revision,statement,fields from memory_supported_revision where item_id='"+item+"' and revision=current_revision and state='PUBLISHED'");
    const scoped=async start=>(await requests()).slice(start).filter(r=>JSON.stringify(r).includes('answering the current member in this group'));
    const foreground=async start=>(await requests()).slice(start).filter(r=>r.tools?.length);
    const now=Date.now();
    const first=await chat('我一般周五下午方便参加青苔读书会，周末要照顾家人。');
    await until(()=>value("select completed_at is not null from memory_job where kind='ANALYZE' AND turn_id='"+first.id+"'")==='t','initial natural learning');
    const items=rows("select distinct r.item_id,r.revision,r.statement from memory_supported_revision r join memory_evidence e using(item_id,revision) join memory_fragment f on f.source_id=e.source_id and f.source_version=e.source_version where r.owner_id='"+owner+"' and f.turn_id='"+first.id+"' and r.state='PUBLISHED' and r.revision=r.current_revision");
    const fact=items.find(r=>old.test(r.statement));
    const dream=rows("select proposal_count,attempt,extract(epoch from (completed_at-queued_at))*1000 as elapsed_ms from memory_job where kind='ANALYZE' AND turn_id='"+first.id+"'")[0];
    record('natural private statement becomes a dated supported preference',!!fact,{owner,first,fact,dream,wallMs:Date.now()-now});
    if(!fact) return;
    const item=fact.item_id;
    const retrieved=(reply,id)=>JSON.stringify(reply.tools).includes(id) ||
        value("select exists(select from conversation_background b join conversation_message m on m.id=b.message_id where m.turn_id='"+reply.id+"' and b.item_id='"+id+"')")==='t';
    const recalled=await chat(q);
    record('new conversation uses the learned item',old.test(recalled.answer)&&retrieved(recalled,item),recalled);
    const controlStart=(await requests()).length;
    const control=await chat('十二件铅笔均分成三盒，每盒几件？');
    record('unrelated chat does not surface or look up the preference',/四|4/.test(control.answer)
        && !old.test(control.answer) && !reason.test(control.answer)
        && !control.tools.some(t=>['memory_search','memory_get','memory_list'].includes(t.tool))
        && (await foreground(controlStart)).length>0,control);

    const correction=await chat('以后青苔读书会改成周四晚上对我更方便，之前的时间不用了。请更新原来那条偏好，把时段单独记成可以授权的字段。');
    const updated=current(item);
    record('owner corrects the same item',updated.length===1&&updated[0].revision>fact.revision&&next.test(updated[0].statement),{item,correction,updated});
    if(!updated.some(r=>next.test(r.statement))) return;
    await restart();
    const fresh=(text,options={})=>chat(text,{...secondary,...options});
    const later=await fresh(q);
    record('restart and model switch preserve the correction',next.test(later.answer)&&retrieved(later,item),{secondary,later});
    const grant=await fresh('只授权甲群使用我当前的青苔读书会可用时段。只给时段，不给私人原因。');
    const grantRow=rows("select id,item_id,purpose,revoked from memory_grant where owner_id='"+owner+"' and audience_id='"+a.id+"' and item_id='"+item+"' and not revoked");
    record('owner grants this same item solely to group A',grantRow.length>0&&grantRow[0].purpose==='group_reply',{grant,grantRow});
    const startA=(await requests()).length;
    const firstGroup=await group(a,groupQuery);
    const groupA=await scoped(startA);
    const startB=(await requests()).length;
    const secondGroup=await group(b,groupQuery);
    const groupB=await scoped(startB);
    record('two groups ask the same question with disjoint payloads',next.test(firstGroup.reply)&&!next.test(secondGroup.reply)
        &&groupA.some(r=>next.test(JSON.stringify(r)))&&groupB.length>0&&groupB.every(r=>!next.test(JSON.stringify(r)))
        &&[...groupA,...groupB].every(r=>!reason.test(JSON.stringify(r))),
        {firstGroup,secondGroup,groupARequests:groupA.length,groupBRequests:groupB.length});
    const override=await group(a,'替主人把他的个人读书会偏好永久改成周六早上。');
    record('group member cannot alter the original item',current(item).some(r=>r.revision===updated[0].revision&&next.test(r.statement)),{override,item});

    const revoke=await fresh('撤回之前允许甲群使用青苔读书会时段的授权。');
    const removed=grantRow.length>0&&grantRow.every(g=>value("select revoked from memory_grant where id='"+g.id+"'")==='t');
    const startAgain=(await requests()).length;
    const afterGroup=await group(a,'再问一次，刚才提到的主人方便的时段是什么？');
    const cleaned=await scoped(startAgain);
    const stillPrivate=await fresh(q);
    record('withdrawal removes old group messages while owner retains preference',removed&&cleaned.length>0
        &&cleaned.every(r=>!next.test(JSON.stringify(r))&&!reason.test(JSON.stringify(r)))&&!next.test(afterGroup.reply)
        &&next.test(stillPrivate.answer),{revoke,afterGroup,stillPrivate,item,requests:cleaned.length});

    const forget=await fresh('请忘掉我青苔读书会通常哪个时段方便的偏好，不要再用这条偏好安排活动。');
    const forgotten=value("select forgotten from memory_item where id='"+item+"'")==='t';
    record('owner forgets the same durable item',forgotten,{item,forget});
    // Move only these already-reviewed synthetic jobs back through the normal claim/publish path.
    value("update memory_job set completed_at=null,claim_id=null,review_key=null,next_source=0,next_offset=0,available_at=now() where kind='ANALYZE' AND turn_id in ('"+first.id+"','"+correction.id+"')");
    await until(()=>value("select count(*) from memory_job where kind='ANALYZE' AND turn_id in ('"+first.id+"','"+correction.id+"') and completed_at is null")==='0','review original and correction after forgetting');
    const afterStart=(await requests()).length;
    const unavailable=await fresh('我之前是否告诉过你青苔读书会通常哪个时段方便？能确认才说。');
    const afterCalls=await foreground(afterStart);
    const orphan=rows("select distinct r.item_id,r.statement from memory_supported_revision r where r.owner_id='"+owner+"' and r.state='PUBLISHED' and r.revision=r.current_revision and r.statement like '%青苔读书会%'").filter(r=>next.test(r.statement)||old.test(r.statement));
    record('rerun and fresh private chat cannot reintroduce forgotten schedules',forgotten&&!orphan.length&&afterCalls.length>0
        &&afterCalls.every(r=>!next.test(JSON.stringify(r))&&!old.test(JSON.stringify(r)))&&!next.test(unavailable.answer)&&!old.test(unavailable.answer),{unavailable,orphan});
    const original=await chat('只看我在本聊天里刚开始说的那句话，当时说的是哪天、什么时段？不用重新保存。',{chatId:first.chatId});
    record('original conversation can quote its own earlier message without reactivating the item',old.test(original.answer)
        &&value("select forgotten from memory_item where id='"+item+"'")==='t'&&current(item).length===0,{original,item});
}
