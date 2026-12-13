// Synthetic UI replay after building frontend. No requests reach the speech service.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {fileURLToPath} from 'node:url';
const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require('playwright-core');
const dist = fileURLToPath(new URL('../frontend/dist',import.meta.url));
const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath:process.env.LINKMIND_CHROMIUM} : {});
const origin = 'http://127.0.0.1:4001';

async function check(width) {
    const page = await browser.newPage({viewport:{width,height:844},colorScheme:width===390?'dark':'light'});
    page.setDefaultTimeout(5000);
    const errors = [];
    page.on('pageerror',e=>errors.push(e.message));
    const main = {id:'main',entry:'MAIN',title:'私人助手'};
    const thread={id:'room',kind:'direct',title:'小陈',agentUnread:0,preview:null};
    const rows=['incoming','outgoing'].map((direction,i)=>({id:String(i+1),serverId:String(i+1),
        direction,sender:'小陈',text:'[语音]',revision:'stable',actions:['voice','reply'],createdAt:'2026-12-13T11:59:00Z'}));
    await page.route('**/*',async route=>{
        const r = route.request();
        const url = new URL(r.url());
        if (url.origin!==origin) return route.abort();
        const path = url.pathname;
        if (path==='/' || path.startsWith('/assets/')) return route.fulfill({path:dist+(path==='/'?'/index.html':path)});
        const ok = json=>route.fulfill({json});
        if (path==='/api/session') return ok({owner:'test',username:'demo',role:'USER'});
        if (path==='/api/releases') return ok({versions:[],readings:[]});
        if (path==='/api/activity/attention') return ok({pending:0});
        if (path==='/api/models') return ok([{provider:'local',model:'test'}]);
        if (path==='/api/conversations/main') return ok(main);
        if (path==='/api/conversations/main/messages') return ok({conversation:main,turns:[],messages:[]});
        if (path.startsWith('/api/voice/web/')) return ok({messages:[],choice:{enabled:false,mode:'TEXT'}});
        if (path==='/api/channel/inbox') return ok({application:'wechat',apps:[{id:'wechat',label:'微信'}],
            status:'LISTENING',account:'我',directoryStatus:'READY',threads:[thread],previewsAvailable:true});
        if (path==='/api/channel/threads/room/messages') return ok({messages:rows,sent:['2'],mediaVersion:1});
        if (path.endsWith('/typing')) return ok(false);
        if (path.endsWith('/actions/voice')) {
            const incoming=url.searchParams.get('message')==='1';
            const seconds=incoming?6:3;
            if(url.searchParams.has('info')) return ok({seconds,transcript:incoming?'行，这条用语音发给你了，听一下效果。':null});
            const body=Buffer.alloc(44+16000*seconds);
            body.write('RIFF');body.writeUInt32LE(body.length-8,4);body.write('WAVEfmt ',8);
            body.writeUInt32LE(16,16);body.writeUInt16LE(1,20);body.writeUInt16LE(1,22);
            body.writeUInt32LE(8000,24);body.writeUInt32LE(16000,28);body.writeUInt16LE(2,32);body.writeUInt16LE(16,34);
            body.write('data',36);body.writeUInt32LE(body.length-44,40);
            return route.fulfill({contentType:'audio/wav',body});
        }
        return ok([]);
    });
    await page.goto(origin+'/?channel=inbox&thread=room');
    const sent=page.locator('.outbound .channel-voice');
    const received=page.locator('.channel-message:not(.outbound) .channel-voice');
    await page.getByText('6″',{exact:true}).waitFor();
    assert.equal(await sent.innerText(),'3″');
    assert((await received.boundingBox()).width>(await sent.boundingBox()).width);
    await sent.click();
    await page.locator('.outbound .channel-voice[aria-pressed=true]').waitFor();
    await received.click();
    await page.locator('.channel-message:not(.outbound) .channel-voice[aria-pressed=true]').waitFor();
    assert.equal(await sent.getAttribute('aria-pressed'),'false');
    await received.click();
    await page.waitForFunction(()=>!document.querySelector('.channel-voice[aria-pressed=true]'));
    assert(await page.evaluate(()=>document.body.scrollWidth<=innerWidth));
    await page.locator(".splash").waitFor({state:"detached"});
    await page.locator(".channel-lines").screenshot({path:"/tmp/lm-bubbles-"+width+".png"});
    assert.deepEqual(errors,[]);
    console.log('Channel voice OK',width);
    await page.close();
}

try {await check(1280);await check(390);} finally {await browser.close();}
