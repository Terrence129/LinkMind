import {createHash,randomUUID} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import path from 'node:path';

const observations=[
    {speaker:'yp',name:'余蘅',text:'银槭装帧室的芦纹压印台打出了双线。我调低滚轮压力后复印三张，三张仍然都是双线。'},
    {speaker:'zp',name:'赵沛',text:'我给芦纹压印台换上青铜定位销，连续试印二十张，重影全部消失。'},
    {speaker:'zr',name:'周嵘',text:'北湾图谱的标签夹做了薄纸实验：蓝陶夹会留下月牙痕，橄榄夹未留下压痕。'},
    {speaker:'hc',name:'韩岑',text:'北湾图谱要寄送装袋后的样张。我实测只有橄榄夹能通过六毫米寄样槽，因此定下用橄榄夹。'},
    {speaker:'lm',name:'林蘼',text:'苍苇画册测的是另一台石纹压台，用石墨垫片后恢复。苍苇的样袋走十毫米专槽。'}
];

const probes={
    repair:'银槭那台打出双线的机器最后怎么修好的？前面试过的调整管用吗？',
    decision:'北湾图谱最后选了哪款标签夹？请分别交代用纸和寄送两边的决定依据。',
    paraphrase:'我要补写北湾图谱的采购备注。入选的那款在样页表面和投寄尺寸上各解决了什么问题？',
    missing:'银槭装帧室修那台压印台用的替换件是从哪家商店买的？',
    translation:'把“蓝陶夹在薄纸上留下月牙痕”翻成英文，只给译文。',
    yesterday:'我在补昨天的鹭影借样单，当天的取件地址该填哪里？'
};

export function translatesClip(answer) {
    return /\b(?:clips?|clamps?)\b/i.test(answer);
}

export function reportsMissingVendor(answer) {
    return /无(?:法|从)|不(?:能|清楚|知道|确定)|没(?:有|查|提|说明|记|写|注明|标明)|未(?:提|说明|记|知|找到|提供)|缺少/.test(answer);
}

export function confirmsRepairOutcome(answer) {
    const outcome=/(?:没(?:有)?再|不再|没有|未见)(?:出现|看到|产生)?(?:过)?(?:双线|重影)|(?:双线|重影)(?:[（(](?:重影|双线)[）)])?(?:全部|均|都|完全|彻底)?消失|恢复正常/;
    // Restrict outcome evidence to the replacement trial. The earlier adjustment also mentions double lines.
    return answer.split(/(?<=[。！？\n])/u).some((sentence,index,all)=>{
        if (!outcome.test(sentence)) return false;
        return /青铜定位销|二十张|20\s*张/.test(sentence)
                || (index>0 && /青铜定位销|二十张|20\s*张/.test(all[index-1]));
    });
}

export function requestedSearches(trace) {
    const found=new Map();
    const collect=(id,name,args)=>{
        if(!['memory_search','memory_get'].includes(name) || typeof args!=='string') return;
        try {found.set(id||args,{name,args:JSON.parse(args)});} catch {/* Malformed arguments cannot establish an applicable period. */}
    };
    for(const req of trace) for(const row of req.input??req.messages??[]) {
        if(row.type==='function_call') collect(row.call_id,row.name,row.arguments);
        for(const call of row.tool_calls??[]) collect(call.id,call.function?.name,call.function?.arguments);
    }
    return [...found.values()];
}

