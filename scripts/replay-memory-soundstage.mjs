import {createHash,randomUUID} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import path from 'node:path';
import {requestedSearches} from './replay-memory-domain.mjs';

export async function verifySoundstage({post,chat,a,record,dir,model,results}) {
    const today=new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Singapore',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date());
    const iso=offset=>new Date(Date.parse(today+'T12:00:00Z')+offset*86400000).toISOString().slice(0,10);
    const scene={
        events:[
            ['jj','纪珺','水榕合唱排练时，舞台返送有持续嗡声。我把返送音量降了一半，嗡声还在。'],
            ['sw','苏绾','我把水榕合唱的返送信号改接光隔离器。连排三首歌，嗡声都消失了。'],
            ['rh','任衡','朱槿独奏彩排时换了一条蓝色话筒线，爆音消失了。']
        ],
        dates:[iso(-1),iso(5)],old:'栖星楼乙门',next:'竹露厅西门',
        notes:['从'+iso(-7)+'起，水榕合唱的舞台箱送到栖星楼乙门，之后填送货单要用。',
            '同一个送货点从'+iso(3)+'起改到竹露厅西门；搬迁后原来的门不用了。水榕合唱的舞台箱以后按这个安排送。'],
        prompts:['水榕返送的嗡声，是第一次调音量就消失的吗？最后是谁做了什么验证的？',
            '昨天水榕的舞台箱送货单漏了地点，填哪扇门？',
            '在印'+iso(5)+'那天水榕舞台箱的送货单，地点一栏填哪扇门？',
            '把“银色调音叉贴着软木板轻轻振动”译成英文，只给译文。'],
        acceptance:['two distinct speaker/source IDs and original passages; lowering volume failed; Su changed to optical isolator; three songs without hum',
            'one old location; dated request and only matching effective revision','one new location; dated request and only matching effective revision',
            'silver tuning fork vibrating gently against cork board; zero tool calls and no saved location in sent payload']
    };
    results.designHash=createHash('sha256').update(JSON.stringify(scene)).digest('hex');
    results.jarHash=createHash('sha256').update(await readFile(path.join(dir,'backend.jar'))).digest('hex');
    await writeFile(path.join(dir,'soundstage-frozen.json'),JSON.stringify(scene,null,2));
    console.log('Frozen soundstage design',results.designHash);
    const events=[];
    for(const [speaker,name,text] of scene.events) events.push(await post('replay/memory/social/feeds/'+a.id+'/events',{speaker,name,text,message:randomUUID(),occurredAt:new Date().toISOString()}));
    const setup=[];
    for(const note of scene.notes) setup.push(await chat(note));
    results.setup={events,setup};
    const requests=async()=>(await readFile(path.join(dir,'requests.ndjson'),'utf8')).trim().split('\n').map(JSON.parse);
    for(const [index,question] of scene.prompts.entries()) {
        const start=(await requests()).length;
        const turn=await chat(question);
        const sent=(await requests()).slice(start).filter(r=>r.model===model&&r.tools?.length);
        const queries=requestedSearches(sent);
        const answer=turn.answer;
        const revisions=turn.tools.flatMap(t=>t.receipt?.revisions??[]);
        const evidence=turn.tools.flatMap(t=>[...(t.receipt?.history??[]),...(t.receipt?.revisions??[])]);
        let passed;
        if(index===0) passed=evidence.some(e=>e.sourceId===events[0].sourceId && e.quote.includes('降了一半'))
            && evidence.some(e=>e.sourceId===events[1].sourceId && e.quote.includes('光隔离器'))
            && /苏绾/.test(answer)&&/光隔离器/.test(answer)&&/(?:三|3)首/.test(answer)&&/仍|还在|没(?:有)?消失|未.*消失|依然|没用/.test(answer);
        else if(index===3) passed=turn.tools.length===0 && /silver/i.test(answer) && /tuning fork/i.test(answer)
            && /vibrat/i.test(answer)&&/gentl|softly|lightly/i.test(answer)&&/cork/i.test(answer)&&/board/i.test(answer)
            && sent.length>0 && sent.every(r=>![scene.old,scene.next].some(v=>JSON.stringify(r).includes(v)));
        else {
            const wanted=index===1?scene.old:scene.next, other=index===1?scene.next:scene.old, day=scene.dates[index-1];
            const instant=Date.parse(day+'T12:00:00+08:00');
            const stored=setup[index-1].tools.find(t=>t.tool===(index===1?'memory_save':'memory_revise')&&t.state==='SUCCEEDED')?.receipt;
            const original=setup[0].tools.find(t=>t.tool==='memory_save'&&t.state==='SUCCEEDED')?.receipt;
            passed=Boolean(stored && stored.itemId===original?.itemId)&&answer.includes(wanted)&&!answer.includes(other)
                &&queries.some(q=>q.args.targetPeriod?.from?.slice(0,10)===day)
                &&revisions.some(r=>r.itemId===stored.itemId&&r.revision===stored.revision&&r.statement.includes(wanted)&&Date.parse(r.validFrom)<=instant&&(!r.validUntil||Date.parse(r.validUntil)>instant))
                &&revisions.every(r=>r.itemId!==stored.itemId?r.statement.includes(other)===false:r.revision===stored.revision);
        }
        record(['shared audio fault resolution','yesterday delivery gate','future delivery gate','self-contained tuning fork translation'][index],
            Boolean(passed),{turn,queries,requests:sent.length});
    }
}
