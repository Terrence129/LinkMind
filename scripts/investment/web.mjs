// A fresh, headless Chrome profile and the real Vite proxy. No response interception or file selection.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {readFileSync} from 'node:fs';
import {checkImportFocus, checkReplyContrast} from '../../frontend/src/results/replay.mjs';
import {checkScroll, checkType} from './layout.mjs';

const require = createRequire(new URL('../../frontend/package.json', import.meta.url));
const {chromium} = require('playwright-core');
const {origin, password, questions} = JSON.parse(readFileSync(0, 'utf8'));
assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
const browser = await chromium.launch({channel: 'chrome'});
try {
    const page = await browser.newPage({viewport: {width: 1440, height: 900}, reducedMotion: 'reduce'});
    page.setDefaultTimeout(10000);
    await page.goto(origin);
    await page.getByLabel('用户名', {exact: true}).fill('replay-a');
    await page.getByLabel('密码', {exact: true}).fill(password);
    await page.getByRole('button', {name: '登录', exact: true}).click();
    await page.locator('#chat-title').waitFor();
    async function send(question) {
        await page.getByRole('textbox', {name: '消息', exact: true}).fill(question);
        await page.getByRole('button', {name: '发送', exact: true}).click();
    }
    async function freshChat(width = 1440) {
        await page.setViewportSize({width: 1440, height: 900});
        await page.getByRole('button', {name: '新建对话', exact: true}).click();
        await page.locator('article.user').first().waitFor({state:'detached'});
        await page.getByRole('textbox', {name: '消息', exact: true}).waitFor();
        if (width !== 1440) await page.setViewportSize({width, height: 740});
    }
    async function inspectCash(card, cell, rates, cash) {
        await card.getByText('查看详细比较', {exact: true}).click();
        const number = card.getByRole('region', {name: '折现率数据表'}).getByRole('button', {name: cell, exact: true});
        await number.click();
        const dialog = page.getByRole('dialog');
        const summary = dialog.getByText('逐年现金流与终值 · CNY', {exact: true});
        await summary.focus();
        await summary.press('Enter');
        const rows = dialog.locator('.result-breakdown dl > div');
        await rows.first().waitFor();
        assert.equal(await rows.count(), cash.length + 5);
        for (const label of rates) assert((await rows.first().innerText()).includes(label));
        for (const [i, flow] of cash.entries()) {
            const row = await rows.nth(i + 1).innerText();
            assert(row.includes((2026 + i) + '-12-31 · 助手假设'));
            assert(row.includes('企业自由现金流 ' + flow + '.00') && row.includes('折现因子') && row.includes('现值'));
        }
        assert((await rows.last().innerText()).includes(cell.replaceAll(',', '')));
        await rows.last().scrollIntoViewIfNeeded();
        assert(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth));
        await page.keyboard.press('Escape');
        await dialog.waitFor({state: 'detached'});
        assert(await number.evaluate(el => el === document.activeElement));
        console.log('PASS selected DCF cell', cell, rates, 'five annual flows, terminal and focus return');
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
    await inspectCash(result, '1,209.50', ['折现率 9.00%', '永续增长率 1.00%'], Array(5).fill(100));
    await freshChat();
    await send(questions[1]);
    const research = page.locator('.message-result').filter({hasText: '服务增量现金贡献'});
    const save = research.first().getByRole('button', {name: '保存研究', exact: true});
    await save.click();
    await page.getByRole('dialog', {name: '保存研究'}).getByRole('button', {name: '确认保存'}).click();
    await save.waitFor({state: 'detached'});
    await research.first().getByRole('button', {name: '删除研究', exact: true}).waitFor();
    await send(questions[2]);
    const reopened = page.locator('.message-result').nth(1);
    await reopened.scrollIntoViewIfNeeded();
    await reopened.filter({hasText: '服务增量现金贡献'}).waitFor();
    assert.equal(await reopened.getByRole('button', {name: '保存研究', exact: true}).count(), 0);
    console.log('PASS research draft, explicit save and reopening the synthetic record');
    await freshChat(320);
    await send(questions[3]);
    const valuation = page.locator('.message-result').filter({hasText: '11.35 CNY/股'});
    await valuation.waitFor();
    await inspectCash(valuation, '1,064,788,814.52', ['折现率 11.00%', '永续增长率 2.00%'],
        [70000000, 80000000, 90000000, 100000000, 110000000]);
    // Observe the browser's own print lifecycle. Do not replace window.print or access a printer.
    const printing = page.evaluate(() => new Promise(resolve => {
        window.addEventListener('beforeprint', () => resolve(document.querySelector('.result-print')?.textContent),
            {once: true});
        setTimeout(() => resolve(''), 8000);
    }));
    await valuation.getByRole('button', {name: '结果操作'}).click();
    await valuation.getByRole('menuitem', {name: '打印结果'}).click();
    assert((await printing)?.includes('11.35 CNY/股'));
    await page.locator('.result-print').waitFor({state: 'detached'});
    console.log('PASS headless Chrome beforeprint received the authorized valuation and removed the temporary text');
    await freshChat();
    await send(questions[4]);
    const annual = page.locator('.message-result').filter({hasText: '600000 CNY'});
    await annual.waitFor();
    await checkScroll(page,annual);
    const slider = annual.getByRole('slider', {name: '年度期末读数'});
    await slider.waitFor();
    await annual.locator('figure svg').waitFor();
    assert.equal(await slider.getAttribute('aria-valuemax'), '5');
    await annual.getByText('查看数据表', {exact: true}).click();
    const table = annual.getByRole('region', {name: '年度期末数据表'});
    assert.equal(await table.locator('tbody tr').count(), 5);
    assert((await table.innerText()).includes('差额不可得'));
    await page.setViewportSize({width: 320, height: 740});
    await annual.getByRole('combobox', {name: /图表期间/}).selectOption('2023-12-31');
    assert.equal(await table.locator('tbody tr').count(), 3);
    await slider.press('Home');
    assert.match(await slider.getAttribute('aria-valuetext'), /2023-12-31.*差额不可得/);
    await slider.press('ArrowRight');
    assert.match(await slider.getAttribute('aria-valuetext'), /2024-12-31.*600,000/);
    await slider.press('Enter');
    const detail = page.getByRole('dialog');
    for (const text of ['2024-12-31', '550,000', '-50,000']) await detail.getByText(text, {exact:true}).waitFor();
    await page.keyboard.press('Escape');
    assert(await slider.evaluate(el => el === document.activeElement));
    await send(questions[5]);
    await page.locator('.message-result').nth(1).scrollIntoViewIfNeeded();
    await page.locator('.message-result').filter({hasText:'630000 CNY'}).locator('figure svg').waitFor();
    console.log('PASS annual gap chart, equivalent table, latest three periods, missing year and correction');
    await freshChat(320);
    await send(questions[6]);
    const replies = page.locator('article.assistant[data-state="COMPLETED"] .message-markdown');
    await replies.filter({hasText:'海底地形'}).waitFor();
    await send(questions[7]);
    const prose = replies.filter({hasText:'潮汐怎样变化'});
    await prose.locator('table').waitFor();
    assert.equal(await prose.locator('h2').innerText(), '潮汐怎样变化');
    assert.equal(await prose.locator('strong').innerText(), '潮差');
    assert.equal(await prose.locator('li').count(), 2);
    assert.equal(await prose.locator('p code').innerText(), 'range_m');
    assert.match(await prose.locator('pre code').innerText(), /high_m - low_m/);
    assert.equal(await prose.locator('tbody tr').count(), 2);
    assert.equal(await page.locator('article.assistant').filter({hasText:'潮汐怎样变化'}).locator('.message-result').count(), 0);
    console.log('PASS ordinary chat and Markdown headings, bold, list, inline and fenced code, table');
    await checkType(page, prose);
} finally {
    await browser.close();
}
