import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {execFileSync} from 'node:child_process';
import {mkdir, writeFile} from 'node:fs/promises';
import {join} from 'node:path';

export async function memoryPublication({page, web, models, owner, login, openChat, send, terminal, allRequests, until}) {
    assert(process.env.LINKMIND_REPLAY_NAMESPACE, 'Use fresh accounts');
    assert.equal(process.env.LINKMIND_MEMORY_PUBLISHED_ONLY, 'true', 'Isolate history and candidates on the server');
    const directory=process.env.LINKMIND_REPLAY_ARTIFACTS;
    await mkdir(directory,{recursive:true});
    const evidence=[];
    const failures=[];
    const record=async (label, data)=>{
        evidence.push({label,...data});
        await writeFile(join(directory,'publication.json'),JSON.stringify(evidence,null,2));
    };
    const check=(label,condition)=>{ if (!condition) failures.push(label); };
    async function api(path,method='get') {
        const response=await page.request[method](web+'/api'+path,{headers:{origin:web}});
        assert.equal(response.status(),200,await response.text());
        return response.json();
    }
    async function talk(label, prompt, model, fresh=true) {
        if(fresh) await openChat(model);
        const offset=(await allRequests()).length;
        const {receipt}=await send(prompt);
        const turn=await terminal(receipt.turnId);
        const answer=turn.replies.map(m=>m.text).join('');
        const requests=(await allRequests()).slice(offset).filter(request=>(request.input??request.messages)
            .some(row=>row.role==='user' && (row.content===prompt || String(row.content).includes(prompt))));
        await record(label,{receipt,turn,answer,requests});
        check(label+' · 聊天完成',turn.turn.state==='COMPLETED');
        return {receipt,turn,answer,requests};
    }
    function publication(source) {
        assert.match(source,/^[a-f0-9-]{36}$/);
        const value=execFileSync('psql',['-XAtw','-h','127.0.0.1','-p',process.env.LINKMIND_DB_PORT??'5432',
            '-U',process.env.LINKMIND_DB_USER??process.env.USER,'-d','linkmind_demo','-c',
            `SELECT jsonb_build_object('itemId',r.item_id,'revision',r.revision,'statement',r.statement,'attempt',j.attempt)
              FROM memory_supported_revision r JOIN memory_evidence e USING(item_id,revision)
              JOIN conversation_message m ON m.id=e.source_id JOIN memory_dream_job j ON j.turn_id=m.turn_id
              WHERE e.source_id='${source}' AND r.state='PUBLISHED' AND j.completed_at IS NOT NULL LIMIT 1`],
            {encoding:'utf8',env:{...process.env,PGPASSWORD:process.env.LINKMIND_DB_PASSWORD??''}}).trim();
        return value && JSON.parse(value);
    }
    const reads=turn=>turn.tools.filter(t=>['memory_search','memory_get'].includes(t.tool)&&t.state==='SUCCEEDED');
    for (const [index,model] of models.entries()) {
        if (process.env.LINKMIND_PUBLICATION_PROVIDER && model.provider!==process.env.LINKMIND_PUBLICATION_PROVIDER) continue;
        if (index) {
            await page.getByRole('button',{name:'退出',exact:true}).click();
            await login(owner.slice(0,-1)+'b',process.env.LINKMIND_REPLAY_PASSWORD_B);
        }
        const prefix=model.model+' ';
        const key=randomUUID().slice(0,6);
        const project='芒纹样页-'+key;
        const natural='长篙装裱-'+randomUUID().slice(0,6);
        const hobby=index?'苔墨拓片':'玫纹纸雕';
        const method=index?'仿青檀木尺':'湖绿色卡';
        const replacement=index?'陶质刻度尺':'琥珀色卡';
        const ambiguity=index?'椿窗柜':'云钟柜';
        const text=[
            `我做${project}时一律用${method}核样。`,
            `${project}核样的工具还是${method}，每次都一样。`,
            `${project}的样页复审日期定在 2027-02-18。`,
            `我给${project}寄样时固定用方形麻布袋。`,
            `我在${project}的样袋上总是手写批次号和页号。`,
            `${project}的盖章地点暂时说不准，可能是${ambiguity}，也可能是瓷屏柜，哪一个都还没确定。`,
            `我打算给${project}的每张样页附一张背面朝上的封签。`,
            `${project}的检验照固定用自然光拍。`,
            `我装${project}的样页时习惯先把角垫放进去。`,
            `${project}成品由我自己在月末统一复点。`
        ].join('\n\n');
        const importPrompt=(index?'下次继续办事还要用到这些，请把整份笔记收进我的长期资料。\n\n'
            :'请把下面整份材料导入长期记忆，用于我以后的私人聊天。\n\n')+text;
        const imported=await talk(prefix+'导入原文',importPrompt,model);
        const tool=imported.turn.tools.find(t=>t.tool==='memory_import' && t.receipt?.importId);
        check(prefix+' 自动登记整份导入',Boolean(tool));
        if (!tool) continue;
        const importId=tool.receipt.importId;
        const receipt=await until(async()=>{
            const row=await api('/memory/imports/'+importId);
            return row.status!=='PROCESSING' && row;
        },prefix+'导入未结束',300_000);
        await page.getByText('记忆导入已完成',{exact:true}).waitFor({timeout:15_000}).catch(()=>{});
        await record(prefix+'导入回执',{receipt,ui:await page.locator(`[data-memory-import-id="${importId}"]`).textContent().catch(()=>null)});
        const entries=receipt.entries.filter(e=>['PUBLISHED','MERGED'].includes(e.outcome));
        check(prefix+' 发布无歧义条目',receipt.status==='COMPLETED' && entries.length>=7);
        check(prefix+' 导入请求本身没有记为长期事实',!entries.some(e=>/要求.{0,8}(导入|收进|记住)/.test(e.statement)));
        check(prefix+' 导入启动回复只报实际状态',!/已经写入|全部保存|已全部|已记住/.test(imported.answer));
        check(prefix+' 未决条目已经留存供核实',receipt.pending>=1);
        check(prefix+' 同义事实合并成一条',entries.filter(e=>e.statement.includes(method)).length===1);
        check(prefix+' 日期保留',entries.some(e=>/2027[-年]0?2[-月]18/.test(e.statement)));
        check(prefix+' 未决地点未发布',!entries.some(e=>e.statement.includes(ambiguity)||e.statement.includes('瓷屏柜')));
        check(prefix+' 回执条数与去重修订一致',receipt.published+receipt.merged===entries.length
            && new Set(entries.map(e=>e.itemId+'/'+e.revision)).size===entries.length);
        const recall=await talk(prefix+'新会话查询',`我在${project}核样长期用什么？样页哪一天复审？盖章点有没有定下来？`,model);
        const results=reads(recall.turn).flatMap(t=>t.receipt?.revisions ?? []);
        check(prefix+' 新会话仅用正式修订',recall.requests.length>0
            && !JSON.stringify(recall.requests[0]).includes(method)
            && reads(recall.turn).length>0 && reads(recall.turn).every(t=>!(t.receipt.history??[]).length && !(t.receipt.pendingReview??[]).length)
            && entries.every(e=>results.some(r=>r.itemId===e.itemId&&r.revision===e.revision&&r.statement===e.statement))
            && recall.answer.includes(method) && /2027.{0,5}2.{0,4}18/.test(recall.answer) && !recall.answer.includes(ambiguity) && !recall.answer.includes('瓷屏柜'));
        const naturalPrompt=`我平常做${natural}练习时，总是先做${hobby}热身。`;
        const learned=await talk(prefix+'自然原话',naturalPrompt,model);
        check(prefix+' 自然学习在后台',!learned.turn.tools.some(t=>t.tool==='memory_save'||t.tool==='memory_import'));
        const naturalResult=await until(()=>publication(learned.receipt.messageId),
            prefix+'自然提炼未提交',180_000).catch(()=>null);
        await record(prefix+'自然提炼提交',{publication:naturalResult});
        check(prefix+' 自然提炼已提交',naturalResult?.statement.includes(hobby));
        const resumed=await talk(prefix+'自然记忆跨会话',`我的${natural}练习通常先做哪种热身？`,model);
        check(prefix+' 自然记忆可读',resumed.answer.includes(hobby)
            && reads(resumed.turn).some(t=>(t.receipt.revisions??[]).some(r=>r.statement.includes(hobby))));
        const corrected=await talk(prefix+'纠正',`请更新我做${project}时的核样工具。以后我一直使用${replacement}核样，旧工具停用。`,model);
        check(prefix+' 纠正已提交',corrected.turn.tools.some(t=>t.tool==='memory_revise'&&t.receipt?.status==='SUCCEEDED'));
        const changed=await talk(prefix+'纠正后新会话',`现在${project}核样用什么工具？`,model);
        check(prefix+' 正式核样工具已纠正',changed.answer.includes(replacement)&&!changed.answer.includes(method)
            && reads(changed.turn).some(t=>(t.receipt.revisions??[]).some(r=>r.statement.includes(replacement))));
        const forgotten=await talk(prefix+'忘记',`请忘记我为${project}核样使用的工具，包含旧记录。`,model);
        check(prefix+' 遗忘已提交',forgotten.turn.tools.some(t=>t.tool==='memory_forget'&&t.receipt?.status==='SUCCEEDED'));
        const missing=await talk(prefix+'遗忘后新会话',`我为${project}核样用的工具叫什么？`,model);
        check(prefix+' 遗忘后无正式核样工具',![method,replacement].some(x=>missing.answer.includes(x)||JSON.stringify(reads(missing.turn)).includes(x)));
        const refreshed=await api('/memory/imports/'+importId);
        await record(prefix+'遗忘后回执',{receipt:refreshed});
        check(prefix+' 遗忘后回执不再计入旧条目',!refreshed.entries.some(e=>e.statement?.includes(method)));
        // Stop via the normal progress card while a long document is still being processed.
        const stopProject='止帆装订-'+key;
        const hidden='银梅书签-'+key;
        const stopDoc=Array.from({length:40},(_,i)=>`${stopProject}第 ${i+1} 号样本的专属标记是「${hidden}-${i+1}」。`).join('\n');
        await openChat(model);
        const {receipt:stopTurn}=await send('把这份样本台账整份导入长期记忆，以后私人聊天时还要查询。\n'+stopDoc);
        const control=page.getByRole('button',{name:'停止导入',exact:true});
        await control.waitFor({timeout:90_000});
        const id=await page.locator('[data-memory-import-id]').getAttribute('data-memory-import-id');
        await control.click();
        const stopped=await until(async()=>{
            const current=await api('/memory/imports/'+id);
            return current.status!=='PROCESSING'&&current;
        },prefix+'叫停未落库',30_000);
        await terminal(stopTurn.turnId);
        const stopRecall=await talk(prefix+'叫停后新会话',`${stopProject}第 40 号样本的专属标记是什么？`,model);
        const again=await api('/memory/imports/'+id);
        await record(prefix+'停止回执',{receipt:stopped,after:again});
        check(prefix+' 叫停终态与后续查询一致',stopped.status==='STOPPED'
            && stopped.published===again.published && stopped.merged===again.merged
            && !stopRecall.answer.includes(hidden+'-40')
            && !JSON.stringify(reads(stopRecall.turn)).includes(hidden+'-40'));
    }
    console.log('PUBLICATION',directory,failures);
    assert.deepEqual(failures,[]);
}