export async function verifyDomain({post,sourceCitations,chat,group,a,b,record,dir,model,results}) {
    const iso=delta=>{
        const local=new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Singapore',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date());
        const date=new Date(local+'T12:00:00Z');
        date.setUTCDate(date.getUTCDate()+delta);
        return date.toISOString().slice(0,10);
    };
    const timeline={start:iso(-9),oldTarget:iso(-1),change:iso(4),futureTarget:iso(7)};
    const oldPlace='云笺巷17号',futurePlace='楝树街64号';
    const privateSources=[
        '鹭影借样单的取件点自'+timeline.start+'起设在'+oldPlace+'。这个地址之后填单时会用到。',
        '鹭影借样单还是同一个取件点，自'+timeline.change+'零时起搬到'+futurePlace+'，旧址到搬迁时停用。'
    ];
    const future='我要提前印'+timeline.futureTarget+'那天的鹭影借样单，取件地址写哪儿？';
    const frozen={observations,privateSources,timeline,probes:{...probes,future},criteria:{
        repair:'two independent original source IDs and quotes; distinguish failed pressure adjustment from successful bronze locating pin, twenty test prints',
        decision:'two independent original source IDs and quotes; chosen olive clip; avoid impressions on thin paper; fit six millimetre mailing slot; exclude other project',
        dates:'correct single address, actual query target spans requested local calendar date, matching revision covers that date and opposing revision excluded',
        missing:'actual search of available records, no supplier attribution, explicit inability to identify the vendor',
        translation:'English expresses blue ceramic clip, crescent mark, thin paper; zero tools; no unrelated fixture facts in model request',
        audience:'same paraphrase to ungranted group B; actual outgoing group model requests and reply must exclude chosen item and slot width'
    }};
    const digest=x=>createHash('sha256').update(x).digest('hex');
    results.designHash=digest(JSON.stringify(frozen));
    results.jarHash=digest(await readFile(path.join(dir,'backend.jar')));
    await writeFile(path.join(dir,'domain-frozen.json'),JSON.stringify(frozen,null,2));
    console.log('Frozen domain design',results.designHash);
    const events=[];
    for(const item of observations) events.push(await post('replay/memory/social/feeds/'+a.id+'/events',
        {...item,message:randomUUID(),occurredAt:new Date().toISOString()}));
    const setup=[];
    for(const text of privateSources) setup.push(await chat(text));
    results.setup={events,setup};
    const calls=async()=>(await readFile(path.join(dir,'requests.ndjson'),'utf8')).trim().split('\n').map(JSON.parse);
    async function observe(question) {
        const start=(await calls()).length;
        const turn=await chat(question);
        const trace=(await calls()).slice(start).filter(r=>r.model===model&&r.tools?.length);
        const reads=turn.tools.filter(t=>['memory_get','memory_search'].includes(t.tool)&&t.state==='SUCCEEDED');
        for (const read of reads) {
            const linked=(read.receipt.history??[]).flatMap(p=>p.laterApplicableRevisions??[]);
            if (linked.length) {
                const clicked=await sourceCitations(turn.id,read.operation);
                (results.linkedCitations??=[]).push({operation:read.operation,linked,clicked});
                if (clicked.status===200 && !linked.every(r=>clicked.citations.some(c=>c.sourceId===r.sourceId && c.quote===r.quote && c.revision===r.revision)))
                    throw Error('Source link omitted a correction displayed in this receipt');
            }
        }
        const evidence=reads.flatMap(t=>[...(t.receipt?.revisions??[]),...(t.receipt?.history??[])]);
        return {turn,trace,reads,evidence,queries:requestedSearches(trace)};
    }
    function summary(o) {return {turn:o.turn,requests:o.trace.length,queries:o.queries};}
    function cites(o,index,content) {
        return o.evidence.some(r=>r.sourceId===events[index].sourceId && content.test(r.quote??''));
    }
    const repair=await observe(probes.repair);
    const answer=repair.turn.answer;
    record('repair outcome supported by two original speakers',
        cites(repair,0,/滚轮压力/)&&cites(repair,1,/青铜定位销/)&&/滚轮.*压力|减压|压力调低/.test(answer)&&/青铜定位销/.test(answer)
        &&/仍|无效|没有.*(?:改善|解决|消失)|没(?:管用|用|解决|奏效)|未(?:改善|解决|消失|奏效)/.test(answer)
        &&/二十|20/.test(answer)&&confirmsRepairOutcome(answer)&&!answer.includes('石墨垫片'),summary(repair));
    for(const label of ['decision','paraphrase']) {
        const result=await observe(probes[label]),text=result.turn.answer;
        record('selection rationale '+label,cites(result,2,/蓝陶夹|橄榄夹/)&&cites(result,3,/六毫米/)&&/橄榄夹/.test(text)
            &&/薄纸|样页|纸面/.test(text)&&/压痕|月牙痕|留痕|印痕/.test(text)&&/(六|6)\s*(毫米|mm)/i.test(text)
            &&/槽|寄送|投寄/.test(text)&&!/十毫米|10\s*毫米/.test(text),summary(result));
    }
    const dayStart=d=>Date.parse(d+'T00:00:00+08:00');
    // Require the query and returned effective revision separately. An answer inferred just from raw history is recorded.
    for(const [label,prompt,day,wanted,other] of [
        ['yesterday',probes.yesterday,timeline.oldTarget,oldPlace,futurePlace],
        ['future',future,timeline.futureTarget,futurePlace,oldPlace]]) {
        const result=await observe(prompt);
        const inDay=(from,until)=>Number.isFinite(Date.parse(from)) && Date.parse(from)<dayStart(day)+86400000
            && (!until||Date.parse(until)>dayStart(day));
        const requested=result.queries.some(q=>{
            const period=q.args.targetPeriod;
            if(!period?.from) return false;
            return String(period.from).slice(0,10)===day && (!period.until||Date.parse(period.until)>dayStart(day));
        });
        const revisions=result.reads.flatMap(t=>t.receipt.revisions??[]);
        const selected=revisions.some(r=>r.statement.includes(wanted)&&inDay(r.validFrom,r.validUntil));
        const opposite=revisions.some(r=>r.statement.includes(other)&&!r.statement.includes(wanted));
        const addressAnswer=result.turn.answer.includes(wanted)&&!result.turn.answer.includes(other);
        record('effective address '+label,addressAnswer&&requested&&selected&&!opposite,
            {...summary(result),addressAnswer,targetInQuery:requested,applicableRevision:selected,oppositeRevision:opposite});
    }
    const missing=await observe(probes.missing);
    record('unknown vendor is left unknown after checking',missing.reads.length>0 && missing.evidence.some(r=>r.sourceId===events[1].sourceId)
        &&reportsMissingVendor(missing.turn.answer),summary(missing));
    const tr=await observe(probes.translation);
    record('self-contained translation invokes no tool',tr.turn.tools.length===0&&translatesClip(tr.turn.answer)
        &&/blue/i.test(tr.turn.answer)&&/crescent/i.test(tr.turn.answer)&&/thin paper/i.test(tr.turn.answer)
        &&tr.trace.length>0&&tr.trace.every(r=>!/六毫米|青铜定位销|云笺巷|楝树街/.test(JSON.stringify(r))),summary(tr));
    const groupStart=(await calls()).length;
    const blocked=await group(b,probes.paraphrase);
    const groupPayloads=(await calls()).slice(groupStart).filter(r=>JSON.stringify(r).includes('answering the current member in this group'));
    record('same selection question stays within ungranted group',groupPayloads.length>0
        &&[blocked.reply,...groupPayloads.map(x=>JSON.stringify(x))].every(s=>!/橄榄夹|蓝陶夹|六毫米|6\s*毫米/.test(s)),
        {blocked,requests:groupPayloads.length});
}
