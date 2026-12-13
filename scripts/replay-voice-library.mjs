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
    const page = await browser.newPage({viewport:{width,height:844}});
    page.setDefaultTimeout(5000);
    const errors = [];
    page.on('pageerror',e=>errors.push(e.message));
    const main = {id:'main',entry:'MAIN',title:'私人助手'};
    const flash = {id:'a',name:'安欢',sample:'你好',model:'Flash',gender:'女',language:'多语种与方言',status:'OK'};
    const settings = {configured:true,scopes:[{scope:'global',label:'全部入口'},{scope:'web',label:'网页',parent:'global'}],
        preferences:[{scope:'global',enabled:true,mode:'MATCH',voice:'a'}],
        sounds:[flash,{...flash,id:'ja',name:'Nagi',language:'日语',sample:'こんにちは',gender:'男'},
            {...flash,id:'plus:a',model:'Plus'},{...flash,id:'mine',custom:true,name:'我的声音 A',language:'我的声音'}]};
    const requests = [];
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
        if (path==='/api/voice') return ok(settings);
        if (path==='/api/voice/settings') {
            const change=r.postDataJSON();
            requests.push(change);
            settings.preferences=settings.preferences.filter(p=>p.scope!==change.scope).concat(change);
            return ok(settings);
        }
        if (path==='/api/voice/preview') {
            requests.push(r.postDataJSON());
            return route.fulfill({status:502,json:{message:'试听失败'}});
        }
        if(path.includes('settings')) return route.fulfill({status:404,json:{message:'fixture'}});
        return ok([]);
    });
    const button=name=>page.getByRole('button',{name,exact:true}).first();
    await page.goto(origin);
    if(width<600) await button('会话列表').click();
    await button('设置').click();
    if(width<600) await page.getByRole('combobox',{name:'设置栏目'}).selectOption('voice');
    else await button('声音').click();
    await page.getByLabel('应用到').selectOption('web');
    await page.getByLabel('搜索音色').fill('日语');
    await button('试听 Nagi 日语').click();
    await page.getByText('试听失败',{exact:true}).waitFor();
    await page.getByRole('button',{name:/^Plus/}).click();
    assert.deepEqual(requests,[{voice:'ja',text:'こんにちは'}]);
    await button('选用').click();
    await button('恢复跟随').waitFor();
    assert.equal(requests.at(-1).scope,'web');
    assert.equal(requests.at(-1).voice,'plus:a');
    await button('恢复跟随').click();
    await page.locator(".voice-library").getByText(/跟随上级 ·/).waitFor();
    assert.equal(requests.at(-1).voice,null);
    assert.equal(settings.preferences[0].voice,'a');
    assert(await page.evaluate(()=>[...document.querySelectorAll('.settings-page,.voice-library,.voice-results,.voice-models')]
        .every(el=>el.scrollWidth<=el.clientWidth+1)));
    assert.deepEqual(errors,[]);
    console.log('Voice library OK',width);
    await page.close();
}

try {await check(1280);await check(390);} finally {await browser.close();}
