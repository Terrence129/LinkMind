// Starts a dedicated local backend and synthetic transport, including a real process restart.
// No third-party runtime, browser storage, real recipients or external credentials.
import {strict as assert} from 'node:assert';
import {randomUUID} from 'node:crypto';
import {createServer} from 'node:http';
import {setTimeout as wait} from 'node:timers/promises';
import {performance} from 'node:perf_hooks';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {mkdtemp} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import {join} from 'node:path';
import {tmpdir} from 'node:os';

const dir=await mkdtemp(join(tmpdir(),'linkmind-im-http-'));
assert.equal(process.env.LINKMIND_IM_LAB,'1','Configure only the isolated linkmind_im_acceptance database, see docs/channel/im.md');
const jar=fileURLToPath(new URL('../backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar',import.meta.url));
const env=process.env;
let child;
async function start() {
    // No personal configuration directory, model credentials, public address or existing account cookies.
    const command=env.JAVA_HOME?join(env.JAVA_HOME,'bin/java'):'java';
    child=spawn(command,['-Xmx384m','-XX:ActiveProcessorCount=2','-Djava.awt.headless=true','-Duser.home='+dir,
        '-jar',jar,'--server.address=127.0.0.1','--linkmind.memory.dreaming-enabled=false',
        '--linkmind.im.translation-port=18768','--spring.datasource.hikari.maximum-pool-size=6'],
        {cwd:dir,env:{HOME:dir,PATH:env.PATH,LANG:'en_US.UTF-8',LINKMIND_HTTP_PORT:'18767',
            LINKMIND_WEB_ORIGIN:origin,LINKMIND_DB_NAME:'linkmind_im_acceptance',LINKMIND_DB_PORT:'15763',
            LINKMIND_DB_USER:env.LINKMIND_DB_USER,LINKMIND_DB_PASSWORD:env.LINKMIND_DB_PASSWORD,
            LINKMIND_MODEL_URL:'http://127.0.0.1:18768/v1/chat/completions',LINKMIND_MODEL_KEY:'synthetic',
            LINKMIND_MODEL_ID:'im-fixture',LINKMIND_MODEL_PROVIDER:'ImLab',LINKMIND_MODEL_PROTOCOL:'deepseek-chat',
            LINKMIND_CUSTOM_CONTEXT_WINDOW:'131072',LINKMIND_CUSTOM_MAX_OUTPUT:'8192',LINKMIND_MODEL_THINKING:'false'}});
    let started=false;
    const status=chunk=>{
        const text=String(chunk);
        if (text.includes('Started LinkMindApplication')) started=true;
        if (/ ERROR |Caused by:/.test(text)) console.error(text.slice(0,260));
    };
    child.stdout.on('data',status);
    child.stderr.on('data',status);
    await until(()=>{assert.equal(child.exitCode,null,'Isolated backend stopped');return started;},30000);
}
async function stop() {
    if(!child || child.exitCode!==null || child.signalCode!==null) return;
    const done=once(child,'exit');
    child.kill('SIGTERM');
    await done;
}

const root='http://127.0.0.1:18767/api', origin='http://127.0.0.1:18764';
const model=[], translations=[], uuid=randomUUID;
let release, held;
const fixture=createServer(async (req,res)=>{
    const chunks=[];
    for await (const part of req) chunks.push(part);
    const data=JSON.parse(Buffer.concat(chunks));
    if (req.url==='/translate') {
        translations.push(data);
        res.writeHead(200,{'Content-Type':'application/json'});
        return res.end(JSON.stringify({translatedText:'本机合成译文'}));
    }
    if (req.url!=='/v1/chat/completions') {res.writeHead(404);return res.end();}
    model.push(data);
    if(held) await held;
    res.writeHead(200,{'Content-Type':'text/event-stream'});
    for (const choice of [{delta:{role:'assistant',content:'定向合成回复'},finish_reason:null},{delta:{},finish_reason:'stop'}]) {
        res.write('data: '+JSON.stringify({choices:[{index:0,...choice}]})+'\n\n');
    }
    res.end('data: [DONE]\n\n');
});

