// Run only against the isolated native IM fixture and local Vite proxy. No existing browser profile.
import assert from 'node:assert/strict';
import {mkdtemp} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {randomUUID} from 'node:crypto';
import {chromium} from '../frontend/node_modules/playwright-core/index.mjs';

const origin='http://127.0.0.1:18764';
const output=await mkdtemp(join(tmpdir(),'linkmind-im-ui-'));
console.log(output);
const browser=await chromium.launch({channel:'chrome',headless:true,chromiumSandbox:true,
    args:['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream']});
const errors=[];
const actors=[];
const suffix=randomUUID().slice(0,6);
const password=randomUUID();
const user=key=>'im_'+(key==='c'?'cycling_weekend_guest':key)+'_'+suffix;
const button=(p,name)=>p.getByRole('button',{name,exact:true});
const click=(p,name)=>button(p,name).click();
const visible=(p,text)=>p.getByText(text,{exact:true}).first().waitFor({state:'visible'});
const shot=(p,file)=>p.screenshot({path:join(output,file+'.png'),animations:'disabled'});
const editor=p=>p.getByRole('textbox',{name:'输入消息'});
const lastDialog=p=>p.locator('dialog.im-modal[open]').last();
const close=p=>lastDialog(p).getByLabel('关闭',{exact:true}).last().click();
async function actor(key,register=true) {
    const ctx=await browser.newContext({viewport:{width:1280,height:820},reducedMotion:'reduce',
        geolocation:{latitude:31.23,longitude:121.47},permissions:['geolocation','microphone']});
    await ctx.route('**/*',route=>{
        const url=route.request().url();
        return url.startsWith(origin+'/') || url.startsWith('blob:') || url.startsWith('data:') ? route.continue() : route.abort();
    });
    const p=await ctx.newPage();
    p.setDefaultTimeout(6000);
    p.on('dialog',d=>d.accept());
    p.on('pageerror',e=>errors.push(e.message));
    p.on('response',r=>{if (r.status()>=400 && r.url().includes('/api/im/')) console.log('IM HTTP',r.status(),new URL(r.url()).pathname);});
    actors.push(p);
    await p.goto(origin);
    if(register)await click(p,'注册');
    await p.locator('#username').fill(user(key));
    await p.locator('#password').fill(password);
    if(register)await p.locator('#confirmation').fill(password);
    await click(p,register?'创建账号':'登录');
    await click(p,'Channel');
    await click(p,'LinkMind');
    await p.locator('.im-index').waitFor();
    await p.locator('.channel-bar nav button').nth(3).waitFor();
    assert.equal(await p.locator('.channel-bar nav button').count(),4);
    return p;
}
async function request(p,key) {
    await p.locator('.im-filter button').last().click();
    await p.getByLabel('搜索联系人').fill(user(key));
    await click(p,'查找');
    await lastDialog(p).locator('.im-row').first().click();
    await p.getByLabel('验证消息').fill('一起讨论周末的安排');
    await click(p,'发送好友申请');
    await visible(p,'已发出好友申请，等待对方通过。');
    await close(p);await close(p);
}
async function accept(p,start=false) {
    await p.locator('.im-filter button').last().click();
    await lastDialog(p).locator('.im-row').first().click();
    await click(p,'接受申请');
    await button(p,'发消息').waitFor();
    if(start) await click(p,'发消息');
    else {await close(p);await close(p);}
}
async function send(p,text) {
    await editor(p).fill(text);await click(p,'发送消息');
    await p.locator('.im-bubble').getByText(text,{exact:true}).first().waitFor();
}
async function dimensions(p,width,height,label) {
    await p.setViewportSize({width,height});
    await p.waitForTimeout(250);
    const layout=await p.evaluate(()=>{
        const box=selector=>document.querySelector(selector)?.getBoundingClientRect();
        return {width:document.documentElement.scrollWidth,scroll:box('.im-scroll')?.height,bottom:box('.im-send')?.bottom};
    });
    console.log(label,layout);
    assert(layout.width<=width+1 && layout.bottom<=height+1 && layout.scroll>=85);
    await shot(p,label);
}
async function assertUnclipped(p,selector,label) {
    const sizes=await p.locator(selector).evaluateAll(nodes=>nodes.map(el=>({
        width:el.clientWidth,height:el.clientHeight,contentWidth:el.scrollWidth,contentHeight:el.scrollHeight,
        clipped:el.closest('.im-body')?.scrollWidth>el.closest('.im-body')?.clientWidth+1,
    })));
    assert(sizes.length>0 && sizes.every(s=>s.width>0 && s.height>0 && !s.clipped
        && s.contentWidth<=s.width+1 && s.contentHeight<=s.height+1),label+' '+JSON.stringify(sizes));
    console.log('UNCLIPPED',label,JSON.stringify(sizes));
    await shot(p,label);
}
async function media(p,enabled) {
    const toggle=p.getByRole('switch',{name:'允许按需读取和发送附件'});
    await toggle.click();
    await p.waitForFunction(value=>document.querySelector('dialog .im-toggle input')?.checked===value,enabled);
}
async function menu(p,text,action) {
    const row=p.locator('article[data-seq]').filter({has:p.getByText(text,{exact:true})}).last();
    await row.hover();
    await row.getByRole('button',{name:/消息操作/}).click();
    await p.getByRole('menuitem',{name:action,exact:true}).click();
}
try {
    const a=await actor('a');
    const b=await actor('b');
    await shot(a,'empty');
    for(const [p,name,avatar,agent] of [[a,'陈禾','禾','小禾'],[b,'林晓','晓','小林']]){
        for(const isAgent of [false,true]){
            await click(p,'我的名片');
            if(isAgent)await click(p,'私人 Agent');
            await p.getByLabel('显示名称').fill(isAgent?agent:name);
            await p.getByLabel('头像',{exact:true}).fill(isAgent?'':avatar);
            await click(p,'保存名片');
            await p.locator('dialog.im-modal').waitFor({state:'detached'});
            await p.waitForTimeout(350);
        }
    }
    await request(a,'b');
    await accept(b,true);
    await send(b,'周末要不要去江边骑行？');
    await a.locator('.im-rows .im-row').first().click();
    await send(a,'好呀，周六上午刚好有空。');
    await visible(b,'好呀，周六上午刚好有空。');
    await menu(b,'好呀，周六上午刚好有空。','引用回复');
    await send(b,'那就十点在码头见。');
    await visible(a,'那就十点在码头见。');
    await shot(a,'direct');
    await a.locator('.im-quote').first().click();
    await a.locator('article[data-focus]').waitFor();
    await click(a,'回到最新');
    await dimensions(a,390,844,'room-390');
    await dimensions(a,320,460,'short-320');
    await dimensions(a,390,460,'short-390');
    await dimensions(a,844,390,'landscape');
    await dimensions(a,1280,820,'room-1280');
    console.log('PASS registration, contacts, live direct, reply and layout');
    await menu(a,'那就十点在码头见。','收藏');
    await visible(a,'已收藏');
    await click(a,'我的收藏');
    await lastDialog(a).getByText('那就十点在码头见。',{exact:true}).waitFor();
    await close(a);
    await click(a,'查找聊天记录');
    await a.getByLabel('搜索内容').fill('码头');
    await lastDialog(a).getByRole('button',{name:'搜索',exact:true}).click();
    await lastDialog(a).locator('.im-row').first().click();
    await a.locator('article[data-focus]').waitFor();
    await click(a,'回到最新');
    await click(a,'发起群聊');
    await a.getByLabel('群名称').fill('周末骑行');
    await lastDialog(a).getByRole('checkbox').check();
    await a.getByRole('button',{name:/创建群聊/}).click();
    await visible(a,'周末骑行');
    await click(a,'聊天信息');
    await a.getByLabel('群公告').fill('出发前检查车灯和头盔。');
    await click(a,'保存群资料');
    await a.locator('.im-announcement').waitFor();
    await close(a);
    await send(a,'路线和集合点发在这里。');
    await b.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).click();
    await visible(b,'路线和集合点发在这里。');
    await shot(b,'group');
    console.log('PASS favorites, search, group chat, announcement');
    // Media come only from generated test data and Chrome's fake capture device.
    const upload=async(p,file)=>{
        await p.locator('.im-compose input[type=file]').setInputFiles(file);
        await click(p,'发送消息');
    };
    const original=await a.locator('.im-avatar').first().screenshot();
    await upload(a,{name:'测试头像.png',mimeType:'image/png',buffer:original});
    await b.locator('.im-bubble img').last().waitFor();
    await click(b,'查看原图 测试头像.png');
    await b.locator('.image-viewer-stage img').waitFor();
    assert.equal(await b.locator('.image-viewer-stage img').evaluate(img=>img.src.includes('thumbnail')),false);
    await click(b,'关闭预览');
    await upload(a,{name:'路线.txt',mimeType:'text/plain',buffer:Buffer.from('仅用于测试 · 到码头集合')});
    await click(b,'预览');
    await visible(b,'仅用于测试 · 到码头集合');
    await close(b);
    await click(a,'录制语音');
    await a.locator('.voice-capture time').waitFor();
    await a.waitForTimeout(1200);
    await click(a,'结束录音');
    await a.locator('.im-compose .voice-player').waitFor();
    await click(a,'发送消息');
    await click(b,'播放语音消息');
    await button(b,'暂停语音消息').waitFor();
    const video=await a.evaluate(async()=>{
        const canvas=document.createElement('canvas');
        canvas.width=140;canvas.height=92;
        const ctx=canvas.getContext('2d');
        const recorder=new MediaRecorder(canvas.captureStream(10),{mimeType:'video/webm'});
        const pieces=[];
        const done=new Promise(resolve=>{
            recorder.ondataavailable=e=>pieces.push(e.data);
            recorder.onstop=async()=>resolve(Array.from(new Uint8Array(await new Blob(pieces).arrayBuffer())));
        });
        recorder.start();
        for(let i=0;i<9;i++){
            ctx.fillStyle='hsl('+i*20+'deg 65% 48%)';
            ctx.fillRect(0,0,140,92);
            await new Promise(resolve=>setTimeout(resolve,100));
        }
        recorder.stop();
        return done;
    });
    await upload(a,{name:'试播.webm',mimeType:'video/webm',buffer:Buffer.from(video)});
    await b.locator('.im-bubble video').evaluate(v=>v.play());
    await shot(b,'media');
    await click(a,'更多发送方式');await click(a,'位置');
    await a.getByLabel('地点名称').fill('测试集合点');
    await click(a,'填入我的位置');
    await click(lastDialog(a),'发送');
    await visible(b,'测试集合点');
    await click(a,'更多发送方式');await click(a,'链接');
    await a.getByLabel('网址').fill('https://example.org/synthetic/');
    await a.getByLabel('标题',{exact:true}).fill('测试路线链接');
    await click(lastDialog(a),'发送');
    await visible(b,'example.org');
    await click(a,'更多发送方式');await click(a,'名片');
    await a.getByLabel('名片身份').selectOption('AGENT');
    await click(lastDialog(a),'发送');
    await b.locator('.im-bubble').getByText(/Agent 名片/).first().waitFor();
    await click(a,'选择表情');await click(a,'😄');await click(a,'发送消息');
    await visible(b,'😄');
    console.log('PASS thumbnail, image, text file, recorded WAV playback, WebM playback, simulated geolocation, link, Agent card and emoji');
    await menu(a,'测试路线链接','多选');
    await a.locator('article').filter({hasText:'测试集合点'}).getByRole('checkbox').check();
    await click(a,'转发已选 2 条');
    await lastDialog(a).locator('.im-choices .im-row').filter({hasText:user('b')}).click();
    await click(a,'确认转发 · 2 条');
    await visible(a,'已转发');
    await b.locator('.im-rows .im-row').filter({hasText:'合并转发'}).first().click();
    await b.locator('.im-bundle').first().click();
    await lastDialog(b).getByText('测试集合点').waitFor();
    await close(b);
    await b.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).click();
    await send(a,'测试撤回');
    await visible(b,'测试撤回');
    await menu(a,'测试撤回','撤回');
    await b.locator('.im-event').filter({hasText:'撤回了一条消息'}).waitFor();
    console.log('PASS merged forward, recall');
    await editor(a).fill('多端草稿');
    await a.waitForTimeout(1050);
    await a.locator('.im-rows .im-row').getByText('林晓',{exact:true}).click();
    await a.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).click();
    assert.equal(await editor(a).inputValue(),'多端草稿');
    await a.route('**/api/im/state',r=>r.fulfill({status:503,json:{message:'测试服务器繁忙'}}),{times:1});
    await a.evaluate(()=>window.dispatchEvent(new Event('focus')));
    await a.getByRole('alert').filter({hasText:'测试服务器繁忙'}).waitFor();
    await shot(a,'temporary-error');
    assert.equal(await editor(a).inputValue(),'多端草稿');
    await click(a,'重试');
    await a.getByRole('alert').filter({hasText:'测试服务器繁忙'}).waitFor({state:'hidden'});
    let lost=0;
    await a.route('**/api/im/rooms/*/messages',async r=>{
        if(r.request().method()==='POST'){
            lost++;await r.fetch();await r.abort();
        } else await r.continue();
    });
    await send(a,'模拟发送回执丢失');
    assert.equal(lost,1);
    await visible(b,'模拟发送回执丢失');
    await a.waitForTimeout(650);
    assert.equal(await b.locator('.im-bubble').getByText('模拟发送回执丢失',{exact:true}).count(),1);
    console.log('PASS draft navigation, 503 revalidation and lost receipt');
    await a.unroute('**/api/im/rooms/*/messages');
    await a.locator('.im-queue > div').waitFor({state:'detached'});
    const a2=await actor('a',false);
    await a2.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).click();
    await click(a,'聊天信息');
    await a.getByRole('switch',{name:'置顶会话'}).click();
    await a.waitForTimeout(450);
    await a.getByRole('switch',{name:'消息免打扰'}).click();
    await a.waitForTimeout(450);
    await close(a);
    await click(a2,'聊天信息');
    assert.equal(await a2.getByRole('switch',{name:'置顶会话'}).isChecked(),true);
    assert.equal(await a2.getByRole('switch',{name:'消息免打扰'}).isChecked(),true);
    await close(a2);
    await editor(a).fill('设备一保留的内容');
    await a2.waitForFunction(()=>document.querySelector('.im-compose textarea')?.value==='设备一保留的内容');
    await a2.context().setOffline(true);
    await editor(a2).fill('设备二离线草稿');
    await send(b,'离线后补收测试');
    await editor(a).fill('设备一更新的内容');
    await a.waitForTimeout(1200);
    await a2.context().setOffline(false);
    await a2.evaluate(()=>window.dispatchEvent(new Event('online')));
    await visible(a2,'离线后补收测试');
    await click(a2,'使用云端草稿');
    assert.equal(await editor(a2).inputValue(),'设备一更新的内容');
    await editor(a).fill('');
    await a2.waitForFunction(()=>document.querySelector('.im-compose textarea')?.value==='');
    await a2.context().close();actors.pop();
    console.log('PASS separate same-account login, pin, mute, draft CAS conflict, offline reconnect');
    await send(b,'仅把本条测试原文用作私人检索来源');
    await visible(a,'仅把本条测试原文用作私人检索来源');
    await menu(a,'仅把本条测试原文用作私人检索来源','存为私人记忆来源');
    await visible(a,'私人记忆来源');
    assert.equal(await b.getByText('私人记忆来源',{exact:true}).count(),0);
    await shot(a,'private-memory');
    await menu(a,'仅把本条测试原文用作私人检索来源','移除记忆来源');
    await a.getByText('私人记忆来源',{exact:true}).waitFor({state:'hidden'});
    await send(b,'一次撤回测试');
    await visible(a,'一次撤回测试');
    await menu(a,'一次撤回测试','存为私人记忆来源');
    await visible(a,'私人记忆来源');
    await menu(b,'一次撤回测试','撤回');
    await a.getByText('私人记忆来源',{exact:true}).waitFor({state:'hidden'});
    await send(b,'Test this message');
    await visible(a,'Test this message');
    await menu(a,'Test this message','翻译');
    await click(lastDialog(a),'翻译');
    await visible(a,'本机合成译文');
    assert.equal(await b.getByText('本机合成译文').count(),0);
    await close(a);
    console.log('PASS local translation fixture, private memory selection, removal and recall');
    await a.setViewportSize({width:320,height:460});
    await a.emulateMedia({colorScheme:'dark'});
    for(const p of [a,b]){
        await click(p,'Agent 协作');
        await visible(p,'我的私人 Agent · 未加入');
        if(p===a)await assertUnclipped(p,'.im-grant .im-summary small','grant-off-320');
        await click(p,'允许加入');
        await button(p,'让 Agent 退出').waitFor();
        await visible(p,'我的私人 Agent · 已加入');
        if(p===a)await assertUnclipped(p,'.im-grant .im-summary small','grant-on-320');
        await close(p);
    }
    await a.setViewportSize({width:1280,height:820});
    await a.emulateMedia({colorScheme:'light'});
    // Change only the peer's media access while a creation form is open. Never reseal the old form.
    await click(a,'Agent 协作');
    await click(a,'发起协作');
    await a.getByLabel('目标',{exact:true}).fill('保留在旧授权下的目标');
    await a.getByLabel('授权范围').fill('不允许继续提交');
    await click(b,'Agent 协作');
    await media(b,true);
    await visible(a,'成员或授权已变化，请关闭后重新发起协作。');
    await media(b,false);
    assert.equal(await button(a,'提交委托').isDisabled(),true);
    assert.equal(await b.locator('.im-task-body').count(),0);
    await shot(a,'stale-create');
    await close(a);await close(a);await close(b);
    console.log('PASS 320px grant labels, frozen invitation on media grant replacement');
    await click(a,'Agent 协作');
    await click(a,'发起协作');
    await a.getByLabel('目标',{exact:true}).fill('协调周末骑行时间');
    await a.getByLabel('授权范围').fill('只分享双方重叠的半小时');
    await click(a,'提交委托');
    await visible(a,'等待接受');
    await click(b,'Agent 协作');
    await click(b,'接受协作');
    await visible(b,'协作中');
    await visible(b,'你已接受协作，等待方案');
    await visible(a,'对方已接受协作，等待方案');
    const date=offset=>{const d=new Date(Date.now()+offset*60000);return new Date(d.getTime()-d.getTimezoneOffset()*60000).toISOString().slice(0,16);};
    for(const [p,offset] of [[a,60],[b,70]]){
        await click(p,'匹配空闲时间');
        await p.getByLabel('开始',{exact:true}).fill(date(offset));
        await p.getByLabel('结束',{exact:true}).fill(date(offset+60));
        await click(p,'提交空闲时段');
        if(p===a)await b.getByText('已提交空闲时段，等待另一方提供时段').first().waitFor();
    }
    await click(a,'确认此方案');
    await b.locator('.im-task-body').getByText('一方已确认，等待另一方核对').waitFor();
    await shot(b,'proposal');
    await click(b,'确认此方案');
    await a.locator('.im-task-body').getByText('双方已确认',{exact:true}).waitFor();
    await click(a,'查看操作记录');
    await a.locator('.im-review small').first().waitFor();
    await a.locator('.im-review small').last().scrollIntoViewIfNeeded();
    await shot(a,'agreement');
    await click(a,'修改方案');
    await a.getByLabel('提交方案',{exact:true}).fill('此修改不应发出');
    await media(b,true);
    await visible(a,'协作、成员或授权已变化，请取消编辑后重新核对。');
    assert.equal(await button(a,'提交').isDisabled(),true);
    await shot(a,'stale-amend');
    await click(a,'取消编辑');
    await a.locator('.im-task-body').getByText('双方已确认',{exact:true}).waitFor();
    await click(a,'修改方案');
    await a.getByLabel('提交方案',{exact:true}).fill('改为下午见');
    await a.getByLabel('开始',{exact:true}).fill(date(210));
    await a.getByLabel('结束',{exact:true}).fill(date(240));
    await click(a,'提交');
    await visible(b,'改为下午见');
    await click(b,'取消协作');
    await a.locator('.im-task-body').getByText('已取消',{exact:true}).waitFor();
    await click(a,'发起协作');
    await a.getByLabel('目标',{exact:true}).fill('邀请协作整理照片');
    await a.getByLabel('授权范围').fill('仅在会话中讨论');
    await click(a,'提交委托');
    await click(b,'拒绝协作');
    for(const [p,actor] of [[a,'对方'],[b,'你']]){
        const card=p.locator('.im-task-body').filter({hasText:'邀请协作整理照片'});
        await card.getByText(actor+'已拒绝协作',{exact:true}).waitFor();
        await click(card,'查看操作记录');
        const expected=p===b?'我':'@'+user('b');
        await card.locator('.im-review small').filter({hasText:'第 2 版 · '+expected+' · 拒绝'}).waitFor();
        await shot(p,p===b?'rejected-mine':'rejected-peer');
    }
    await close(a);await close(b);
    console.log('PASS private match, confirmations, stale and current amendments, cancellation, acceptance and refusal from both accounts with actor evidence');
    await send(a,'@小林 普通手打名字');
    await click(a,'更多发送方式');
    await a.locator('.im-options button').filter({hasText:'@小林'}).click();
    await click(b,'Agent 协作');
    await media(b,false);
    await close(b);
    await editor(a).fill('已过期待点名');
    await visible(a,'助手授权已变化，请取消提及后重新选择。');
    assert.equal(await button(a,'发送消息').isDisabled(),true);
    await click(a,'取消提及');
    await click(a,'更多发送方式');
    await a.locator('.im-options button').filter({hasText:'@小林'}).click();
    await send(a,'请核对这条路线。');
    await visible(a,'消息已送达，助手暂不可用');
    assert.equal(await a.getByText('消息已送达，助手暂不可用',{exact:true}).count(),1);
    await click(a,'Agent 协作');await click(a,'让 Agent 退出');
    await button(a,'允许加入').waitFor();
    // Pending requests originate in the private assistant. Replay only that read state for layout.
    await a.setViewportSize({width:320,height:460});
    await a.emulateMedia({colorScheme:'dark'});
    await a.route('**/api/im/rooms/*/agents',async route=>{
        assert.equal(route.request().method(),'GET');
        const response=await route.fetch();
        const json=await response.json();
        const own=json.grants.find(g=>g.owner===route.request().headers()['x-linkmind-owner']);
        assert.equal(own.mode,'OFF');
        own.mode='REQUESTED';
        await route.fulfill({response,json});
    });
    await a.evaluate(()=>window.dispatchEvent(new Event('focus')));
    await visible(a,'我的私人 Agent · 待批准');
    await button(a,'拒绝').waitFor();
    await assertUnclipped(a,'.im-grant .im-summary small','grant-pending-replay-320');
    await a.unroute('**/api/im/rooms/*/agents');
    await a.evaluate(()=>window.dispatchEvent(new Event('focus')));
    await visible(a,'我的私人 Agent · 未加入');
    await close(a);
    await send(b,'普通聊天继续。');
    await visible(a,'普通聊天继续。');
    console.log('PASS explicit Agent mention only, model unavailable, grant revoked, ordinary messaging uninterrupted');
    await dimensions(a,390,460,'dark-group');

    await button(a,'聊天信息').press('Enter');
    await lastDialog(a).waitFor();
    await a.keyboard.press('Escape');
    await a.locator('dialog.im-modal[open]').waitFor({state:'detached'});
    assert.equal(await button(a,'聊天信息').evaluate(el=>document.activeElement===el),true);
    await button(a,'返回会话').press('Enter');
    await a.locator('.im-index').waitFor();
    await a.waitForFunction(()=>document.activeElement?.hasAttribute('data-room'));
    await a.setViewportSize({width:320,height:460});
    assert(await a.evaluate(()=>parseFloat(getComputedStyle(document.activeElement).outlineOffset)<0));
    await shot(a,'list-focus-320');
    await a.keyboard.press('Enter');
    await a.waitForFunction(()=>document.activeElement?.id==='im-room-title');
    await a.setViewportSize({width:1280,height:820});
    await editor(a).fill('选词');
    await editor(a).dispatchEvent('keydown',{key:'Enter',isComposing:true,keyCode:229});
    assert.equal(await editor(a).inputValue(),'选词');
    await editor(a).press('Shift+Enter');
    assert.equal(await editor(a).inputValue(),'选词\n');
    await editor(a).fill('相同文字，再发一次');
    await editor(a).press('Enter');
    await b.locator('.im-bubble').getByText('相同文字，再发一次').waitFor();
    await editor(a).fill('相同文字，再发一次');
    await editor(a).press('Enter');
    await b.locator('.im-bubble').getByText('相同文字，再发一次').nth(1).waitFor();
    console.log('PASS keyboard focus, IME guard, newline and two intentional sends');
    for(let i=0;i<36;i++){
        await send(a,'分页样本 '+i);
    }
    await button(b,'查看更早消息').waitFor();
    await click(b,'查看更早消息');
    await b.locator('.im-bubble').getByText('路线和集合点发在这里。').waitFor();
    await send(a,'翻页期间的新消息');
    await b.waitForTimeout(600);
    assert.equal(await b.locator('.im-bubble').getByText('翻页期间的新消息').count(),0);
    await click(b,'回到最新');
    await b.locator('.im-bubble').getByText('翻页期间的新消息').waitFor();
    await click(b,'查找聊天记录');
    await b.getByLabel('搜索内容').fill('路线和集合点发在这里。');
    await lastDialog(b).getByRole('button',{name:'搜索',exact:true}).click();
    await lastDialog(b).locator('.im-row').first().click();
    await b.locator('article[data-focus]').getByText('路线和集合点发在这里。').waitFor();
    await click(b,'回到最新');
    console.log('PASS older page, new arrival, search and earlier message navigation');

    const c=await actor('c');
    await click(c,'我的名片');
    await c.getByLabel('显示名称').fill('陈禾');
    await click(c,'保存名片');
    await c.locator('dialog.im-modal').waitFor({state:'detached'});
    await request(a,'c');
    await c.locator('.im-filter button').last().click();
    await lastDialog(c).locator('.im-row').first().click();
    await click(c,'拒绝');
    await button(c,'发送好友申请').waitFor();
    await close(c);await close(c);
    await request(c,'a');
    await accept(a);
    await click(a,'聊天信息');
    await click(a,'邀请好友');
    await lastDialog(a).getByRole('checkbox').check();
    await lastDialog(a).getByRole('button',{name:/邀请 ·/}).click();
    await c.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).click();
    await c.locator('.im-scroll .im-column').waitFor();
    await send(c,'新成员报到');
    assert.equal(await c.locator('.im-bubble').getByText('翻页期间的新消息').count(),0);
    await click(c,'聊天信息');
    assert.equal(await button(c,'保存群资料').count(),0);
    await close(c);
    await a.setViewportSize({width:390,height:844});
    await a.locator('.im-member small').filter({hasText:user('c')}).waitFor();
    await a.locator('.im-member small').filter({hasText:user('c')}).scrollIntoViewIfNeeded();
    await assertUnclipped(a,'.im-member .im-summary small','member-390');
    await a.setViewportSize({width:1280,height:820});
    // An offline device misses both directory transitions. Its room ID stays identical.
    const b2=await actor('b',false);
    await b2.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).click();
    await visible(b2,'新成员报到');
    await b2.context().setOffline(true);
    await editor(b2).fill('离开前待核对的发送');
    await click(b2,'发送消息');
    await b2.locator('.im-queue [role=alert]').waitFor();
    await editor(b2).fill('离开前本机草稿');
    await click(b,'聊天信息');
    await click(b,'退出群聊');
    await a.locator('.im-member small').filter({hasText:user('b')}).waitFor({state:'detached'});
    await click(a,'邀请好友');
    await lastDialog(a).getByRole('checkbox').check();
    await lastDialog(a).getByRole('button',{name:/邀请 ·/}).click();
    await a.locator('.im-member small').filter({hasText:user('b')}).waitFor();
    await b2.context().setOffline(false);
    await b2.evaluate(()=>window.dispatchEvent(new Event('online')));
    await b2.locator('.im-bubble').getByText('新成员报到').waitFor({state:'detached'});
    await b2.waitForFunction(()=>document.querySelector('.im-compose textarea')?.value==='');
    assert.equal(await b2.locator('.im-queue > div').count(),0);
    assert.equal(await b2.evaluate(()=>Object.keys(sessionStorage).filter(k=>k.startsWith('linkmind.pending.'))
        .some(k=>sessionStorage.getItem(k).includes('离开前'))),false);
    await click(b2,'Agent 协作');
    await visible(b2,'我的私人 Agent · 未加入');
    assert.equal(await b2.locator('.im-task-body').count(),0);
    await close(b2);
    await send(b2,'再次加入后可正常发言');
    await b2.context().close();actors.pop();
    await b.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).click();
    await visible(b,'再次加入后可正常发言');
    console.log('PASS offline rejoin isolated history, authority, task cards, queue and local draft');
    const manage=a.getByLabel('管理 林晓');
    await manage.selectOption('ROLE');
    await lastDialog(a).getByText('管理员 · @'+user('b')).waitFor();
    await manage.selectOption('TRANSFER');
    await button(a,'退出群聊').waitFor();
    await click(b,'聊天信息');
    await button(b,'解散群聊').waitFor();
    await b.getByLabel('管理 陈禾 @'+user('c')).selectOption('REMOVE');
    await c.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).waitFor({state:'detached'});
    await c.locator('.im-bubble').getByText('新成员报到').waitFor({state:'detached'});
    await click(a,'退出群聊');
    await a.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).waitFor({state:'detached'});
    await click(b,'解散群聊');
    await b.locator('.im-rows .im-row').filter({hasText:'周末骑行'}).waitFor({state:'detached'});
    console.log('PASS request rejection, invite, history isolation, roles, owner transfer, removal, leave, disband');

    await a.locator('.im-filter button').last().click();
    await lastDialog(a).locator('.im-row').filter({hasText:'林晓'}).click();
    await a.getByLabel('好友备注').fill('骑行搭档');
    await click(a,'保存备注');
    await a.locator('.im-rows .im-row').getByText('骑行搭档').waitFor();
    assert.equal(await b.getByText('骑行搭档').count(),0);
    await click(a,'加入黑名单');
    await button(a,'移出黑名单').waitFor();
    await b.locator('.im-rows .im-row').filter({hasText:'陈禾'}).click();
    await visible(b,'当前无法发送消息，可在聊天信息中查看联系人。');
    await click(a,'移出黑名单');
    await button(a,'发送好友申请').waitFor();
    await close(a);await close(a);
    await request(a,'b');
    await accept(b);
    await editor(b).waitFor();
    await a.locator('.im-filter button').last().click();
    await lastDialog(a).locator('.im-row').filter({hasText:user('b')}).click();
    await click(a,'删除好友');
    await visible(b,'当前无法发送消息，可在聊天信息中查看联系人。');
    console.log('PASS private alias, block, unblock, re-establish friendship, remove friend');
    assert.deepEqual(errors,[]);
} catch(e) {
    console.log('Page errors',errors);
    for(const [i,p] of actors.entries()) {
        await shot(p,'failure-'+i);
        console.log('Synthetic test view',i,(await p.locator('body').innerText()).slice(-500));
    }
    throw e;
} finally {
    await browser.close();
}
