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
        const card = page.locator('[data-notice="' + NOTICE_ID + '"]');
        await card.getByText('four PM update', {exact:true}).waitFor();
        assert((await card.innerText()).includes('group-a'));
        await card.getByRole('button', {name:'授权本次发送'}).click();
        await card.getByText('Which meeting?', {exact:true}).waitFor();
        const submit = card.getByRole('button', {name:'授权本次发送'});
        assert(await submit.isDisabled());
        await card.getByLabel('本次通知的公开答复').fill('design review');
        await submit.click();
        await card.getByText('平台已接受，未核实群成员实收', {exact:true}).waitFor();
        assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
        console.log('Passed mobile notice review, private answer and receipt');
    } finally { await browser.close(); }
} finally { await server.close(); }
