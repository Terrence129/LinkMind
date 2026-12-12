import {modelControl, selectChatModel} from './replay-workspace-controls.mjs';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const web = process.env.LINKMIND_REPLAY_WEB;
const key = process.env.OPENAI_API_KEY;
assert(key && process.env.DEEPSEEK_API_KEY, 'Set the two official API credentials before checking the catalogue');

const upstream = await fetch('https://api.openai.com/v1/models', {
    headers: {Authorization: `Bearer ${key}`}, signal: AbortSignal.timeout(10_000), redirect: 'error',
});
assert.equal(upstream.status, 200);
const eligible = (await upstream.json()).data.map(model => model.id)
    .filter(id => /^gpt-(?:[6-9]|[1-9][0-9]+)(?:[.-].+)?$/u.test(id));
assert(eligible.length > 0, 'The OpenAI account did not return a GPT-6 or later model');

const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {});
try {
    const page = await browser.newPage({viewport: {width: 390, height: 844}});
    const account = await page.request.post(web + '/api/session/register', {
        headers: {origin: web}, data: {username: 'catalog', password: process.env.LINKMIND_REPLAY_PASSWORD_A},
    });
    assert.equal(account.status(), 201);
    await page.goto(web);
    await modelControl(page).waitFor();
    const response = await page.request.get(web + '/api/models');
    assert.equal(response.status(), 200);
    const models = await response.json();
    assert.deepEqual(models.filter(model => model.provider === 'OpenAI').map(model => model.model).sort(),
        [...new Set(eligible)].sort());
    assert.deepEqual(models.filter(model => model.provider === 'DeepSeek').map(model => model.model).sort(),
        ['deepseek-flash', 'deepseek-v4-pro']);
    for (const {provider, model} of models) {
        await selectChatModel(page, provider, model);
        await page.locator('#model-disclosure').waitFor();
    }
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
    console.log(`PASS ${eligible.length} account-visible GPT-6+ models and both DeepSeek models are selectable in Chromium`);
} finally {
    await browser.close();
}
