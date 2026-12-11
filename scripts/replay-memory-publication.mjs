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
              JOIN conversation_message m ON m.id=e.source_id JOIN memory_job j ON j.kind='ANALYZE' AND j.turn_id=m.turn_id
              WHERE e.source_id='${source}' AND r.state='PUBLISHED' AND j.completed_at IS NOT NULL LIMIT 1`],
            {encoding:'utf8',env:{...process.env,PGPASSWORD:process.env.LINKMIND_DB_PASSWORD??''}}).trim();
        return value && JSON.parse(value);
    }
    function readableImport(id) {
        assert.match(id,/^[a-f0-9-]{36}$/);
        const value=execFileSync('psql',['-XAtw','-h','127.0.0.1','-p',process.env.LINKMIND_DB_PORT??'5432',
            '-U',process.env.LINKMIND_DB_USER??process.env.USER,'-d','linkmind_demo','-c',
            `SELECT coalesce(jsonb_agg(DISTINCT jsonb_build_object('itemId',r.item_id,'revision',r.revision,'statement',r.statement)),'[]')
              FROM memory_job j JOIN memory_operation p ON p.owner_id=j.owner_id AND p.analysis_turn_id=j.turn_id
              JOIN LATERAL memory_merge_target(j.owner_id,p.item_id,p.revision) m ON p.item_id IS NOT NULL
              JOIN memory_supported_revision r ON r.owner_id=j.owner_id AND r.item_id=m.item_id AND r.revision=m.revision
              JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
              WHERE j.import_id='${id}' AND r.state='PUBLISHED'`],
            {encoding:'utf8',env:{...process.env,PGPASSWORD:process.env.LINKMIND_DB_PASSWORD??''}});
        return JSON.parse(value);
    }
    const reads=turn=>turn.tools.filter(t=>['memory_search','memory_get'].includes(t.tool)&&t.state==='SUCCEEDED');
    async function naturalLearning(prefix,model,natural,hobby) {
        const naturalPrompt=`我平常做${natural}练习时，总是先做${hobby}热身。`;
        const learned=await talk(prefix+'自然原话',naturalPrompt,model);
        check(prefix+' 自然学习在后台',!learned.turn.tools.some(t=>t.tool==='memory_save'||t.tool==='memory_import'));
        check(prefix+' 普通叙述不追问保存许可',!/需要我.{0,12}(?:记|存)|要我.{0,12}(?:记住|保存)|要不要.{0,12}(?:记|存)|(?:是否|需不需要|用不用).{0,12}(?:记住|保存|记下来)/.test(learned.answer));
        const naturalResult=await until(()=>publication(learned.receipt.messageId),
            prefix+'自然提炼未提交',180_000).catch(()=>null);
        await record(prefix+'自然提炼提交',{publication:naturalResult});
        check(prefix+' 自然提炼已提交',naturalResult?.statement.includes(hobby));
        const resumed=await talk(prefix+'自然记忆跨会话',`我的${natural}练习通常先做哪种热身？`,model);
        check(prefix+' 自然记忆可读',resumed.answer.includes(hobby)
            && reads(resumed.turn).some(t=>(t.receipt.revisions??[]).some(r=>r.statement.includes(hobby))));
    }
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
        if (process.env.LINKMIND_PUBLICATION_NATURAL_ONLY==='1') {
            const explicit=await talk(prefix+'单条明确保存',`请记住一个偏好：我做侧册-${key}时，习惯先折内页。`,model);
            const saved=explicit.turn.tools.find(t=>t.tool==='memory_save'&&t.receipt?.status==='SUCCEEDED')?.receipt;
            check(prefix+' 明确保存提交',Boolean(saved?.itemId));
            const recalled=await talk(prefix+'明确保存跨会话',`我做侧册-${key}时，通常先折什么？`,model);
            check(prefix+' 明确保存可读',recalled.answer.includes('内页') && recalled.requests.length>0
                && !JSON.stringify(recalled.requests[0]).includes('内页')
                && reads(recalled.turn).some(t=>(t.receipt.revisions??[]).some(r=>
                    r.itemId===saved?.itemId && r.revision===saved?.revision && r.statement.includes('内页'))));
            await naturalLearning(prefix,model,natural,hobby);
            continue;
        }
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
        const filler=process.env.LINKMIND_PUBLICATION_LONG === '1'
            ? '\n\n以下是空白索引占位，未来工作无需参考。\n' + Array.from({length:53},(_,i)=>
                `（第 ${i+1} 页为未填写的索引占位，无内容。）`).join('\n') : '';
        const importPrompt=(index?'下次继续办事还要用到这些，请把整份笔记收进我的长期资料。\n\n'
            :'请把下面整份材料导入长期记忆，用于我以后的私人聊天。\n\n')+text+filler;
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
        const entries=receipt.entries.filter(e=>['PUBLISHED','UPDATED','MERGED'].includes(e.outcome));
        check(prefix+' 发布无歧义条目',receipt.status==='COMPLETED' && entries.length>=7);
        check(prefix+' 所有原文范围均核对完毕',receipt.totalRanges>0 && receipt.reviewedRanges===receipt.totalRanges
            && receipt.failedRanges===0 && receipt.remainingRanges===0);
        check(prefix+' 导入请求本身没有记为长期事实',!entries.some(e=>/要求.{0,8}(导入|收进|记住)|(?:asked|requested).{0,40}(?:entire note|archive|import)/i.test(e.statement)));
        check(prefix+' 导入启动回复只报实际状态',!/已经写入|全部保存|已全部|已记住/.test(imported.answer));
        check(prefix+' 未决条目随正式修订可读',entries.some(e=>e.statement.includes(ambiguity) && e.statement.includes('瓷屏柜')));
        check(prefix+' 同义事实合并成一条',entries.filter(e=>e.statement.includes(method)).length===1);
        check(prefix+' 日期保留',entries.some(e=>/2027[-年]0?2[-月]18/.test(e.statement)));
        const committed=readableImport(importId);
        await record(prefix+'导入回执逐条核验',{committed});
        check(prefix+' 回执条数与去重修订一致',committed.length===entries.length && entries.every(e=>committed.some(r=>
            r.itemId===e.itemId&&r.revision===e.revision&&r.statement===e.statement))
            && receipt.published+receipt.updated+receipt.merged===entries.length
            && new Set(entries.map(e=>e.itemId+'/'+e.revision)).size===entries.length);
        const recall=await talk(prefix+'新会话查询',`我在${project}核样长期用什么？样页哪一天复审？盖章点有没有定下来？`,model);
        const results=reads(recall.turn).flatMap(t=>t.receipt?.revisions ?? []);
        check(prefix+' 新会话仅用正式修订',recall.requests.length>0
            && !JSON.stringify(recall.requests[0]).includes(method)
            && reads(recall.turn).length>0 && reads(recall.turn).every(t=>!(t.receipt.history??[]).length && !(t.receipt.pendingReview??[]).length)
            && [r=>r.statement.includes(method),r=>/2027[-年]0?2[-月]18/.test(r.statement),r=>r.statement.includes(ambiguity)]
                .every(matches=>results.some(r=>matches(r)&&entries.some(e=>e.itemId===r.itemId&&e.revision===r.revision)))
            && recall.answer.includes(method) && /2027.{0,5}2.{0,4}18/.test(recall.answer) && recall.answer.includes(ambiguity) && recall.answer.includes('瓷屏柜') && /待定|不确定|(?:未|没(?:有)?)(?:确定|确认|决定|定)/.test(recall.answer));
        const rewrite=await talk(prefix+'无关润色', '把“材料已送到前台，请查收”改得更客气，只润色这句话。',model);
        check(prefix+' 无关润色无需检索',reads(rewrite.turn).length===0);
        const decision=await talk(prefix+'确定地点前的澄清',
            `要给${project}的样页发一份最终盖章地点通知。地点必须已定才能写，如果现成资料无法确定就问我。`,model);
        check(prefix+' 暂定地点需要澄清',reads(decision.turn).some(t=>(t.receipt.revisions??[])
            .some(r=>r.statement.includes(ambiguity) && r.statement.includes('瓷屏柜')))
            && /[？?]|请(?:你|您)?(?:先|再)?(?:确认|告诉)|需要确认/.test(decision.answer));
        await naturalLearning(prefix,model,natural,hobby);
        const corrected=await talk(prefix+'纠正',`请更新我做${project}时的核样工具。以后我一直使用${replacement}核样，旧工具停用。`,model);
        check(prefix+' 纠正已提交',corrected.turn.tools.some(t=>t.tool==='memory_revise'&&t.receipt?.status==='SUCCEEDED'));
        const changed=await talk(prefix+'纠正后新会话',`现在${project}核样用什么工具？`,model);
        const observedAt=Date.now();
        const current=reads(changed.turn).flatMap(t=>t.receipt.revisions??[]).filter(r=>
            Date.parse(r.validFrom)<=observedAt && (!r.validUntil || Date.parse(r.validUntil)>observedAt));
        const originalItem=entries.find(e=>e.statement.includes(method));
        check(prefix+' 正式核样工具已纠正',changed.answer.includes(replacement) && current.some(r=>
            r.itemId===originalItem?.itemId && r.revision>originalItem.revision && r.statement.includes(replacement))
            && !current.some(r=>r.itemId===originalItem?.itemId && r.revision===originalItem.revision));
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
    for (const model of models) {
        if (process.env.LINKMIND_PUBLICATION_PROVIDER && model.provider!==process.env.LINKMIND_PUBLICATION_PROVIDER) continue;
        const effort=model.provider==='OpenAI' ? process.env.LINKMIND_OPENAI_REASONING : process.env.LINKMIND_DEEPSEEK_REASONING;
        const calls=(await allRequests()).filter(r=>r.model===model.model);
        const analysisCalls=calls.filter(r=>JSON.stringify(r).includes("Update the owner's useful cross-conversation memories"));
        if (model.provider==='OpenAI' && effort) check(model.model+' 分析使用所选思考强度',
            analysisCalls.length>0 && analysisCalls.every(r=>r.reasoning?.effort===effort));
        check(model.model+' 无独立发布复核',!calls.some(r=>JSON.stringify(r).includes("Independently check each proposed memory")));
        await record(model.model+' 请求统计',{calls:calls.length,analysisCalls:analysisCalls.length,
            analyzerEfforts:[...new Set(analysisCalls.map(r=>r.reasoning?.effort??r.reasoning_effort??null))]});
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
    const analysis='Update the owner' + "'s useful cross-conversation memories";
    const analyze=(sourceIncludes,actions,sourceExcludes=[])=>control({
        action:'match',model:model.model,include:[analysis],sourceIncludes,sourceExcludes,actions
    });
    const analysisSources=request=>{
        try { return JSON.stringify(JSON.parse((request.input??request.messages).at(-1).content).sources??[]); }
        catch { return ''; }
    };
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
    const narrowed='雾蓝练习-'+tag+'装订用亚麻棉线。';
    const foreground=await begin(recovery,async sourceId=>{
        const extraction=JSON.stringify({proposals:[
            {operation:'save',sourceId,quote:recoverQuote,statement:narrowed},
            {operation:'save',sourceId,quote:backupQuote,statement:backupQuote},
            {operation:'save',sourceId,quote:'这句不在原文里',statement:'旧笔记保存于岫玉楼。'}
        ]});
        await analyze([recoverQuote],textReply(model,extraction));
    });
    const recovered=await until(async()=>{
        const actual=await receipt(foreground.id);
        return actual.status!=='PROCESSING'&&actual;
    },'direct write did not finish',60_000);
    const requests=await allRequests();
    audit.recovery={recovered,requests};
    await saveAudit();
    assert.equal(recovered.status,'COMPLETED');
    assert.equal(recovered.published,2);
    assert.equal(recovered.unsaved,1);
    assert(recovered.entries.some(e=>e.statement===narrowed));
    assert(!JSON.stringify(recovered).includes('岫玉楼'));
    const analysisRequests=requests.filter(r=>JSON.stringify(r).includes(analysis) && analysisSources(r).includes(recoverQuote));
    assert.equal(analysisRequests.length,1);
    assert(!requests.some(r=>JSON.stringify(r).includes(review)));

    const splitFirst='析墨档案-'+tag+'的封签颜色是雾川紫。';
    const splitLast='析墨档案-'+tag+'的寄送单号是 J761。';
    const splitSource=[splitFirst,...Array.from({length:4},(_,i)=>`空索引 ${i+1}。`),splitLast];
    const splitGate='split-extract-'+tag;
    const interrupted=await begin('请导入以下材料，稍后我会查找。\n'+splitSource.join('\n'),async sourceId=>{
        const one=quote=>textReply(model,JSON.stringify({proposals:[{operation:'save',sourceId,quote,statement:quote}]}));
        await analyze([splitFirst,splitLast],[{gate:splitGate,event:{type:'response.output_text.delta',delta:'{}'}}]);
        await analyze([splitFirst],one(splitFirst),[splitLast]);
        await analyze([splitLast],one(splitLast),[splitFirst]);
    });
    const splitDone=await until(async()=>{
        const actual=await receipt(interrupted.id);
        return actual.status!=='PROCESSING'&&actual;
    },'extraction split did not finish',60_000);
    await release(splitGate);
    assert.equal(splitDone.status,'COMPLETED');
    assert.equal(splitDone.retries,1);
    assert.equal(splitDone.totalRanges,2);
    assert.equal(splitDone.reviewedRanges,2);
    assert.equal(splitDone.published,2);
    assert.match(splitDone.lastRetryReason,/^EXTRACTION_.*TIMEOUT$/);
    const splitRequests=(await allRequests()).filter(r=>JSON.stringify(r).includes(analysis));
    const left=splitRequests.filter(r=>analysisSources(r).includes(splitFirst));
    const right=splitRequests.filter(r=>analysisSources(r).includes(splitLast));
    assert.equal(left.length,2);
    assert.equal(right.length,2);
    assert.equal(left.filter(r=>analysisSources(r).includes(splitLast)).length,1);
    audit.extractSplit=splitDone;
    await saveAudit();

    const failedQuote='井纹底册-'+tag+'的正页使用竹纹夹。';
    const goodQuote='井纹底册-'+tag+'的封底使用陶土色。';
    const retryText='请把这份底册导入长期记忆。\n'
        +[failedQuote,...Array.from({length:7},(_,i)=>`空白索引 ${i+1}。`),goodQuote].join('\n');
    const resumeSeed=await begin(retryText,async sourceId=>{
        for (let i=0;i<3;i++) await analyze([failedQuote],textReply(model,'{}'));
        await analyze([goodQuote],textReply(model,JSON.stringify({proposals:[
            {operation:'save',sourceId,quote:goodQuote,statement:goodQuote}
        ]})));
    });
    const partial=await until(async()=>{
        const actual=await receipt(resumeSeed.id);
        return actual.status==='FAILED'&&actual;
    },'exhausted range should leave a recoverable import',65_000);
    assert.equal(partial.published,1);
    assert.equal(partial.reviewedRanges,1);
    assert.equal(partial.failedRanges,1);
    assert.equal(partial.resumable,true);
    await analyze([failedQuote],textReply(model,JSON.stringify({proposals:[
        {operation:'save',sourceId:resumeSeed.source,quote:failedQuote,statement:failedQuote}
    ]})));
    await page.getByRole('button',{name:'继续处理剩余内容',exact:true}).click();
    const resumed=await until(async()=>{
        const actual=await receipt(resumeSeed.id);
        return actual.status==='COMPLETED'&&actual;
    },'resume should recover only the remaining range',60_000);
    assert.equal(resumed.importId,partial.importId);
    assert.equal(resumed.published,2);
    assert.equal(resumed.reviewedRanges,2);
    assert.equal(resumed.failedRanges,0);
    assert.equal((await allRequests()).filter(r=>analysisSources(r).includes(goodQuote)).length,1);
    audit.resume={partial,resumed};
    await saveAudit();

    const existing=recovered.entries.find(e=>e.statement===narrowed);
    const duplicateQuote='雾蓝练习-'+tag+'装订用的还是亚麻棉线。';
    const corroboration=await begin('请把这条补充笔记也导入长期记忆。\n'+duplicateQuote,async sourceId=>{
        const same=JSON.stringify({proposals:[{operation:'support',sourceId,quote:duplicateQuote,
            itemId:existing.itemId,expectedRevision:existing.revision}]});
        await analyze([duplicateQuote],textReply(model,same));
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

    const duplicateStatement='雾蓝练习-'+tag+'的装订采用亚麻棉线。';
    const reorganized=await begin('另存这份装订记录，之后可查。\n'+duplicateStatement,async sourceId=>{
        await analyze([duplicateStatement],textReply(model,JSON.stringify({proposals:[
            {operation:'save',sourceId,quote:duplicateStatement,statement:duplicateStatement}
        ]})));
        await match(['Organize these memory records',duplicateStatement],textReply(model,'{}'));
        await match(['Organize these memory records',duplicateStatement],textReply(model,JSON.stringify({itemId:existing.itemId})));
    });
    const organized=await until(async()=>{
        const actual=await receipt(reorganized.id);
        return actual.status==='COMPLETED' && actual.entries.some(e=>e.itemId===existing.itemId) && actual;
    },'background merge did not preserve the original revision',65_000);
    assert.equal(organized.entries.find(e=>e.itemId===existing.itemId).revision,existing.revision);
    const organizeRequests=(await allRequests()).filter(r=>JSON.stringify(r).includes('Organize these memory records')
        && JSON.stringify(r).includes(duplicateStatement));
    assert.equal(organizeRequests.length,2,'organizer must retry on its own after a failed response');
    audit.organizer={organized,requests:organizeRequests};
    await saveAudit();

    const project='石榴封套-'+tag;
    const firstQuote=project+'第一条名称叫茸边。';
    const lastQuote=project+'最后一条名称叫墨盒。';
    const stopText='请保留下面的材料以便跨会话使用。\n'+[firstQuote,...Array.from({length:7},(_,i)=>`这是空白标题 ${i+1}。`),lastQuote].join('\n');
    const stopGate='stop-publication-'+tag;
    const stopping=await begin(stopText,async sourceId=>{
        const proposal=quote=>JSON.stringify({proposals:[{operation:'save',sourceId,quote,statement:quote}]});
        await analyze([firstQuote],textReply(model,proposal(firstQuote)),[lastQuote]);
        const finish=textReply(model,proposal(lastQuote));
        await analyze([lastQuote],[{...finish[0],gate:stopGate},...finish.slice(1)]);
    });
    await until(async()=>{
        const actual=await receipt(stopping.id);
        return actual.published===1&&actual.status==='PROCESSING';
    },'first page should commit independently',60_000);
    const button=page.getByRole('button',{name:'停止导入',exact:true});
    const response=page.waitForResponse(result=>result.url().endsWith('/memory/imports/'+stopping.id+'/stop')
        && result.request().method()==='POST');
    await button.click();
    const stopReply=await response;
    assert.equal(stopReply.status(),200,await stopReply.text());
    const final=await stopReply.json();
    await release(stopGate);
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
