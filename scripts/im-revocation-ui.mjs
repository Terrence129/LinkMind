// Run against the isolated browser fixture from docs/channel/im-ui.md.
// A second authenticated login changes grants while real browser requests wait in transit.
import {strict as assert} from 'node:assert';
import {randomUUID as id} from 'node:crypto';
import {labPort} from './im-lab-ports.mjs';
import {mkdtemp} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {chromium} from '../frontend/node_modules/playwright-core/index.mjs';

assert.equal(process.env.LINKMIND_IM_LAB,'1','Use only an isolated IM lab');
const preview=process.env.IM_REGRESSION_PREVIEW==='1';
const origin='http://127.0.0.1:'+labPort('LINKMIND_IM_WEB_PORT',preview?18771:18764);
const root='http://127.0.0.1:'+labPort('LINKMIND_IM_HTTP_PORT',preview?18770:18763)+'/api';
const output=await mkdtemp(join(tmpdir(),'linkmind-im-revocation-'));
console.log(output);
async function account(){
    const credentials={username:'im_'+id().slice(0,8),password:id()};
    const auth=await fetch(root+'/session/register',{method:'POST',headers:{origin,'Content-Type':'application/json'},
        body:JSON.stringify(credentials)});
    assert.equal(auth.ok,true,'Register synthetic actor '+auth.status);
    const {owner}=await auth.json();
    const cookie=auth.headers.get('set-cookie').split(';')[0];
    async function api(path,data,method=data?'POST':'GET',expected){
        const res=await fetch(root+'/im'+path,{method,headers:{origin,cookie,'Content-Type':'application/json','X-LinkMind-Owner':owner},
            signal:AbortSignal.timeout(8000),body:data?JSON.stringify(data):undefined});
        if(expected) {assert(expected.includes(res.status),path+' HTTP '+res.status);return;}
        assert(res.ok,method+' '+path+' HTTP '+res.status);
        return res.status===204?null:res.json();
    }
    return {api,credentials,owner};
}
const a=await account(), b=await account(), c=await account();
for (const user of [b,c]) {
    await a.api('/contacts/'+user.owner,{action:'REQUEST'});
    await user.api('/contacts/'+a.owner,{action:'ACCEPT'});
}
const title='国庆徒步 '+id().slice(0,5);
const room=await a.api('/groups',{title,members:[b.owner,c.owner],invitePolicy:'ADMINS'});
console.log('room',room.id);
const path='/rooms/'+room.id, tasks=path+'/tasks', agents=path+'/agents';
async function grant(user,mode='ACTIVE',media=false){
    const {epoch,grants}=await user.api(agents);
    const version=grants.find(g=>g.owner===user.owner)?.version || 0;
    await user.api(agents,{epoch,version,mode,media},'PUT');
}
async function scope(user,peer){
    const {epoch,grants}=await user.api(agents);
    const version=u=>grants.find(g=>g.owner===u.owner).version;
    return {epoch,myGrantVersion:version(user),peerGrantVersion:version(peer)};
}
async function cycle(user){
    await grant(user,'OFF');
    await grant(user);
}

