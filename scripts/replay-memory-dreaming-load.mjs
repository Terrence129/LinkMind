import assert from 'node:assert/strict';

// The caller supplies an isolated schema that it removes on exit.
export async function measureDreamingLoad({turn,until,status,sql}) {
    const anchor=await turn('临时校对。');
    await until(()=>status(anchor.id)==='0','background benchmark baseline');
    let previous=0;
    for (const [size,parallel] of [[1000,1],[10000,3],[100000,6]]) {
        sql(`BEGIN;
            CREATE TEMP TABLE seed ON COMMIT DROP AS SELECT n,gen_random_uuid() AS src,gen_random_uuid() AS item,
                '无关库存记录 ' || n AS body FROM generate_series(${previous+1},${size}) n;
            INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
                SELECT src,'${anchor.chat}','${anchor.id}',100+n,'user',gen_random_uuid(),body,1 FROM seed;
            INSERT INTO memory_item(id,owner_id,current_revision) SELECT item,'replay-a',1 FROM seed;
            INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from)
                SELECT item,1,0,'PUBLISHED',body,'2020-01-01' FROM seed;
            INSERT INTO memory_applicability SELECT item,1,'2020-01-01',NULL FROM seed;
            INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote)
                SELECT item,1,src,md5(body),body FROM seed;
            COMMIT`);
        previous=size;
        const submitted=await Promise.all(Array.from({length:parallel},(_,i)=>turn('校对第'+i+'个练习。')));
        const jobs=submitted.map(t=>"'"+t.id+"'").join(',');
        await until(()=>Number(sql(`SELECT count(*) FROM memory_job WHERE kind='ANALYZE' AND turn_id IN (${jobs}) AND completed_at IS NOT NULL`))===parallel,
            'all background jobs committed at '+size+' records');
        const rows=JSON.parse(sql(`SELECT json_agg(json_build_object('turn',turn_id,'pages',reviewed_pages,
            'attempts',attempt,'proposals',proposal_count,'elapsedMs',extract(epoch from completed_at-queued_at)*1000))
            FROM memory_job WHERE kind='ANALYZE' AND turn_id IN (${jobs})`));
        assert(rows.every(j=>j.pages===1 && j.attempts===1 && j.proposals===0));
        console.log('DREAMING_LOAD',JSON.stringify({size,parallel,rows}));
    }
}
