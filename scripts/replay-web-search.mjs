import {openMain} from './replay-entry.mjs';
// Run via run-conversation-replay.sh --web-live. Only public prompts and isolated owners.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {readFile, mkdir} from 'node:fs/promises';
import {setTimeout as wait} from 'node:timers/promises';
import {selectChatModel} from './replay-workspace-controls.mjs';

const env = process.env;
const origin = env.LINKMIND_REPLAY_WEB;
const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const browser = await chromium.launch(env.LINKMIND_CHROMIUM ? {executablePath: env.LINKMIND_CHROMIUM} : {});
const page = await browser.newPage({hasTouch: true});
const button = name => page.getByRole('button', {name, exact: true});
const control = page.locator('button.web-choice');
const dialog = page.getByRole('dialog', {name: '联网设置'});
const artifacts = env.LINKMIND_REPLAY_ARTIFACTS;
await mkdir(artifacts, {recursive:true});

async function select(label) {
    await control.click();
    await dialog.getByRole('button', {name: new RegExp('^' + label)}).click();
}

async function send(mode, text) {
    const conversation = new URL(page.url()).searchParams.get('chat');
    const endpoint = origin + '/api/conversations/' + conversation + '/turns';
    await page.getByLabel('消息', {exact: true}).fill(text);
    const sending = page.waitForResponse(response => response.url() === endpoint);
    await page.locator('form.composer').getByRole('button', {name: '发送', exact: true}).click();
    const response = await sending;
    assert.equal(response.status(), 202, await response.text());
    const input = response.request().postDataJSON();
    assert.equal(input.webSearch, mode);
    const {turnId} = await response.json();
    const conflict = await page.request.post(endpoint, {headers: {origin}, data: {...input, webSearch: mode === 'OFF' ? 'AUTO' : 'OFF'}});
    assert.equal(conflict.status(), 409);
    const deadline = Date.now() + 135000;
    while (Date.now() < deadline) {
        const view = await (await page.request.get(origin + '/api/turns/' + turnId)).json();
        if (['QUEUED', 'RUNNING'].includes(view.turn.state)) {await wait(500); continue;}
        assert.equal(view.turn.webSearch, mode);
        const calls = view.tools.filter(t => ['web_search', 'web_fetch'].includes(t.tool));
        console.log(input.model, mode, turnId, view.turn.state, view.turn.reason,
            calls.map(t => [t.tool, t.state, t.reason, t.receipt?.sources?.length]));
        assert.equal(view.turn.state, 'COMPLETED');
        const requests = (await readFile(env.LINKMIND_MODEL_TRACE, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
        if (input.model === 'gpt-6.1-terra') {
            assert.equal(input.reasoningEffort, 'high');
            assert.equal(view.turn.reasoningEffort, 'high');
            assert.equal(requests.at(-1).reasoning.effort, 'high');
        }
        const names = requests.at(-1).tools?.map(t => t.name ?? t.function?.name) ?? [];
        for (const name of ['web_search', 'web_fetch']) assert.equal(names.includes(name), mode !== 'OFF');
        assert(!calls.some(t => t.receipt?.content || t.receipt?.sources?.some(s => s.summary)));
        return calls;
    }
    assert.fail('Turn timed out');
}

try {
    await page.goto(origin);
    await page.getByLabel('用户名', {exact: true}).fill('model-check-' + env.LINKMIND_REPLAY_NAMESPACE + '-a');
    await page.getByLabel('密码', {exact: true}).fill(env.LINKMIND_REPLAY_PASSWORD_A);
    await button('登录').click();
    await openMain(page);
    if (env.LINKMIND_MODEL_ID === 'gpt-6.1-terra') {
        await page.locator('.composer-model .model-effort').waitFor();
        assert.equal(await page.locator('.composer-model .model-name').innerText(), 'gpt-6.1-terra');
        assert.equal(await page.locator('.composer-model .model-effort').innerText(), '高');
    }
    assert.equal(await control.innerText(), '自动联网');
    await select('关闭联网');
    await page.reload();
    await page.getByRole('button', {name: '联网设置 · 关闭联网'}).waitFor();
    assert.deepEqual(await send('OFF', '能联网搜索今天的新闻吗？如果未开启，只需告诉我。'), []);
    await page.getByRole('button', {name: /新建对话/}).click();
    await selectChatModel(page, 'DeepSeek', env.LINKMIND_ALT_MODEL_ID);
    assert.equal(await control.innerText(), '自动联网');
    await page.setViewportSize({width: 390, height: 844});
    await control.click();
    await dialog.waitFor();
    await page.screenshot({path: artifacts + '/mobile.png'});
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await dialog.getByRole('button', {name: /^联网搜索/}).click();
    const search = await send('SEARCH', 'DeepSeek 官方 Search API 的 count 默认值是多少？请给出官方出处链接，一句即可。');
    assert(search.some(t => t.tool === 'web_search' && t.receipt?.sources?.length));
    await page.locator('.web-cite').first().waitFor();
    assert.equal(await control.innerText(), '自动联网');
    await page.reload();
    await page.locator('.web-cite').first().waitFor();
    const cite = page.locator('.web-cite').first();
    const preview = page.getByRole('dialog', {name: '来源预览'});
    await cite.tap();
    await preview.waitFor();
    await preview.evaluate(el => Promise.all(el.getAnimations().map(a => a.finished)));
    assert.equal(await preview.locator('a').getAttribute('href'), await cite.getAttribute('href'));
    await page.screenshot({path: artifacts + '/preview-mobile.png'});
    await page.keyboard.press('Escape');
    await page.locator('.web-sources').first().tap();
    const drawer = page.getByRole('dialog', {name: '网页来源'});
    await drawer.getByText(/回答引用/).waitFor();
    assert.equal(await drawer.locator('a').first().getAttribute('href'), await cite.getAttribute('href'));
    await page.screenshot({path: artifacts + '/sources.png'});
    await button('关闭来源').tap();
    await page.setViewportSize({width: 1200, height: 860});
    await cite.hover();
    await preview.waitFor();
    await preview.evaluate(el => Promise.all(el.getAnimations().map(a => a.finished)));
    await page.screenshot({path: artifacts + '/preview-desktop.png'});
    await page.keyboard.press('Escape');
    await selectChatModel(page, 'OpenAI', env.LINKMIND_MODEL_ID);
    const fetches = await send('AUTO', '请阅读 https://api-docs.deepseek.com/zh-cn/guides/search/ 的网页正文，简短告诉我 Fetch 返回什么格式，并附原文链接。');
    assert(fetches.some(t => t.tool === 'web_fetch' && t.state === 'SUCCEEDED'));
    await page.locator('.message.assistant').last().locator('.web-cite').first().waitFor();
    await page.mouse.move(0,0);
    await page.screenshot({path: artifacts + '/desktop.png'});
    await page.emulateMedia({colorScheme:'dark', reducedMotion:'reduce'});
    await page.locator('.web-sources').first().click();
    await drawer.getByText(/回答引用/).waitFor();
    await page.screenshot({path: artifacts + '/dark.png'});
    for (const [width, height] of [[320,640],[768,1024],[1024,768]]) {
        await page.setViewportSize({width, height});
        assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth &&
            document.querySelector('dialog.web-drawer[open]').scrollWidth <= innerWidth));
    }
    await page.keyboard.press('Escape');
    await drawer.waitFor({state: 'hidden'});
    console.log('PASS web OFF / SEARCH / AUTO, public sources, mobile and reload');
} catch (error) {
    await page.screenshot({path: artifacts + '/failure.png'});
    throw error;
} finally {
    await browser.close();
}
