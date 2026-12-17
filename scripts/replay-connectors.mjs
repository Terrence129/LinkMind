// Run after npm run build in frontend. Entirely synthetic browser replay, including every API route.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';

const frontend = fileURLToPath(new URL('../frontend/', import.meta.url));
const require = createRequire(resolve(frontend, 'package.json'));
const {chromium} = require('playwright-core');
const dist = process.argv[2] ? resolve(process.argv[2]) : resolve(frontend, 'dist');
const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {});
const origin = 'http://127.0.0.1:4001';

async function review(viewport, colorScheme) {
    const page = await browser.newPage({viewport, colorScheme, reducedMotion: 'reduce'});
    const errors = [];
    page.on('pageerror', error => errors.push(String(error)));
    page.setDefaultTimeout(6500);
    const main = {id: 'main', entry: 'MAIN', title: '私人助手'};
    const app = {id: 'test', name: '项目工具', provider: '示例目录', endpoint: 'https://fixture.invalid/mcp', description: '查找团队工单'};
    const tools = [{name: 'lookup', description:'按编号查询', readOnly:true, inputSchema:{}},
        {name:'write', description:'新建工单', readOnly:false, inputSchema:{}},
        ...Array.from({length:1498}, (_,i) => ({name:'extra-'+i, description:'示例', readOnly:true, inputSchema:{}}))];
    const connection = {id: 'one', name: app.name, endpoint: app.endpoint, account: '工作账号', auth: 'NONE',
        kind: 'MCP', status:'READY', tools, version: 1, allowed: tools.map(t=>t.name), automatic: tools.filter(t=>t.readOnly).map(t=>t.name)};
    const request = {id:'r1', conversationId:'main', kind:'CONNECT', name:app.name, reason:'需要核对项目', appId:app.id,
        endpoint:app.endpoint, createdAt:'2026-12-12T12:00:00Z'};
    const bundle = {id:'finance', name:'行情服务', services:['行情','公告'].map((name,i) => ({
        id:'finance-'+i, name, endpoint:'https://data.invalid/mcp/'+i, description:name+'查询'
    }))};
    const state = {bundles:[bundle],approval:{modes:{}},presetAuth:{}, missingOAuthClients:['https://manual.invalid/mcp'], requests:[request], history:[], watches:[], connections:[]};
    const posts = [];
    let remote = 0;
    await page.route('**/*', async route => {
        const r = route.request();
        const url = new URL(r.url());
        if (url.origin !== origin) {errors.push(url.origin); return route.abort();}
        const path = url.pathname;
        if (path === '/' || path.startsWith('/assets/')) return route.fulfill({path: dist + (path === '/' ? '/index.html' : path)});
        const ok = json => route.fulfill({json});
        if (path === '/api/releases') return ok({versions:[],readings:[]});
        if (path === '/api/activity/attention') return ok({pending:0});
        if (path === '/api/session') return ok({owner:'test-owner', username:'demo', role:'USER'});
        if (path.startsWith('/api/voice/web/')) return ok({messages:[],choice:{enabled:false,mode:'OFF'}});
        if (path === '/api/models') return ok([{provider:'local', model:'synthetic'}]);
        if (path === '/api/assistant/profile') return ok({deleted:false,revision:1,displayName:'私人助手',avatar:'',style:'',instructions:'',introduced:true});
        if (path === '/api/health') return ok({status:'up'});
        if (path === '/api/conversations/main') return ok(main);
        if (path === '/api/conversations/main/messages') return ok({conversation:main, turns:[], messages:[
            {id:'msg-1', sequence:1, turnId:'t1', clientMessageId:'normal', role:'user', text:'【应用连接回执】用户消息'},
            {id:'msg-2', sequence:2, turnId:'t2', clientMessageId:'receipt-id', role:'user', text:'【应用连接回执】系统记录'}
        ]});
        if (path === '/api/channel') return ok({status:'UNCONFIGURED',threads:[]});
        if (path === '/api/connectors/receipts') return ok(['receipt-id']);
        if (path === '/api/connectors/activity') return ok({...state,connections:state.connections.map(({id,name,account})=>({id,name,account}))});
        if (path === '/api/activity/records') return ok({entries:[]});
        if (path === '/api/activity/filters') return ok({applications:[], threads:[],work:[]});
        if (path === '/api/connectors/requests') return ok(state.requests);
        if (path === '/api/connectors') return ok(state);
        if (path === '/api/connectors/catalog') {
            if (url.searchParams.get('remote') === 'true') remote++;
            return ok({apps:[app,{...app,id:'manual',name:'需预配置',endpoint:'https://manual.invalid/mcp'}, bundle.services[0]], warning:remote ? '公共目录不可用，保留本地匹配。' : undefined});
        }
        if (path.startsWith('/api/connectors/') && r.method() === 'POST') {
            const fields = r.postDataJSON();
            posts.push({path, fields});
            if (path === '/api/connectors/oauth/probe') {
                if (fields.arguments.key === 404) return ok({status:'NOT_FOUND',detail:'请检查地址或访问权限'});
                return ok(fields.arguments.key === 12
                    ? {status:'RETURNED',detail:'已返回示例',data:{label:'受控样例'}}
                    : {status:'DENIED',detail:'凭据不足'});
            }
            if (path === '/api/connectors/connect-services') {
                const rows=fields.services.map(s => ({...connection,id:s.id,endpoint:s.endpoint,auth:'API_KEY',
                    name:bundle.name+' · '+bundle.services.find(x=>x.id===s.id).name,account:'个人',credentialId:'shared',serviceId:s.id}));
                state.connections = rows;
                if (fields.setup.resume) state.requests = [];
                return ok(rows);
            }
            if (path === '/api/connectors/approval') {
                state.approval.modes[fields.scope==='account'?'account/shared':fields.scope]=fields.mode;
                return ok({});
            }
            if (path === '/api/connectors/connect') {
                if (fields.auth === 'OAUTH') {
                    const draft = {...connection,id:'oauth',auth:'OAUTH',allowed:[],automatic:[],tools:[],status:'DRAFT'};
                    state.connections = [draft];
                    return ok({connection:draft, authorizationUrl:'https://auth.invalid/authorize'});
                }
                state.connections = [connection];
                return ok({connection});
            }
            if (path === '/api/connectors/one/activate') {
                Object.assign(connection, fields, {status:'READY', version:2});
                state.requests = [];
                return ok({connection});
            }
            if (path === '/api/connectors/requests/unknown1/acknowledge') {
                state.history[0].status = 'CHECKED';
                return ok({});
            }
            if (path === '/api/connectors/requests/r2/approve' && !fields.confirmationId) {
                const confirmation = {id:'prompt-id',question:'仅本次允许？',message:'核对收件人 <img src="invalid"> ' + 'a'.repeat(180)};
                state.requests[0].confirmation = confirmation;
                return ok({confirmation});
            }
            if (path === '/api/connectors/requests/r2/approve' || path === '/api/connectors/requests/r3/use') {
                state.requests = [];
                return ok({});
            }
            if (path === '/api/connectors/watches/p1/stop') {
                state.watches = [];
                return ok({});
            }
            if (path === '/api/connectors/one/disconnect') {
                state.connections = [];
                return ok({});
            }
            errors.push(path);
        }
        if (path.includes('settings')) return route.fulfill({status:404, json:{message:'fixture'}});
        return ok([]);
    });
    const button = name => page.getByRole('button', {name, exact:true});
    const noOverflow = async () => assert(await page.evaluate(() =>
        document.documentElement.scrollWidth <= innerWidth &&
        [...document.querySelectorAll('dialog[open] :is(.settings-page, .cx, .cx-connections, .conn-sub, .service-grid)')]
            .every(el => el.scrollWidth <= el.clientWidth + 1)));
    await page.goto(origin);
    await page.getByText('应用连接回执', {exact:true}).waitFor();
    assert.equal(await page.locator('.message.user').count(),1);
    await page.locator('.message.user').getByText('【应用连接回执】用户消息').waitFor();
    const receipt = page.locator('.cx-receipt');
    assert.equal(await receipt.getByText(/系统记录/).isVisible(),false);
    await receipt.locator('summary').click();
    await receipt.getByText(/系统记录/).waitFor();
    await receipt.locator('summary').click();
    await button('查看请求').click();
    await button('检查并连接').click();
    await page.getByLabel('账号或工作区备注').fill(connection.account);
    await page.getByLabel('认证方式').selectOption('NONE');
    await button('连接并启用全部工具').click();
    assert.equal(posts.length, 0);
    await page.getByRole('checkbox', {name:/我信任/}).check();
    await noOverflow();
    await button('连接并启用全部工具').click();
    await page.getByText('已选 1500 项 · 自动读取 1499 项').waitFor();
    assert.ok(await page.getByRole('checkbox', {name:/lookup/}).isChecked());
    assert.deepEqual(await page.locator('.cx-tool .settings-switch').first()
        .evaluate(el => [el.offsetWidth, el.offsetHeight]), [40, 24]);
    assert.equal(await page.locator('.cx-tool').count(),20);
    await button('显示更多工具').click();
    assert.equal(await page.locator('.cx-tool').count(),40);
    const reads = page.getByRole('checkbox', {name:/允许此工具自动读取/});
    assert.ok(await reads.first().isChecked());
    await reads.first().uncheck();
    await page.getByText(/按工具授权，不限制不同查询参数/).first().waitFor();
    await page.getByRole('checkbox', {name:/write/}).uncheck();
    assert.equal(await page.getByRole('checkbox',{name:/允许此工具自动读取/}).count(), 39);
    await page.getByLabel('搜索工具').fill('查询');
    assert.equal(await page.getByRole('checkbox', {name:/write/}).count(), 0);
    await page.getByRole('checkbox', {name:/我已核对/}).check();
    await noOverflow();
    await button('授权并继续原任务').click();
    await page.getByRole('dialog').waitFor({state:'hidden'});
    assert.equal(posts[0].fields.requestId, 'r1');
    assert.deepEqual(posts[1].fields, {version:1, requestId:'r1', allowed:tools.filter(t=>t.name!=='write').map(t=>t.name), automatic:tools.filter(t=>t.readOnly && t.name!=='lookup').map(t=>t.name)});
    if (process.env.LINKMIND_GRANTS_ONLY === '1') {
        assert.deepEqual(errors, []);
        await page.close();
        console.log('Passed connector grants at ' + viewport.width + 'px');
        return;
    }
    state.requests = [{...request, id:'r2', connectionId:'one', kind:'CALL', tool:'write', arguments:{title:'单据'+'长'.repeat(100)}}];
    state.watches = [{id:'p1',connectionId:'one',tool:'lookup',status:'ACTIVE',intervalSeconds:120}];
    await page.reload();
    await button('查看请求').click();
    await page.getByText(/单据长/).waitFor();
    await noOverflow();
    await button('确认本次操作').click();
    await button('仅允许本次').waitFor();
    assert.equal(await page.locator('.cx-confirmation img').count(),0);
    assert(await page.locator('.cx-confirmation h3').evaluate(el=>el===document.activeElement));
    assert.equal(posts.length,3);
    await noOverflow();
    await button('仅允许本次').click();
    assert.deepEqual(posts[3],{path:'/api/connectors/requests/r2/approve',fields:{confirmationId:'prompt-id'}});
    await page.getByRole('dialog').waitFor({state:'hidden'});
    assert.equal(posts[2].path, '/api/connectors/requests/r2/approve');
    if (await button('会话列表').isVisible()) await button('会话列表').click();
    await button('活动').click();
    await button('正在关注').click();
    await page.getByText('应用关注',{exact:true}).waitFor();
    await button('管理应用连接').click();
    await button('停止关注').click();
    await button('确认停止').click();
    await page.getByText('已停止关注。').waitFor();

    const manage = button('管理 项目工具 工作账号');
    await manage.focus();
    await page.keyboard.press('Enter');
    assert.equal(await manage.getAttribute('aria-expanded'), 'true');
    assert(await button('调整权限').isVisible());
    assert(await button('添加应用').isVisible());
    await manage.press('Space');
    await button('调整权限').waitFor({state:'hidden'});
    assert.equal(await manage.getAttribute('aria-expanded'), 'false');
    assert.equal(await button('调整权限').count(), 0);
    assert(await manage.evaluate(el => el === document.activeElement));
    await button('添加应用').click();
    await page.getByLabel('搜索应用目录').fill('项目工具');
    await button('连接 项目工具').waitFor();
    const grid = page.locator('.service-grid');
    assert.equal(await grid.getByRole('button').count(), 4);
    assert.deepEqual(await grid.evaluate(el => {
        const tile = el.querySelector('.service-tile');
        const css = getComputedStyle(tile);
        return [getComputedStyle(el).gap, css.padding, css.borderRadius, tile.querySelector('.initial').textContent];
    }), ['10px', '14px', '14px', '项']);
    assert.equal(remote, 0);
    await button('联网搜索').click();
    await page.getByText(/公共目录不可用/).waitFor();
    assert.equal(remote, 1);
    await noOverflow();
    await button('连接 需预配置').click();
    await page.getByText(/后端配置 OAuth 客户端/).waitFor();
    assert.equal(await page.locator('select').last().inputValue(), 'TOKEN');
    assert.ok(await page.locator('option[value=OAUTH]').evaluate(option => option.disabled));
    await noOverflow();
    await button('选择其他服务').click();
    await button('自定义连接').click();
    await button('OpenAPI').click();
    assert.equal(await button('OpenAPI').getAttribute('aria-pressed'), 'true');
    assert.equal(await button('远程 MCP').getAttribute('aria-pressed'), 'false');
    await page.getByLabel('应用名称').fill('预约');
    await page.getByLabel(/API 基础地址/).fill('https://fixture.invalid/');
    await page.getByLabel(/OpenAPI 描述/).fill('{invalid}');
    await page.getByLabel('账号或工作区备注').fill('测试');
    await page.getByLabel('认证方式').selectOption('NONE');
    await page.getByRole('checkbox',{name:/我信任/}).check();
    await button('连接并启用全部工具').click();
    await page.getByRole('alert').filter({hasText:/512 KB/}).waitFor();
    assert.equal(await page.getByLabel('应用名称').inputValue(), '预约');
    await noOverflow();
    await button('选择其他服务').click();
    await button('取消').click();
    await manage.click();
    await button('断开连接').click();
    assert.equal(posts.length,5);
    await button('确认断开').click();
    await page.getByText('已断开连接。').waitFor();
    assert.equal(posts.length,6);
    await button('添加应用').click();
    await button('连接 项目工具').click();
    await page.getByLabel('账号或工作区备注').fill('另一个账号');
    assert.equal(await page.getByLabel('认证方式').inputValue(),'AUTO');
    await page.getByLabel('认证方式').selectOption('OAUTH');
    await page.getByRole('checkbox',{name:/我信任/}).check();
    await page.context().route('https://auth.invalid/authorize', route => route.fulfill({body:'Login'}));
    const popup = page.waitForEvent('popup');
    await button('开始登录').click();
    const login = await popup;
    await login.waitForURL('https://auth.invalid/authorize');
    assert.equal(await login.evaluate(() => window.opener), null);
    assert.equal(await login.evaluate(() => document.referrer), '');
    await login.close();
    const launch = page.getByRole('link', {name:/打开授权页/});
    assert.equal(await launch.getAttribute('href'), 'https://auth.invalid/authorize');
    assert.equal(await launch.getAttribute('rel'), 'noopener noreferrer');
    state.missingOAuthClients.push(app.endpoint);
    Object.assign(state.connections[0], {version:2,status:'INVALID'});
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await page.getByText(/后端配置 OAuth 客户端/).waitFor();
    assert.ok(await button('重新认证').isDisabled());
    state.missingOAuthClients.pop();
    Object.assign(state.connections[0], {version:3,status:'REVIEW',tools:tools.slice(0,2)});
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await page.getByText('待核对权限', {exact:true}).waitFor();
    assert.equal(await launch.count(),0);
    assert.ok(await button('重新认证').isEnabled());
    assert.equal(posts.length,7);
    const probe = page.getByText('验证只读接口', {exact:true});
    assert.equal(await probe.count(),0);
    Object.assign(state.connections[0], {kind:'OPENAPI',version:4,auth:'TOKEN'});
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await probe.click(); // only the read-only operation has a verification action
    assert.equal(await probe.count(),1);
    const params = page.getByLabel('验证参数（JSON 对象）');
    await params.fill('[12]');
    await button('仅验证一次').click();
    await page.getByText(/参数须为 JSON 对象/).waitFor();
    assert.equal(posts.length,7);
    await params.fill('{"key":0}');
    await button('仅验证一次').click();
    await page.getByRole('alert').filter({hasText:/服务拒绝访问/}).waitFor();
    await params.fill('{"key":12}');
    await button('仅验证一次').click();
    await page.getByText(/受控样例/).waitFor();
    await noOverflow();
    assert.equal(posts.length,9);
    assert.deepEqual(posts[8], {path:'/api/connectors/oauth/probe',fields:{version:4,tool:'lookup',arguments:{key:12}}});
    assert.equal(await page.getByRole('checkbox',{name:/lookup/}).isChecked(),false);
    await params.fill('{"key":404}');
    await button('仅验证一次').click();
    await page.getByRole('alert').filter({hasText:/服务返回 404/}).waitFor();
    state.connections[0].version++;
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await page.getByText(/服务返回 404/).waitFor({state:'detached'});
    await probe.click();
    assert.equal(await params.inputValue(),'');
    Object.assign(state.connections[0], {status:'READY',version:6,allowed:['lookup']});
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await button('调整权限').click();
    assert.equal(await probe.count(),1);
    state.history = [{id:'unknown1', connectionId:'oauth',tool:'write',status:'UNKNOWN',createdAt:request.createdAt}];
    state.requests = [{...request,id:'r3',compatibleIds:['oauth']}];
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await page.getByText('最近操作 · 1').click();
    await button('我已核对外部记录').click();
    await page.getByText(/不证明原操作成功，也不会重发/).waitFor();
    await button('取消').click();
    assert.equal(posts.length,10);
    await button('我已核对外部记录').click();
    await button('确认已核对').click();
    await page.getByText(/本人已核对/).waitFor();
    assert.deepEqual(posts[10], {path:'/api/connectors/requests/unknown1/acknowledge',fields:{}});
    assert.equal(await button('我已核对外部记录').count(),0);
    await manage.click();
    await page.getByRole('dialog').getByRole('button',{name:'查看请求'}).click();
    await button('使用此连接继续').click();
    await page.getByText('已处理应用请求。').waitFor();
    assert.deepEqual(posts[11], {path:'/api/connectors/requests/r3/use',fields:{connectionId:'oauth',version:6}});
    // A long account label may be abbreviated in the list, but must be readable before changing access.
    const longAccount = 'team'.repeat(40);
    state.connections[0].account = longAccount;
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    const account = button('管理 项目工具 ' + longAccount);
    await account.click();
    assert(await account.locator('.svc-detail').evaluate(el => el.scrollWidth <= el.clientWidth + 1));
    await noOverflow();
    assert.equal(posts.length,12);
    await account.click();
    await button('添加应用').click();
    await button('连接 行情服务').click();
    await page.getByLabel('API Key',{exact:true}).fill('synthetic-secret');
    assert(await page.getByText('连接范围 · 行情、公告').isVisible());
    await page.getByText('连接范围 · 行情、公告').click();
    const all = page.getByLabel('选择全部服务');
    assert(await all.isChecked());
    await all.uncheck();
    assert(await button('同意连接').isDisabled());
    await all.check();
    await noOverflow();
    await page.getByText('连接范围 · 行情、公告').click();
    if (process.env.LINKMIND_UI_EVIDENCE) await page.screenshot({path:process.env.LINKMIND_UI_EVIDENCE+'/connect-'+viewport.width+'.png'});
    await button('同意连接').click();
    await page.getByText(/已启用 2 \/ 2/).waitFor();
    assert.equal(posts[12].fields.services.length,2);
    assert.equal(posts[12].fields.setup.token,'synthetic-secret');
    assert.equal(posts[12].fields.setup.auth,'API_KEY');
    const group=button('管理 行情服务 个人');
    await group.click();
    assert.equal(await page.locator('.cx-connections .model-conn').count(),1);
    if (process.env.LINKMIND_UI_EVIDENCE) await page.screenshot({path:process.env.LINKMIND_UI_EVIDENCE+'/group-'+viewport.width+'.png'});
    await page.locator('.cx-services button').first().click();
    assert.equal(await button('更换共享 Key').count(),1);
    assert.equal(await button('断开此服务').count(),1);
    await page.getByText('操作确认 · 允许低风险操作',{exact:true}).click();
    await page.getByLabel('此账号',{exact:true}).selectOption('ASK');
    await page.getByText('操作确认 · 每次询问',{exact:true}).waitFor();
    assert.equal(posts[13].fields.scope,'account');
    await noOverflow();
    state.connections[1].status='INVALID';
    state.connections.push({...state.connections[0],id:'extra',credentialId:'second',account:'工作'});
    state.presetAuth[app.endpoint]='NONE';
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await page.getByText('部分需要检查',{exact:true}).waitFor();
    await page.getByLabel('选择账号').selectOption('second');
    assert.equal(await page.locator('.cx-services button').count(),1);
    await noOverflow();
    await button('添加应用').click();
    await button('连接 项目工具').click();
    assert.equal(await page.getByLabel('认证方式').count(),0);
    assert.equal(await page.getByLabel('账号或工作区备注').count(),0);
    await button('同意启用').click();
    await button('管理 项目工具 工作账号').waitFor();
    assert.equal(posts[14].fields.auth,'NONE');
    assert.equal(posts[14].fields.account,'默认账号');
    await button('添加账号').click();
    assert.equal(await page.getByLabel('账号或工作区备注').inputValue(),'账号 2');
    assert.equal(await page.getByLabel('认证方式').count(),0);
    await page.locator('.section-tools').getByRole('button',{name:'取消',exact:true}).click();
    state.connections=[];
    state.requests=[{...request, id:'scope-request',appId:bundle.services[1].id,endpoint:bundle.services[1].endpoint,name:bundle.name}];
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await page.getByRole('dialog').getByRole('button',{name:'查看请求'}).click();
    await page.getByText('连接范围 · 公告',{exact:true}).waitFor();
    await page.getByLabel('API Key',{exact:true}).fill('synthetic');
    await button('同意连接并继续原任务').click();
    await button('管理 行情服务 个人').waitFor();
    assert.equal(posts[15].fields.setup.resume,true);
    assert.equal(posts[15].fields.setup.requestId,'scope-request');
    assert.deepEqual(posts[15].fields.services.map(s=>s.id),['finance-1']);
    assert.deepEqual(errors,[]);
    await page.close();
    console.log('Passed connector UI on ' + viewport.width + 'px in ' + colorScheme);
}
try {
    await review({width:375,height:800},'dark');
    await review({width:820,height:390},'light');
    await review({width:1280,height:900},'light');
} finally {await browser.close();}
