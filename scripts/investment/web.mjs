// A fresh, headless Chrome profile and the real Vite proxy. No response interception or file selection.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {readFileSync} from 'node:fs';
import {checkImportFocus, checkReplyContrast} from '../../frontend/src/results/replay.mjs';

const require = createRequire(new URL('../../frontend/package.json', import.meta.url));
const {chromium} = require('playwright-core');
const {origin, password, questions} = JSON.parse(readFileSync(0, 'utf8'));
assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
const browser = await chromium.launch({channel: 'chrome'});
try {
    const page = await browser.newPage({viewport: {width: 1440, height: 900}, reducedMotion: 'reduce'});
    await page.goto(origin);
    await page.getByLabel('用户名', {exact: true}).fill('replay-a');
    await page.getByLabel('密码', {exact: true}).fill(password);
    await page.getByRole('button', {name: '登录', exact: true}).click();
    await page.locator('#chat-title').waitFor();
    async function send(question) {
        await page.getByRole('textbox', {name: '消息', exact: true}).fill(question);
        await page.getByRole('button', {name: '发送', exact: true}).click();
    }
    await send(questions[0]);
    const result = page.locator('.message-result').filter({hasText: '1000.00 CNY'});
    await result.waitFor();
    await result.getByRole('button', {name: '应用', exact: true}).waitFor();
    const footer = page.getByRole('group', {name: '回复操作'}).first();
    await footer.waitFor();
    for (const width of [1440, 390, 320]) {
        await page.setViewportSize({width, height: 844});
        for (const colorScheme of ['light', 'dark']) {
            await page.emulateMedia({colorScheme});
            await checkReplyContrast(footer);
            await checkImportFocus(page);
            console.log('PASS', width, colorScheme, 'contrast and Escape / cancel / close caret restoration');
        }
    }
    await page.setViewportSize({width: 1440, height: 900});
    await page.reload();
    await result.waitFor();
    assert.equal(await result.count(), 1);
    console.log('PASS browser login, tool-backed DCF, controls and reload');
    await send(questions[1]);
    const research = page.locator('.message-result').filter({hasText: '服务增量现金贡献'});
    const save = research.first().getByRole('button', {name: '保存研究', exact: true});
    await save.click();
    await page.getByRole('dialog', {name: '保存研究'}).getByRole('button', {name: '确认保存'}).click();
    await save.waitFor({state: 'detached'});
    await research.first().getByRole('button', {name: '删除研究', exact: true}).waitFor();
    await send(questions[2]);
    await research.nth(1).waitFor();
    assert.equal(await research.nth(1).getByRole('button', {name: '保存研究', exact: true}).count(), 0);
    console.log('PASS research draft, explicit save and reopening the synthetic record');
} finally {
    await browser.close();
}
