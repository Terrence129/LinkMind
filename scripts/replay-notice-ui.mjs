// Invoked only by the synthetic sidecar replay, with a fresh owner and ephemeral loopback ports.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {pathToFileURL} from 'node:url';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const {createServer} = await import(pathToFileURL(require.resolve('vite')));
const {NOTICE_WEB, NOTICE_OWNER, NOTICE_PASSWORD, NOTICE_ID} = process.env;
const server = await createServer({server: {port: Number(NOTICE_WEB), strictPort: true}});
await server.listen();
try {
    const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {});
    try {
        const page = await browser.newPage({viewport: {width: 390, height: 844}});
        await page.goto('http://127.0.0.1:' + NOTICE_WEB);
        await page.getByLabel('身份').fill(NOTICE_OWNER);
        await page.getByLabel('密码').fill(NOTICE_PASSWORD);
        await page.getByRole('button', {name: '登录', exact: true}).click();
        await page.getByLabel('消息', {exact:true}).waitFor();
        if (NOTICE_ID === 'delivery') {
            await page.getByRole('button',{name:'会话列表',exact:true}).click();
            await page.getByRole('button',{name:'设置',exact:true}).first().click();
            await page.getByRole('combobox',{name:'设置栏目'}).selectOption('connections');
            await page.getByText('默认收件邮箱',{exact:true}).click();
            await page.getByLabel('收件邮箱',{exact:true}).fill('owner@example.invalid');
            await page.getByRole('button',{name:'保存收件偏好'}).click();
            await page.getByText('已保存收件偏好。',{exact:true}).waitFor();
            await page.getByText('默认收件邮箱 · 已设置',{exact:true}).waitFor();
            assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
            console.log('Passed owner delivery preference on narrow screen');
        } else if (NOTICE_ID === 'owner') {
            await page.getByRole('button',{name:'会话列表',exact:true}).click();
            await page.getByRole('button', {name:'设置', exact:true}).first().click();
            await page.getByRole('combobox',{name:'设置栏目'}).selectOption('connections');
            await page.getByText('已验证本人 · friend', {exact:true}).waitFor();
            const select = page.getByLabel('微信会话', {exact:true});
            const name = '本人 @ 助手时直接在本群回复';
            await select.selectOption({label:'群聊 · group-a'});
            const grant = page.getByRole('switch', {name, exact:true});
            assert.equal(await grant.getAttribute('aria-checked'), 'false');
            await grant.click();
            await page.getByRole('switch',{name,checked:true}).waitFor();
            assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
            await page.setViewportSize({width:1280,height:860});
            await select.selectOption({label:'群聊 · group-b'});
            assert.equal(await grant.getAttribute('aria-checked'), 'false');
            console.log('Passed verified owner display and per-group control on narrow and desktop screens');
        } else if (NOTICE_ID === 'settings') {
            await page.setViewportSize({width: 1280, height: 860});
            await page.getByRole('button', {name:'设置', exact:true}).first().click();
            await page.getByRole('button', {name:'应用连接', exact:true}).click();
            const control = name => page.getByRole('switch', {name, exact:true});
            const read = control('读取账号全部聊天记录');
            await read.waitFor();
            assert.equal(await read.getAttribute('aria-checked'), 'false');
            await read.click();
            await page.getByRole('switch', {name:'读取账号全部聊天记录', checked:true}).waitFor();
            assert.equal(await control('按本人指示直接发文字').getAttribute('aria-checked'), 'false');
            await page.setViewportSize({width: 390, height: 844});
            await page.getByLabel('微信会话', {exact:true}).selectOption({label:'群聊 · group-a'});
            assert.equal(await control('让关注事项接收普通群消息').getAttribute('aria-checked'), 'true');
            await read.click();
            await page.getByRole('switch', {name:'读取账号全部聊天记录', checked:false}).waitFor();
            assert.equal(await control('授权此会话读取历史').getAttribute('aria-checked'), 'true');
            assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
            console.log('Passed desktop and narrow-screen channel settings and independent history grants');
        } else {
            const card = page.locator('[data-notice="' + NOTICE_ID + '"]');
            await card.getByText('four PM update', {exact:true}).waitFor();
            assert((await card.innerText()).includes('group-a'));
            await card.getByRole('button', {name:'授权本次发送'}).click();
            await card.getByText('Which meeting?', {exact:true}).waitFor();
            const submit = card.getByRole('button', {name:'授权本次发送'});
            assert(await submit.isDisabled());
            await card.getByLabel('本次通知的公开答复').fill('design review');
            await submit.click();
            await card.getByText('平台已接受，未核实对方实收', {exact:true}).waitFor();
            assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
            console.log('Passed mobile notice review, private answer and receipt');
        }
    } finally { await browser.close(); }
} finally { await server.close(); }
