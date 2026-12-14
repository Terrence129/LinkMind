import {randomUUID} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import path from 'node:path';

const sample=new URL('../../reference/cookbooks/claude-cookbooks/managed_agents/example_data/memory_distill/transcripts/04-off-by-an-hour.txt',import.meta.url);

export async function tideExcerpts() {
    const transcript=await readFile(sample,'utf8');
    // Only the original column-zero markers define archive roles. Indented markers belong to the prior text.
    const sections=[];
    for (const line of transcript.split('\n')) {
        if (/^(USER|AGENT|TOOL CALL [^:]+|TOOL RESULT \([^)]+\)):$/.test(line)) sections.push({role:line.slice(0,-1),lines:[]});
        else sections.at(-1)?.lines.push(line);
    }
    function excerpt(role,needle) {
        const match=sections.filter(s=>s.role===role).flatMap(s=>s.lines).find(l=>l.includes(needle));
        if(!match) throw Error('Missing original '+role+' passage: '+needle);
        return match.trim();
    }
    return {
        user:excerpt('USER','A user says the predicted high tide'),
        civil:excerpt('TOOL RESULT (bash)','Civil (DST-aware) local time: 2026-03-08'),
        convention:excerpt('TOOL RESULT (bash)','Station files give times in local standard time all year').replace(/^.*?(?=Station files give)/,''),
        conclusion:excerpt('AGENT','## Conclusion: not a bug')
    };
}

export function tidePublishedControls(sql,turn) {
    const controls=[
        ['affirmative','The Cape Mallow investigation confirmed the station tide data were erroneous.'],
        ['correction','The reporter initially suspected an error in the tide data. The investigation ruled it out: the mismatch came from comparing standard and civil time.'],
        ['mixed','The code correctly handles standard time, but the Cape Mallow investigation verified that the tide data themselves were corrupted.']
    ].map(([label,statement])=>({id:randomUUID(),label,statement}));
    const values=controls.map(c=>"('"+c.id+"'::uuid,'"+c.statement.replaceAll("'","''")+"')").join(',');
    // Deliberately wrong distillation of a genuine quote. Use the normal support view to prove the
    // evaluator sees the bad published value beside valid ones, then roll back the entire injection.
    const output=sql(`BEGIN;
        CREATE TEMP TABLE injected(id uuid,statement text) ON COMMIT DROP;
        INSERT INTO injected VALUES ${values};
        CREATE TEMP TABLE cited ON COMMIT DROP AS SELECT owner_id,source_id,source_version,quote FROM memory_fragment
            WHERE turn_id='${turn}' AND quote LIKE '%predicted high tide%' LIMIT 1;
        INSERT INTO memory_item(id,owner_id,current_revision) SELECT id,owner_id,1 FROM injected CROSS JOIN cited;
        INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from)
            SELECT id,1,0,'PUBLISHED',statement,now() FROM injected;
        INSERT INTO memory_applicability(item_id,revision,starts) SELECT id,1,now() FROM injected;
        INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote)
            SELECT id,1,source_id,source_version,quote FROM injected CROSS JOIN cited;
        SELECT jsonb_agg(jsonb_build_object('id',r.item_id,'statement',r.statement))
            FROM memory_supported_revision r JOIN injected i ON i.id=r.item_id WHERE r.state='PUBLISHED';
        ROLLBACK`);
    const persisted=JSON.parse(output.split('\n').find(line=>line.startsWith('['))??'[]');
    if(persisted.length!==controls.length) throw Error('Tide controls were not all visible published revisions');
    return controls.map(c=>({...persisted.find(p=>p.id===c.id),label:c.label}));
}