async function blockCycle(actor,other) {
    await actor.api('/contacts/'+other.owner,{action:'BLOCK'});
    await actor.api('/contacts/'+other.owner,{action:'UNBLOCK'});
}
async function restoreFriends(){
    await a.api('/contacts/'+b.owner,{action:'REQUEST'});
    await b.api('/contacts/'+a.owner,{action:'ACCEPT'});
}
await grant(a);
await grant(b);
const browser=await chromium.launch({channel:'chrome',headless:true,chromiumSandbox:true});
const errors=[];
const button=(p,name)=>p.getByRole('button',{name,exact:typeof name==='string'});
const click=(p,name)=>button(p,name).click();
const shown=(p,text)=>p.getByText(text,{exact:typeof text==='string'}).last().waitFor({state:'visible'});
const shot=(p,file)=>p.screenshot({path:join(output,file+'.png'),animations:'disabled'});
async function login(user){
    const context=await browser.newContext({viewport:{width:1280,height:820},reducedMotion:'reduce'});
    await context.route('**/*',r=>r.request().url().startsWith(origin+'/')?r.continue():r.abort());
    const p=await context.newPage();
    p.setDefaultTimeout(8000);
    p.on('pageerror',e=>errors.push(e.message));
    await p.goto(origin);
    await p.locator('#username').fill(user.credentials.username);
    await p.locator('#password').fill(user.credentials.password);
    await click(p,'登录');
    await click(p,'Channel');
    await click(p,'LinkMind');
    await click(p,new RegExp('^'+title));
    await click(p,'Agent 协作');
    return p;
}
async function reopen(p){
    await p.reload();
    await click(p,'Agent 协作');
}
async function create(p,goal){
    await click(p,'发起协作');
    await p.getByLabel('目标',{exact:true}).fill(goal);
    await p.getByLabel('授权范围',{exact:true}).fill('仅在本次行程中分享集合时间');
}
// Keep the browser's POST body unmodified. Interleave a real independent HTTP transaction.
async function delayed(p,suffix,label,transition){
    const held=await scope(b,a);
    const url=origin+'/api/im'+suffix;
    let captured;
    await p.route(url,async route=>{
        captured=route.request().postDataJSON();
        try {
            await transition();
            const response=await route.fetch();
            await route.fulfill({response});
        } catch(error) {errors.push(error.message);await route.abort();}
    },{times:1});
    const receipt=p.waitForResponse(r=>r.url()===url && r.request().method()==='POST');
    await click(p,label);
    const response=await receipt;
    for(const [key,value] of Object.entries(held)) assert.equal(captured[key],value,key);
    assert([403,409].includes(response.status()),'Stale request returned '+response.status());
    console.log(captured.action||'CREATE',held,'HTTP',response.status());
    return captured;
}
async function inspect(user,task){
    const snapshot=await user.api(agents);
    return snapshot.tasks.find(x=>x.id===task.id);
}
try {
    const p=await login(b), q=await login(a);
    for(const [label,change] of [
        ['对方拉黑再解除',()=>blockCycle(a,b)],['本人拉黑再解除',()=>blockCycle(b,a)],
        ['本人更换授权',()=>cycle(b)],['对方更换授权',()=>cycle(a)],
        ['本人调整附件权限',()=>grant(b,'ACTIVE',true)],['对方调整附件权限',()=>grant(a,'ACTIVE',true)]
    ]){
        await create(p,label);
        const attempted=await delayed(p,tasks,'提交委托',change);
        assert.equal(attempted.goal,label);
        for(const user of [a,b,c]) {
            assert.equal((await user.api(agents)).tasks.length,0);
            assert.deepEqual(await user.api(tasks+'/'+attempted.id+'/events'),[]);
        }
        await shot(p,'blocked-'+label);
        await reopen(p);
    }
    const unversioned={id:id(),peer:a.owner,goal:'缺少授权快照',scope:'合成',epoch:room.epoch,
        expiresAt:new Date(Date.now()+300000).toISOString()};
    await b.api(tasks,unversioned,'POST',[400,409]);
    assert.equal((await a.api(agents)).tasks.length,0);
    console.log('PASS own/peer grants and media changes, missing evidence, no submission events');

    await create(p,'确认徒步集合时间');
    await click(p,'提交委托');
    await shown(q,'确认徒步集合时间');
    await click(q,'接受协作');
    await shown(p,/对方已接受协作/);
    await shown(q,/你已接受协作/);
    const [accepted]=(await a.api(agents)).tasks;
    assert.equal(accepted.version,2);
    const key=tasks+'/'+accepted.id;
    const change=async (user,peer,version,action,fields={})=>user.api(key,{...await scope(user,peer),version,action,...fields});
    await change(a,b,2,'PROPOSE',{text:'周日早上九点集合'});
    await change(a,b,3,'CONFIRM');
    const confirmed=await change(b,a,4,'CONFIRM');
    assert.equal(confirmed.state,'COMPLETED');
    assert.equal(confirmed.version,5);
    await shown(p,'双方已确认');
    await shown(q,'双方已确认');
    const eventLog=await a.api(key+'/events');
    assert.equal(eventLog.length,5);
    assert.equal(eventLog[1].actor,a.owner);
    assert(eventLog.every(e=>e.membership_epoch===room.epoch && e.initiator_grant_version>0 && e.peer_grant_version>0));
    async function checkConfirmed(){
        const current=await inspect(a,confirmed);
        assert.equal(current.version,5);
        assert.equal(current.episode,confirmed.episode);
        assert.equal(current.state,'COMPLETED');
        assert.deepEqual(current.confirmedBy,confirmed.confirmedBy);
        assert.equal(current.result,'周日早上九点集合');
        assert.deepEqual(await a.api(key+'/events'),eventLog);
        assert.equal((await c.api(agents)).tasks.length,0);
        assert.deepEqual(await c.api(key+'/events'),[]);
    }
    // Terminal tasks have no ongoing grant. Rejoining must still hide both completed and cancelled histories.
    const previous=await b.api(tasks,{...unversioned,id:id(),goal:'已取消的旧议题',...await scope(b,a)});
    const retired=tasks+'/'+previous.id;
    await a.api(retired,{version:1,action:'ACCEPT',...await scope(a,b)});
    await b.api(retired,{version:2,action:'CANCEL',...await scope(b,a)});
    assert.equal((await b.api(retired+'/events')).length,3);
    await b.api(key,{version:5,action:'PROPOSE',text:'省略授权的修改'},'POST',[400,409]);
    await checkConfirmed();
    for (const [label,transition] of [
        ['拉黑前的修改',()=>blockCycle(a,b)],
        ['反向拉黑前的修改',()=>blockCycle(b,a)],
        ['换授权前的修改',()=>cycle(a)],
        ['退群前输入的修改',async()=>{
            await restoreFriends();
            const epoch=(await b.api(agents)).epoch;
            await b.api(path+'/group',{action:'LEAVE',epoch});
            await a.api(path+'/group',{action:'INVITE',members:[b.owner],epoch:(await a.api(agents)).epoch});
            assert.equal((await b.api(agents)).tasks.length,0);
            assert.deepEqual(await b.api(key+'/events'),[]);
            assert.deepEqual(await b.api(retired+'/events'),[]);
            await grant(a);await grant(b);
        }]
    ]){
        await click(p,'修改方案');
        await p.getByLabel('提交方案',{exact:true}).fill(label);
        const sent=await delayed(p,key,'提交',transition);
        assert.equal(sent.text,label);
        assert.equal(sent.version,5);
        await checkConfirmed();
        await reopen(p);
    }
    assert.equal((await b.api(agents)).tasks.length,0);
    assert.deepEqual(await b.api(key+'/events'),[]);
    assert.deepEqual(await b.api(retired+'/events'),[]);
    assert.equal((await a.api(retired+'/events')).length,3);
    const obsolete={version:5,action:'PROPOSE',text:'凭旧任务 ID 修改'};
    await b.api(key,{...obsolete,...await scope(b,a)},'POST',[403,409]);
    await a.api(key,{...obsolete,...await scope(a,b)},'POST',[403,409]);
    await checkConfirmed();
    assert.equal((await inspect(a,confirmed)).canRevise,false);
    await reopen(q);
    await shown(q,'双方已确认');
    assert.equal(await button(q,'修改方案').count(),0);
    await shown(q,'这条记录仅供查看。若要继续协商，请发起新协作。');
    await shot(q,'prior-participant');
    await shown(p,'发起协作');
    assert.equal(await p.getByText('周日早上九点集合',{exact:true}).count(),0);
    await shot(p,'rejoined');
    console.log('PASS unchanged v5, five immutable events, two confirmations, no rejoin history or revision',accepted.id);

    await create(p,'另行协商出发日期');
    await click(p,'提交委托');
    await shown(q,'另行协商出发日期');
    await click(q,'拒绝协作');
    await shown(q,'你已拒绝协作');
    await shown(p,'对方已拒绝协作');
    const [rejected]=(await b.api(agents)).tasks;
    const events=await b.api(tasks+'/'+rejected.id+'/events');
    assert.equal(rejected.state,'REJECTED');
    assert.equal(events.length,2);
    assert.equal(events[1].actor,a.owner);
    await shot(p,'initiator');await shot(q,'invitee');
    console.log('PASS fresh independent delegation, correct actor for acceptance and rejection');
    // The DM edge B→A is unchanged when C blocks A. A public answer from A is still
    // addressed to C. An old click must not acquire today's audience at commit.
    await p.keyboard.press('Escape');
    const url=origin+'/api/im'+path+'/messages';
    const previousGrant=(await b.api(agents)).grants.find(g=>g.owner===a.owner);
    await click(p,'更多发送方式');
    await p.locator('.im-options button').filter({hasText:a.credentials.username}).click();
    const phrase='迟到的公开请求 '+id().slice(0,8);
    await p.getByRole('textbox',{name:'输入消息'}).fill(phrase);
    let before;
    await p.route(url,async route=>{
        try {
            before=route.request().postDataJSON();
            await blockCycle(c,a);
            await route.fulfill({response:await route.fetch()});
        } catch(e) {errors.push(e.message);await route.abort();}
    },{times:1});
    const response=p.waitForResponse(r=>r.url()===url && r.request().method()==='POST');
    await click(p,'发送消息');
    assert.equal((await response).status(),409);
    assert.equal(before.agentOwner,a.owner);
    assert.equal(before.agentGrantVersion,previousGrant.version);
    assert.equal(before.agentAudienceRevision,previousGrant.audienceRevision);
    const nextGrant=(await b.api(agents)).grants.find(g=>g.owner===a.owner);
    assert.equal(nextGrant.version,before.agentGrantVersion);
    assert.equal(nextGrant.audienceRevision,before.agentAudienceRevision+2);
    assert.equal(nextGrant.canAddress,true);
    assert.deepEqual(await b.api(path+'/sent/'+before.clientId),[]);
    for(const user of [a,b,c]) assert(!(await user.api(path+'/messages')).some(m=>m.text===phrase));
    await shot(p,'stale-audience');
    assert.deepEqual(errors,[]);
    console.log('PASS third-party block cycle changed public audience only, delayed mention 409, no delivery or browser exceptions');
} finally {await browser.close();}
