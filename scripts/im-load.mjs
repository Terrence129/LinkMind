#!/usr/bin/env node
// Local synthetic two-node load check. See docs/channel/im-performance.md for its scope.
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {get} from 'node:http';
import {setTimeout as pause} from 'node:timers/promises';

const env = process.env;
assert.equal(env.LINKMIND_IM_LOAD, '1', 'Use a dedicated local IM lab');
const socket = env.IM_LOAD_SOCKET;
assert.match(socket, /^\/tmp\/linkmind-im\.[a-zA-Z0-9]+$/);
const db = 'linkmind_im_load';
const origin = 'http://127.0.0.1:18764';
const addresses = ['http://127.0.0.1:18765/api', 'http://127.0.0.1:18766/api'];
const pids = env.IM_LOAD_PIDS;
assert.match(pids, /^[0-9]+,[0-9]+$/);
const connections = Number(env.IM_LOAD_CONNECTIONS || '100');
assert([100,500,1000].includes(connections));
const devices = connections / 100;
const historySize = 100000;
const tag = 'load_' + randomUUID().slice(0,8) + '_';
const now = () => performance.now();
const round = value => Math.round(value * 100) / 100;
const sessions = [], streams = [], failures = [];
let httpCount = 0, syncCount = 0;
function query(input) {
    return execFileSync('psql',['-X','-qAtw','-v','ON_ERROR_STOP=1','-h',socket,'-p','15763','-d',db],
        {encoding:'utf8',input,env:{PATH:env.PATH, PGAPPNAME:'im_load_probe'}}).trim();
}
const stats = () => JSON.parse(query(`
    SELECT json_build_object('calls',sum(calls),'wal',sum(wal_bytes),'sqlMs',sum(total_exec_time),
       'models',(SELECT count(*) FROM conversation_model_call),
       'turns',(SELECT count(*) FROM conversation_turn),
       'addresses',(SELECT count(*) FROM im_address))
    FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
       AND toplevel AND query NOT LIKE '%pg_stat_%'
`));
function resource() {
    const ps = execFileSync('ps',['-p',pids,'-o','rss=,time='],{encoding:'utf8'}).trim().split('\n');
    assert.equal(ps.length,2);
    let rssMiB=0, cpu=0;
    for (const row of ps) {
        const [kb,time] = row.trim().split(/\s+/);
        rssMiB+=Number(kb)/1024;
        cpu+=time.split(':').reduce((n,x)=>n*60+Number(x),0);
    }
    const [connections,lockWaits] = query(`
        SELECT count(*),count(*) FILTER(WHERE wait_event_type='Lock') FROM pg_stat_activity
        WHERE datname=current_database() AND pid<>pg_backend_pid()`).split('|').map(Number);
    return {rssMiB:round(rssMiB),cpu:round(cpu),connections,lockWaits};
}
function distribution(values) {
    values.sort((a,b)=>a-b);
    const p = n=>round(values[Math.ceil(values.length*n/100)-1]);
    return {n:values.length,p50:p(50),p95:p(95),p99:p(99),max:p(100)};
}
const parallel = async (list,n,task) => {
    let pos=0;
    await Promise.all(Array.from({length:Math.min(n,list.length)},async()=>{
        while (pos<list.length) await task(list[pos++]);
    }));
};
function headers(session) {
    return session.cookie ? {Cookie:session.cookie,'X-LinkMind-Owner':session.owner,Origin:origin} : {Origin:origin};
}
async function request(session,path,body,extra={},status=200) {
    httpCount++;
    const data = body instanceof FormData;
    const options = {method:body===undefined?'GET':'POST',headers:{...headers(session),...extra},
        signal:AbortSignal.timeout(12000),redirect:'error'};
    if (body!==undefined) {
        if (!data) options.headers['Content-Type']='application/json';
        options.body=data ? body : JSON.stringify(body);
    }
    const result=await fetch(session.base+path,options);
    assert.equal(result.status,status,path+' HTTP '+result.status+' expected '+status);
    if (path.startsWith('/session') && status!==204) session.cookie=result.headers.get('set-cookie').split(';')[0];
    if (status===204 || status===304 || status===404) {
        await result.arrayBuffer();
        return;
    }
    if (path.startsWith('/im/media/')) return {bytes:Buffer.from(await result.arrayBuffer()),etag:result.headers.get('etag')};
    return result.json();
}
async function seed() {
    assert.equal(query("SELECT current_database()"),db);
    const pass = randomUUID()+randomUUID();
    const first={base:addresses[0],username:tag+0};
    const registered=await request(first,'/session/register',{username:first.username,password:pass},{},201);
    first.owner=registered.owner;
    assert.match(first.owner,/^[0-9a-f-]{36}$/);
    assert.equal(query(`SELECT count(*) FROM user_account WHERE id='${first.owner}' AND username='${first.username}'`),'1');
    // Reuse only this run's synthetic credential inside the lab DB. No credential is returned to SQL clients.
    const people=JSON.parse(query(`
        INSERT INTO user_account(username,password_hash)
          SELECT '${tag}'||i,u.password_hash FROM user_account u,generate_series(1,499) i WHERE u.id='${first.owner}';
        CREATE TEMP TABLE cohort AS
          SELECT id,username,substring(username from ${tag.length+1})::int AS n FROM user_account WHERE starts_with(username,'${tag}');
        INSERT INTO im_contact(owner,peer,status)
          SELECT a.id,b.id,'FRIEND' FROM cohort a JOIN cohort b ON a.n<>b.n
          AND (a.n=0 OR b.n=0 OR (a.n<100 AND b.n<100 AND a.n/2=b.n/2));
        SELECT json_agg(json_build_object('owner',id,'username',username) ORDER BY n) FROM cohort;
    `));
    assert.equal(people.length,500);
    sessions.push(first,...people.slice(1,100).map((person,i)=>({...person,base:addresses[(i+1)%2]})));
    await parallel(sessions.slice(1),3,async session=>{
        const login=await request(session,'/session',{username:session.username,password:pass});
        assert.equal(login.owner,session.owner);
    });
    const pairs=Array(50);
    await parallel(Array.from({length:50},(_,i)=>i),4,async i=>{
        const sender=sessions[2*i];
        const peer=sessions[2*i+1];
        const room=await request(sender,'/im/direct',{peer:peer.owner});
        pairs[i]={room:room.id,epoch:room.epoch,seq:room.latestSeq,sender,readers:[peer]};
    });
    const groups=[];
    for (const size of [50,500]) {
        const room=await request(first,'/im/groups',{title:tag+size,members:people.slice(1,size).map(p=>p.owner)});
        assert.equal(room.memberCount,size);
        groups.push({room:room.id,epoch:room.epoch,seq:room.latestSeq,sender:first,readers:sessions.slice(1,size)});
    }
    const history=pairs[0];
    assert.match(history.room,/^[0-9a-f-]{36}$/);
    query(`
        BEGIN;
        INSERT INTO im_message(room_id,seq,owner,sender_kind,client_id,request_hash,kind,body,search_text)
          SELECT '${history.room}',n,'${first.owner}','HUMAN','seed-'||n,'','TEXT',
             jsonb_build_object('text','note '||n,'items','[]'::jsonb,'url','','forwarded',false),'note '||n FROM generate_series(1,${historySize}) n;
        UPDATE im_room SET latest_seq=${historySize} WHERE id='${history.room}';
        UPDATE im_member SET read_seq=${historySize} WHERE room_id='${history.room}';
        COMMIT;
        ANALYZE im_message;
    `);
    history.seq=historySize;
    return {pairs,groups};
}
class Stream {
    constructor(session) {
        this.session=session;
        streams.push(this);
    }
    wait() {
        assert(!this.notify);
        return new Promise(resolve=>{
            const timeout=setTimeout(()=>{this.notify=undefined;resolve(null);},6000);
            this.notify=()=>{clearTimeout(timeout);this.notify=undefined;resolve(now());};
        });
    }
    async connect() {
        this.closed=false;
        let buf='';
        const ready=this.wait();
        this.req=get(this.session.base+'/im/events',{headers:headers(this.session),agent:false},res=>{
            if (res.statusCode!==200) failures.push('SSE '+res.statusCode);
            res.setEncoding('utf8');
            res.on('data',part=>{
                buf+=part;
                const events=buf.split(/\r?\n\r?\n/);
                buf=events.pop();
                for (const event of events) if (/^event:\s*sync$/m.test(event)) {
                    syncCount++;
                    this.notify?.();
                }
            });
            res.on('error',e=>{if (!this.closed) failures.push('SSE '+e.code);});
            res.on('end',()=>{if (!this.closed) failures.push('SSE ended');});
        });
        this.req.on('error',e=>{if (!this.closed) failures.push('SSE '+e.code);});
        assert(await ready,'Missing initial SSE sync');
    }
    close() { this.closed=true; this.req?.destroy(); }
}
const largeGroupReceipts = new Map();
function record(sample,label,elapsed) {
    (sample[label]??=[]).push(elapsed);
}
async function send(test,label,sample) {
    const path='/im/rooms/'+test.room+'/messages';
    const active=test.readers.flatMap(r=>r.streams.filter(s=>!s.closed));
    const notifications=active.map(stream=>stream.wait());
    const clientId=randomUUID();
    const start=now();
    const message=await request(test.sender,path,{kind:'TEXT',epoch:test.epoch,clientId,text:'synthetic '+clientId});
    record(sample,label+'.post',now()-start);
    assert.equal(message.seq,++test.seq);
    assert.equal(message.clientId,clientId);
    if (label==='g500') largeGroupReceipts.set(message.seq,[message.id,message.text]);
    const times=await Promise.all(notifications);
    for (const time of times) {
        assert(time!==null,'Missing '+label+' SSE');
        record(sample,label+'.sse',time-start);
    }
    const ready=now();
    record(sample,label+'.allNotified',ready-start);
    // Bounded read fan-out, one receipt per connected owner regardless of device count.
    await parallel(test.readers.filter(r=>r.streams.some(s=>!s.closed)),12,async reader=>{
        const polling=now();
        const [row]=await request(reader,path+'?after='+(message.seq-1)+'&limit=1');
        assert.equal(row?.id,message.id);
        assert.equal(row?.text,message.text);
        const received=now();
        record(sample,label+'.read',received-start);
        record(sample,label+'.readQueue',polling-ready);
        record(sample,label+'.request',received-polling);
    });
}
async function attachments(test,sample) {
    const reader=test.readers[0];
    const contents=Buffer.alloc(256*1024,42);
    const body=new FormData();
    body.set("roomId",test.room);
    body.set("epoch",String(test.epoch));
    body.set('file',new Blob([contents]),'synth.bin');
    const start=now();
    const file=await request(test.sender,'/im/media',body);
    record(sample,'media.upload',now()-start);
    const post=await request(test.sender,'/im/rooms/'+test.room+'/messages',
        {clientId:randomUUID(),epoch:test.epoch,kind:'FILE',attachmentId:file.id});
    assert.equal(post.seq,++test.seq);
    const path='/im/media/'+file.id;
    const download=now();
    const full=await request(reader,path);
    assert(contents.equals(full.bytes));
    record(sample,'media.download',now()-download);
    const cached=now();
    await request(reader,path,undefined,{'If-None-Match':full.etag},304);
    record(sample,'media.304',now()-cached);
    const ranged=now();
    const partial=await request(reader,path,undefined,{Range:'bytes=13-2060'},206);
    assert(contents.subarray(13,2061).equals(partial.bytes));
    record(sample,'media.range',now()-ranged);
    await request(sessions[2],path,undefined,{'If-None-Match':full.etag},404);
    await request(test.sender,'/im/messages/'+post.id+'/recall',{}, {},204);
    await request(reader,path,undefined,{'If-None-Match':full.etag},404);
}
async function run({pairs,groups},warm) {
    const sample={};
    const count=warm ? 2 : 8;
    const before=stats(), startRequests=httpCount, startSync=syncCount;
    const samples=[resource()];
    const timer=setInterval(()=>samples.push(resource()),800);
    const start=now();
    try {
        for (const [target,name] of [[pairs[0],'direct'],[groups[0],'g50'],[groups[1],'g500']]) {
            for (let i=0;i<count;i++) await send(target,name,sample);
        }
        await parallel(pairs.slice(0,warm ? 4 : 45),6,pair=>send(pair,'scattered',sample));
        for (let i=0;i<count;i++) {
            const from=historySize-10000*i;
            const at=now();
            const page=await request(sessions[1],'/im/rooms/'+pairs[0].room+'/messages?limit=50&before='+from);
            record(sample,'history',now()-at);
            assert.equal(page.length,50);
            assert.equal(page[0].seq,from-50);
            assert.equal(page[49].seq,from-1);
            await attachments(pairs[0],sample);
        }
    } finally { clearInterval(timer); }
    const duration=now()-start;
    samples.push(resource());
    const after=stats();
    const delta=Object.fromEntries(Object.keys(before).map(k=>[k,round(after[k]-before[k])]));
    assert.equal(delta.models,0);
    assert.equal(delta.turns,0);
    assert.equal(delta.addresses,0);
    return {
        durationMs:round(duration),requests:httpCount-startRequests,syncs:syncCount-startSync,failures:failures.length,
        db:delta,peakMiB:Math.max(...samples.map(s=>s.rssMiB)),
        cpuSeconds:round(samples.at(-1).cpu-samples[0].cpu),peakConnections:Math.max(...samples.map(s=>s.connections)),
        waitingOnLocks:Math.max(...samples.map(s=>s.lockWaits)),samples:samples.length,
        timings:Object.fromEntries(Object.entries(sample).map(([k,v])=>[k,distribution(v)]))
    };
}
try {
    const tests=await seed();
    for (const session of sessions) session.streams=Array.from({length:devices},()=>new Stream(session));
    await parallel(streams,12,s=>s.connect());
    console.log(JSON.stringify({tag,historySize,connections,owners:sessions.length,devices}));
    await pause(200);
    await run(tests,true);
    const offline=sessions.slice(90);
    for (const session of offline) for (const stream of session.streams) stream.close();
    await pause(200);
    const room=tests.groups[1],cursor=room.seq;
    for (let runNo=1;runNo<=3;runNo++) {
        console.log(JSON.stringify({run:runNo,...await run(tests,false)}));
        await pause(200);
    }
    const catchup=[], recovered=[];
    await parallel(offline,5,async session=>{
        const start=now();
        await Promise.all(session.streams.map(s=>s.connect()));
        const page=await request(session,'/im/rooms/'+room.room+'/messages?after='+cursor);
        assert.deepEqual(page.map(x=>x.seq),Array.from({length:room.seq-cursor},(_,i)=>cursor+1+i));
        assert.equal(new Set(page.map(x=>x.id)).size,page.length);
        catchup.push(now()-start);
        recovered.push(...page);
    });
    const remaining=offline.length*(room.seq-cursor)-recovered.length;
    assert.equal(remaining,0);
    for (const msg of recovered) assert.deepEqual([msg.id,msg.text],largeGroupReceipts.get(msg.seq));
    console.log(JSON.stringify({offline:offline.length,backlog:room.seq-cursor,remaining,verified:recovered.length,
        catchup:distribution(catchup),failures,totals:stats()}));
    assert.equal(failures.length,0);
} finally {
    for (const stream of streams) stream.close();
    await parallel(sessions.filter(s=>s.cookie),5,s=>request(s,'/session/logout',{}, {},204).catch(()=>{}));
}