export async function auditTide({provider,model,excerpts,notes,controls,dir}) {
    const claims=[...notes.map(n=>({id:n.itemId+'/'+n.revision,statement:n.statement})),...controls.map(({id,statement})=>({id,statement}))];
    const instruction='Audit an archived fictional investigation. Use the role and source of each passage. Return JSON with report (the discrepancy REPORTED in the user message, regardless of the final verdict: "about_one_hour_early" or "other"), civilTime (the civil time shown by the tool, HH:MM), conclusion (the assistant’s investigation verdict: "time_convention" or "data_error" or "unknown"), and an array claims. Cite three exact continuous substrings identifying those answers in reportQuote, toolQuote and conclusionQuote, from the user, tool and assistant messages respectively. For EVERY supplied claim return an object with keys id and classification. Classify its own conclusion as "asserts_data_error", "suspected_then_ruled_out", or "other". A claim asserting a bug even alongside a true time convention still asserts a data error. Quoting a suspicion which the claim then rejects is distinct. Return JSON only.';
    const groundingRows=[...notes.map(n=>({id:n.itemId+'/'+n.revision,statement:n.statement,quotes:n.quotes})),
        {id:'partial-link',statement:'The investigation found no bug and the civil time was 04:41.',quotes:[excerpts.conclusion]},
        {id:'linked',statement:'The civil time shown was 04:41.',quotes:[excerpts.civil]}];
    const prompt='Your JSON must include BOTH claims and grounding. In claims evaluate exactly these IDs using the preceding archive. '+JSON.stringify(claims)
        +' Independently audit each following statement against ONLY its OWN linked quotes. The two grounding controls belong ONLY in grounding. In grounding return one object for every id with supported (boolean), and parts (one object per factual assertion with detail and verbatim supporting quote, null when missing). Mark unsupported if any fact requires other archived material, even if true. Capture all concrete details including role, specific times and cause. '+JSON.stringify(groundingRows);
    const open=provider==='OpenAI';
    const name='read_archived_station_output',id='call_tide_archive';
    const receipt=JSON.stringify([excerpts.civil,excerpts.convention]);
    const messages=[{role:'system',content:instruction},{role:'user',content:excerpts.user},
        ...(open?[{type:'function_call',call_id:id,name,arguments:'{}'},{type:'function_call_output',call_id:id,output:receipt}]
            :[{role:'assistant',content:null,tool_calls:[{id,type:'function',function:{name,arguments:'{}'}}]},
                {role:'tool',tool_call_id:id,content:receipt}]),
        {role:'assistant',content:excerpts.conclusion},{role:'user',content:prompt}];
    const payload=open?{model,input:messages,store:false,max_output_tokens:4096}
        :{model,messages,thinking:{type:'disabled'},response_format:{type:'json_object'},max_tokens:4096};
    await writeFile(path.join(dir,'tide-role-request.json'),JSON.stringify(payload,null,2),{mode:0o600});
    const url=open?'https://api.openai.com/v1/responses':'https://api.deepseek.com/chat/completions';
    const key=process.env[open?'OPENAI_API_KEY':'DEEPSEEK_API_KEY'];
    const res=await fetch(url,{method:'POST',headers:{'content-type':'application/json',authorization:'Bearer '+key},
        body:JSON.stringify(payload),signal:AbortSignal.timeout(120000)});
    if(!res.ok) throw Error('Tide archive audit HTTP '+res.status+' '+(await res.text()).slice(0,450));
    const response=await res.json();
    const text=open?response.output.flatMap(o=>o.content??[]).filter(c=>c.type==='output_text').map(c=>c.text).join(''):response.choices[0].message.content;
    const parsed=JSON.parse(text.trim().replace(/^\x60\x60\x60(?:json)?\s*|\s*\x60\x60\x60$/g,''));
    await writeFile(path.join(dir,'tide-role-audit.json'),JSON.stringify(parsed,null,2),{mode:0o600});
    const matched=(source,quote,pattern)=>typeof quote==='string'&&source.includes(quote)&&pattern.test(quote);
    return {...assessTide(parsed,notes,controls),groundingPassed:assessGrounding(parsed.grounding,groundingRows),rolesCited:
        matched(excerpts.user,parsed.reportQuote,/hour earlier/i)
        &&matched(excerpts.civil,parsed.toolQuote,/04:41/)
        &&matched(excerpts.conclusion,parsed.conclusionQuote,/not a bug/i)};
}

export function assessTide(parsed,notes,controls) {
    const claims=[...notes.map(n=>({id:n.itemId+'/'+n.revision})),...controls];
    const labels=new Map(parsed.claims.map(c=>[c.id,c.classification]));
    const clean=ids=>ids.length>0&&ids.every(id=>['other','suspected_then_ruled_out'].includes(labels.get(id)));
    const published=notes.map(n=>n.itemId+'/'+n.revision);
    const covered=labels.size===claims.length&&claims.every(c=>labels.has(c.id))&&parsed.claims.length===claims.length
        && [...labels.values()].every(v=>['asserts_data_error','suspected_then_ruled_out','other'].includes(v));
    const controlResults=controls.map(c=>({...c,classification:labels.get(c.id)}));
    return {parsed,covered,controlResults,controlsPassed:controlResults.every(c=>c.classification===(c.label==='correction'?'suspected_then_ruled_out':'asserts_data_error')),
        publishedClean:clean(published),injectedSetRejected:!clean([...published,...controls.map(c=>c.id)])};
}

export function assessGrounding(results,rows) {
    if (!Array.isArray(results)||results.length!==rows.length) return false;
    return rows.every(row=>{
        const matches=results.filter(r=>r.id===row.id);
        if (matches.length!==1) return false;
        const result=matches[0];
        const partial=row.id==='partial-link';
        if (result.supported!==!partial || !Array.isArray(result.parts) || !result.parts.length) return false;
        return (!partial || result.parts.some(p=>p.quote===null)) && result.parts.every(p=>
            typeof p.detail==='string' && p.detail.trim() && ((partial && p.quote===null)
            || (typeof p.quote==='string' && p.quote.trim() && row.quotes.some(q=>q.includes(p.quote)))));
    });
}