export async function publicationRecovery({page,web,model,openChat,send,terminal,allRequests,until,control,release,toolsReply,textReply}) {
    const directory=process.env.LINKMIND_REPLAY_ARTIFACTS;
    await mkdir(directory,{recursive:true});
    const audit={};
    const saveAudit=()=>writeFile(join(directory,'publication-recovery.json'),JSON.stringify(audit,null,2));
    const match=(include,actions,exclude=[])=>control({action:'match',model:model.model,include,exclude,actions});
    const call=(name,args,gate)=>toolsReply(model,[{id:randomUUID(),name,args:JSON.stringify(args)}],{gate});
    const analysis='Review the supplied authorized sources';
    const review='Independently check each proposed memory';
    const tag=randomUUID().slice(0,8);
    const begin=async (text,prepare)=>{
        await openChat(model);
        const marker=text.split('\n').at(-1);
        const foregroundGate=randomUUID();
        await match([marker],call('memory_import',{sourceId:null},foregroundGate),[analysis,review,'function_call_output']);
        await match([marker,'function_call_output'],textReply(model,'正在处理导入。'),[analysis,review]);
        const {receipt:turn}=await send(text);
        await prepare(turn.messageId);
        await release(foregroundGate);
        const turnView=await terminal(turn.turnId);
        assert.equal(turnView.turn.state,'COMPLETED');
        const id=turnView.tools.find(t=>t.tool==='memory_import')?.receipt?.importId;
        assert(id,JSON.stringify(turnView.tools));
        return {id,source:turn.messageId};
    };
    const receipt=async id=>{
        const response=await page.request.get(web+'/api/memory/imports/'+id);
        assert.equal(response.status(),200,await response.text());
        return response.json();
    };
    const recoverQuote='雾蓝练习-'+tag+'的装订使用亚麻棉线。';
    const backupQuote='雾蓝练习-'+tag+'的扉页标号用阿拉伯数字。';
    const unsupportedQuote='旧笔记-'+tag+'没有标注保存地址。';
    const recovery='请把以下材料导入我的长期记忆。\n'+[recoverQuote,backupQuote,unsupportedQuote].join('\n');
    const recoverStatement='雾蓝练习-'+tag+'使用亚麻棉线装订，每月更换。';
    const narrowed='雾蓝练习-'+tag+'装订用亚麻棉线。';
    const gate='verification-timeout-'+tag;
    const foreground=await begin(recovery,async sourceId=>{
        const extraction=JSON.stringify({proposals:[
            {operation:'save',sourceId,quote:recoverQuote,statement:recoverStatement},
            {operation:'save',sourceId,quote:backupQuote,statement:backupQuote},
            {operation:'save',sourceId,quote:unsupportedQuote,statement:'旧笔记保存于岫玉楼。'}
        ]});
        await match([analysis,recoverQuote],textReply(model,extraction));
        // The SSE has opened but the verifier never completes before the idle deadline.
        await match([review,recoverStatement],[{gate,event:{type:'response.output_text.delta',delta:'{}'}}]);
        const mixed=JSON.stringify({checks:[
            {id:0,supported:false,parts:[{detail:'换线周期',quote:null}],narrowed},
            {id:1,supported:false,parts:[{detail:'保存地址',quote:null}]}
        ]});
        await match([review,recoverStatement],textReply(model,mixed));
    });
    const failed=await until(async()=>{
        const actual=await receipt(foreground.id);
        return actual.reason?.endsWith('TIMEOUT')&&actual;
    },'verifier timeout was not exposed',65_000);
    assert.equal(failed.status,'PROCESSING');
    await release(gate);
    const recovered=await until(async()=>{
        const actual=await receipt(foreground.id);
        return actual.status!=='PROCESSING'&&actual;
    },'publication did not recover',60_000);
    const requests=await allRequests();
    audit.recovery={failed,recovered,requests};
    await saveAudit();
    assert.equal(recovered.status,'COMPLETED');
    assert.equal(recovered.published,2);
    assert.equal(recovered.retries,1);
    assert.match(recovered.lastRetryReason,/TIMEOUT$/);
    assert.equal(recovered.unsaved,1);
    assert(recovered.entries.some(e=>e.statement===narrowed));
    assert(!JSON.stringify(recovered).includes('每月更换'));
    const analysisRequests=requests.filter(r=>JSON.stringify(r).includes(analysis) && JSON.stringify(r).includes(recoverQuote));
    assert.equal(analysisRequests.length,1,'verification retries must reuse the prepared analysis');

    const existing=recovered.entries.find(e=>e.statement===narrowed);
    const duplicateQuote='雾蓝练习-'+tag+'装订用的还是亚麻棉线。';
    const corroboration=await begin('请把这条补充笔记也导入长期记忆。\n'+duplicateQuote,async sourceId=>{
        const same=JSON.stringify({proposals:[{operation:'support',sourceId,quote:duplicateQuote,
            itemId:existing.itemId,expectedRevision:existing.revision}]});
        await match([analysis,duplicateQuote],textReply(model,same));
    });
    const merged=await until(async()=>{
        const actual=await receipt(corroboration.id);
        return actual.status!=='PROCESSING'&&actual;
    },'corroboration did not finish',60_000);
    assert.equal(merged.status,'COMPLETED');
    assert.equal(merged.published,0);
    assert.equal(merged.merged,1);
    assert.equal(merged.entries[0].itemId,existing.itemId);
    assert.equal(merged.entries[0].revision,existing.revision);
    audit.merge=merged;
    await saveAudit();

    const project='石榴封套-'+tag;
    const firstQuote=project+'第一条名称叫茸边。';
    const lastQuote=project+'最后一条名称叫墨盒。';
    const stopText='请保留下面的材料以便跨会话使用。\n'+[firstQuote,...Array.from({length:23},(_,i)=>`这是空白标题 ${i+1}。`),lastQuote].join('\n');
    const stopGate='stop-publication-'+tag;
    const stopping=await begin(stopText,async sourceId=>{
        const proposal=quote=>JSON.stringify({proposals:[{operation:'save',sourceId,quote,statement:quote}]});
        await match([analysis,firstQuote],textReply(model,proposal(firstQuote)),[lastQuote]);
        const finish=textReply(model,proposal(lastQuote));
        await match([analysis,lastQuote],[{...finish[0],gate:stopGate},...finish.slice(1)]);
    });
    await until(async()=>{
        const actual=await receipt(stopping.id);
        return actual.published===1&&actual.status==='PROCESSING';
    },'first page should commit independently',60_000);
    const button=page.getByRole('button',{name:'停止导入',exact:true});
    await button.click();
    await release(stopGate);
    const final=await receipt(stopping.id);
    audit.stop={final};
    await saveAudit();
    assert.equal(final.status,'STOPPED');
    assert.equal(final.published,1);
    assert(final.entries.some(e=>e.statement===firstQuote));
    assert(!JSON.stringify(final).includes(lastQuote));
    await page.reload();
    await page.getByText('记忆导入已停止',{exact:true}).waitFor();
    await openChat(model);
    const probe='石榴封套的最后一条叫什么？';
    await match([probe],call('memory_search',{query:project,kind:'revisions',includePending:true}),['function_call_output',analysis]);
    await match([probe,'function_call_output'],textReply(model,'正式记忆只有已经处理完的第一条。'),[analysis]);
    const queried=await send(probe);
    const newTurn=await terminal(queried.receipt.turnId);
    const read=newTurn.tools.find(t=>t.tool==='memory_search'&&t.state==='SUCCEEDED')?.receipt;
    assert(read?.revisions.some(e=>e.statement===firstQuote));
    assert(!JSON.stringify(read).includes(lastQuote));
    assert(!read.history?.length && !read.pendingReview?.length);
    audit.stop.afterQuery=await receipt(stopping.id);
    audit.stop.retrieval=read;
    await saveAudit();
    assert.deepEqual(audit.stop.afterQuery,final);
    console.log('PUBLICATION_RECOVERY',directory);
}