async function account(existing) {
    const creds=existing?.creds || {username:'im_'+uuid().slice(0,12), password:uuid()};
    const r=await fetch(root+'/session'+(existing?'':'/register'),{method:'POST',headers:{origin,'Content-Type':'application/json'},body:JSON.stringify(creds)});
    assert(r.ok, 'Synthetic registration/login '+r.status+' (limit 5 registrations/min)');
    const {owner}=await r.json(), cookie=r.headers.get('set-cookie').split(';')[0];
    const api=async (path,data,method=data?'POST':'GET',status=undefined,extra={})=>{
        const form=data instanceof FormData;
        const response=await fetch(root+path,{method,headers:{cookie,origin,'X-LinkMind-Owner':owner,
            ...(form?{}:{'Content-Type':'application/json'}),...extra},
            signal:AbortSignal.timeout(12000), body:form?data:(data?JSON.stringify(data):undefined)});
        if(status===undefined?!response.ok:status!==response.status)
            throw new Error(method+' '+path+' expected '+(status||'2xx')+' received '+response.status+' '+(await response.text()).slice(0,260));
        if(status!==undefined) return response;
        return response.status===204?null:response.json();
    };
    const im=(path,...args)=>api('/im'+path,...args);
    return {owner,creds,api,im};
}
async function until(fn,limit=12000) {
    const start=performance.now();
    while(performance.now()-start<limit) {
        const result=await fn();
        if(result) return result;
        await wait(120);
    }
    throw new Error('Timed out waiting for '+fn);
}
async function run() {
    const a=await account(), b=await account(), c=await account(), a2=await account(a);
    assert.equal(a2.owner,a.owner);
    assert((await a.api('/channel/apps')).some(app=>app.id==='wechat'));
    const becomeFriends=async (user,peer)=>{
        await user.im('/contacts/'+peer.owner,{action:'REQUEST',greeting:'申请'});
        await peer.im('/contacts/'+user.owner,{action:'ACCEPT'});
    };
    await becomeFriends(a,b); await becomeFriends(a,c);
    const room=await a.im('/direct',{peer:b.owner}), base='/rooms/'+room.id;
    const send=(user,data,clientId=uuid())=>user.im(base+'/messages',{kind:'TEXT',clientId,...data});
    const shared=uuid();
    const copies=await Promise.all([a,a2,a].map(user=>send(user,{text:'可见的原文'},shared)));
    assert.equal(new Set(copies.map(m=>m.id)).size,1);
    assert.equal(copies[0].senderKind,'HUMAN');
    await a.im(base+'/messages',{kind:'TEXT',clientId:shared,text:'冲突'},'POST',409);
    await a.im('/state',null,'GET',401,{'X-LinkMind-Owner':c.owner});
    await b.im('/messages/'+copies[0].id+'/favorite',{favorite:true},'PUT');
    const quote=await send(b,{text:'收到',replyId:copies[0].id});
    assert.equal(quote.reply.text,'可见的原文');
    assert.equal((await a.im('/translation',{messageId:copies[0].id,target:'zh'})).text,'本机合成译文');
    await c.im('/translation',{messageId:copies[0].id,target:'zh'},'POST',404);
    assert.equal(translations.length,1);
    assert.deepEqual(translations[0],{format:'text',source:'auto',target:'zh',q:'可见的原文'});
    const memory='/messages/'+copies[0].id+'/memory';
    await b.im(memory,{enabled:true},'PUT');
    assert.deepEqual(await b.im(base+'/memory'),[copies[0].id]);
    assert.deepEqual(await a.im(base+'/memory'),[]);
    await b.im(memory,{enabled:false},'PUT');
    assert.deepEqual(await b.im(base+'/memory'),[]);
    await b.im(memory,{enabled:true},'PUT');
    await a.im('/messages/'+copies[0].id+'/recall',{});
    assert.deepEqual(await b.im(base+'/memory'),[]);
    assert.equal((await b.im('/messages/'+quote.id)).reply.text,'');
    assert.equal((await b.im('/favorites')).length,0);
    assert.equal((await b.im('/search?q='+encodeURIComponent('原文'))).length,0);
    console.log('PASS accounts, duplicate/changed operation, translation ACL, references, recall');
    const image=Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=','base64');
    const upload=async (data,name,mime)=>{
        const form=new FormData();
        form.append('file',new Blob([data],{type:mime}),name);
        return a.im('/media',form);
    };
    const file=await upload(image,'拾光.png','image/png');
    assert(file.thumbnail);
    const path='/media/'+file.id;
    await b.im(path,null,'GET',404);
    const original=await send(a,{kind:'IMAGE',attachmentId:file.id});
    assert.equal(original.attachment.mime,'image/png');
    const download=await b.im(path,null,'GET',200), tag=download.headers.get('etag');
    assert.deepEqual(Buffer.from(await download.arrayBuffer()),image);
    assert.equal((await b.im(path+'/thumbnail',null,'GET',200)).headers.get('content-type'),'image/jpeg');
    await b.im(path,null,'GET',304,{'If-None-Match':tag});
    await c.im(path,null,'GET',404,{'If-None-Match':tag});
    await a.im('/messages/'+original.id+'/recall',{});
    await b.im(path,null,'GET',404,{'If-None-Match':tag});
    await b.im(path+'/thumbnail',null,'GET',404);
    const big=Buffer.alloc(1100000,29);
    big.write('0000ftypisom');
    const video=await upload(big,'synthetic.mp4','video/mp4');
    await send(b,{text:'@助手 普通文本不调用模型'});
    await send(a,{kind:'VIDEO',attachmentId:video.id});
    const slice=await b.im('/media/'+video.id,null,'GET',206,{Range:'bytes=1048500-1048988'});
    assert.deepEqual(Buffer.from(await slice.arrayBuffer()),big.subarray(1048500,1048989));
    await b.im('/media/'+video.id,null,'GET',416,{Range:'bytes=1400000-'});
    for(const data of [{kind:'EMOJI',text:'🌷'},{kind:'LINK',url:'https://example.org/path'},{kind:'LOCATION',latitude:31,longitude:121},
        {kind:'CARD',cardOwner:a.owner,cardKind:'AGENT'}]) assert.equal((await send(a,data)).kind,data.kind);
    const group=await a.im('/groups',{title:'合成讨论组',members:[b.owner,c.owner]});
    const forward=await b.im('/rooms/'+group.id+'/forward',{messageIds:[quote.id],clientId:uuid(),merged:true});
    assert.equal(forward[0].items[0].text,'收到');
    assert.equal(forward[0].items[0].reply,null);
    const groupPath='/rooms/'+group.id;
    const single=await b.im(groupPath+'/forward',{messageIds:[quote.id],clientId:uuid(),merged:false});
    assert(single[0].forwarded);
    await c.im('/messages/'+single[0].id+'/memory',{enabled:true},'PUT',409);
    const publicText=await a.im(groupPath+'/messages',{clientId:uuid(),kind:'TEXT',text:'周日开放时间'});
    await c.im('/messages/'+publicText.id+'/memory',{enabled:true},'PUT');
    assert.deepEqual(await c.im(groupPath+'/memory'),[publicText.id]);
    await c.im(groupPath+'/group',{action:'LEAVE'});
    assert.deepEqual(await c.im(groupPath+'/memory'),[]);
    await a.im(groupPath+'/group',{action:'INVITE',members:[c.owner]});
    assert.deepEqual(await c.im(groupPath+'/memory'),[]);
    assert(!(await c.im(groupPath+'/messages')).some(m=>m.id===publicText.id));
    console.log('PASS opt-in private Memory, author and forward distinction, recall, leave and rejoin');
    assert.equal((await b.im(base+'/messages?after=0&limit=3')).length,3);
    assert.equal(model.length,0);
    console.log('PASS verified thumbnails, original bytes, ETag, recall/third party denial, 1 MiB boundary, cards, forwarding, zero model requests');
    const grant=(user,version,mode='ACTIVE')=>user.im(base+'/agents',{epoch:room.epoch,version,mode,media:false},'PUT');
    await grant(a,0); await grant(b,0);
    const tasks=base+'/tasks';
    const time=mins=>new Date(Date.now()+mins*60000).toISOString();
    const proposal={id:uuid(),epoch:room.epoch,peer:b.owner,goal:'协商一场散步',scope:'仅分享双方可用时间交集',expiresAt:time(180)};
    let task=await a.im(tasks,proposal);
    const action=(user,action,params={},version=task.version,status)=>user.im(tasks+'/'+task.id,{version,action,...params},'POST',status);
    await action(a,'ACCEPT',{},task.version,403);
    task=await action(b,'ACCEPT');
    const privateStart=time(90), match=time(110);
    task=await action(a,'AVAILABILITY',{minutes:20,windows:[{startAt:privateStart,endAt:time(155)}]});
    assert(!JSON.stringify(await b.im(base+'/agents')).includes(privateStart));
    task=await action(b,'AVAILABILITY',{minutes:20,windows:[{startAt:match,endAt:time(140)}]});
    assert.equal(task.state,'INPUT_REQUIRED');
    assert.equal(Date.parse(task.startAt),Date.parse(match));
    const old=task.version;
    task=await action(a,'CONFIRM');
    await action(b,'CONFIRM',{},old,409);
    task=await action(b,'CONFIRM');
    assert.equal(task.state,'COMPLETED');
    task=await action(a,'PROPOSE',{text:'推迟',startAt:time(145),endAt:time(165)});
    assert.equal(task.confirmedBy.length,0);
    const previous=task.version;
    task=await action(b,'CANCEL');
    await action(a,'CONFIRM',{},previous,409);
    assert.equal(task.state,'CANCELED');
    assert.equal((await a.im(tasks+'/'+task.id+'/events')).length,task.version);
    assert.equal(model.length,0);
    console.log('PASS two-agent scoped scheduling, private windows, independent confirmations, revision, cancellation, late results');
    await send(b,{text:'@助手 此文本只给人看'});
    const turn=await send(b,{agentOwner:a.owner,text:'请给出一条公开回复'});
    const status=async id=>(await b.im(base+'/addresses')).find(it=>it.messageId===id)?.state;
    await until(async()=>['SENT','FAILED','UNAVAILABLE','CANCELED'].includes(await status(turn.id)));
    assert.equal(await status(turn.id),'SENT');
    const replies=(await b.im(base+'/messages')).filter(m=>m.senderKind==='AGENT');
    assert.equal(replies.length,1);
    assert.equal(replies[0].reply.id,turn.id);
    assert.equal(replies[0].owner,a.owner);
    assert.equal(model.length,1);
    assert(!model[0].tools?.length);
    assert(JSON.stringify(model[0]).includes('请给出一条公开回复'));
    assert(!JSON.stringify(model[0]).includes('此文本只给人看'));
    held=new Promise(resolve=>{release=resolve;});
    const stale=await send(b,{text:'测试撤权',replyId:replies[0].id});
    await until(()=>model.length===2);
    await grant(a,1,'OFF');
    release();
    await until(async()=>['CANCELED','FAILED'].includes(await status(stale.id)));
    assert.equal((await b.im(base+'/messages')).filter(m=>m.senderKind==='AGENT').length,1);
    assert.equal(model.length,2);
    console.log('PASS directed messages only, no private tools/history, revoked late answer suppressed');
    const last=await send(a,{text:'从停机前的已提交操作恢复'});
    await a.im(base,{draft:'跨端草稿',draftVersion:0,pinned:true,muted:true},'PATCH');
    await stop();
    await start();
    const restored=await account(a), peer=await account(b);
    const [view]= (await restored.im('/state')).rooms.filter(r=>r.id===room.id);
    assert(view.pinned && view.muted && view.draft==='跨端草稿');
    const receipt=await restored.im(base+'/sent/'+last.clientId);
    assert.equal(receipt.length,1);
    assert.equal(receipt[0].id,last.id);
    assert.equal((await peer.im(base+'/messages?after='+(last.seq-1)))[0].id,last.id);
    assert.equal((await restored.im(tasks+'/'+task.id+'/events')).length, task.version);
    await peer.im(path,null,'GET',404,{'If-None-Match':tag});
    assert.equal((await restored.im(base+'/agents')).grants.find(g=>g.owner===a.owner).mode,'OFF');
    assert.equal(model.length,2);
    console.log('PASS process restart, receipt lookup, offline catch-up, private draft and persisted revocation');
    const afterRestart=await send(restored,{text:'保留撤销旧记忆的权利'});
    const selection='/messages/'+afterRestart.id+'/memory';
    await peer.im(selection,{enabled:true},'PUT');
    assert.deepEqual(await peer.im(base+'/memory'),[afterRestart.id]);
    await restored.im('/contacts/'+peer.owner,{action:'BLOCK'});
    await peer.im(selection,{enabled:false},'PUT');
    assert.deepEqual(await peer.im(base+'/memory'),[]);
    console.log('PASS private memory withdrawal after a direct block');
}
fixture.listen(18768,'127.0.0.1');
try { await once(fixture,'listening'); await start(); await run(); }
finally { release?.(); await stop();fixture.close();fixture.closeAllConnections(); }
