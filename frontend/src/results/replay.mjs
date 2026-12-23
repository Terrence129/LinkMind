import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {join} from 'node:path';

const fixtures = process.env.LINKMIND_RESULT_FIXTURES ||
    fileURLToPath(new URL('../../../backend/src/test/resources/com/linkmind/conversation/result', import.meta.url));
const load = file => JSON.parse(readFileSync(join(fixtures, file)));
const fixture = load('projection.json');
const model = {provider: 'fixture', model: 'preview'};
const conversation = {entry: 'CHAT', id: '30000000-0000-4000-a000-000000000002', title: '合成样本 · 组合比较'};
const main = {entry: 'MAIN', id: '30000000-0000-4000-a000-000000000001', title: '历史'};
const marker = 'NEVER_SEND_TO_MEDIA_7429';
const ref = '10000000-0000-4000-a000-000000000008';
const endpoint = '/api/conversations/' + conversation.id;
const root = '/api/turns/' + fixture.link.turnId + '/results/' + fixture.link.resultId;
const artifacts = process.env.LINKMIND_REPLAY_ARTIFACTS;
const button = (page, name) => page.getByRole('button', {name, exact: true});
const screenshot = (page, name) => artifacts && page.screenshot({path: join(artifacts, name + '.png')});

function snapshot(p) {
    const {link} = p;
    const messages = [
        {role: 'user', text: '对比基准和假设，隐藏金额。', id: 'question', revision: '1'},
        {role: 'assistant', text: '已按同一基准核对可用数据。', id: link.messageId, revision: link.messageRevision},
    ];
    return {conversation, turns: [{...model, id: link.turnId, conversationId: conversation.id, state: 'COMPLETED', cursor: 1}],
        messages: messages.map((message, sequence) => ({...message, turnId: link.turnId, sequence, modelStep: 1, clientMessageId: null})),
        results: [link], capabilities: {send: true, fork: true, work: false, notices: false, organize: true, delegate: false, running: true}};
}

function fresh(p) {
    return {...p.link, expiresAt: new Date(Date.now() + 100000).toISOString(), validUntil: new Date(Date.now() + 15000).toISOString()};
}

function version(rev = 2) {
    const p = structuredClone(fixture);
    p.link = {...fresh(p), rev, boundRev: rev, headRev: rev};
    p.plan.rev = rev;
    if (rev !== 2) {
        p.summaryMarkdown = rev === 1 ? '金额已隐藏。人民币资产 52.63%，港股 47.37%。'
            : rev === 3 ? '已结束模拟，恢复 10:00 基准。' : '港股占比 48.14%，组合较原基准约 +1.48%。';
        p.link.status = rev === 3 ? 'ended' : 'base';
        p.controls = p.controls.filter(c => c.id !== 'end');
        p.controls[0].value = '0.00';
        p.plan.nodes = p.plan.nodes.filter(n => n.kind !== 'action');
        p.plan.nodes[0].children = p.plan.nodes.slice(1).map(n => n.id);
        p.datasets.weights.columns.splice(2, 1);
        p.datasets.weights.columns[1].label = '占比';
        p.datasets.weights.rows.forEach(r => delete r.cells.scenarioWeight);
        p.plan.nodes.find(n => n.kind === 'compare').columns = ['baseWeight'];
        if (rev === 4) {
            p.asOf = '2026-06-10T02:05:00Z';
            p.freshness = '合成快照 · 延迟 15 分钟';
            p.datasets.weights.rows[0].cells.baseWeight = '0.4814';
            p.datasets.weights.rows[1].cells.baseWeight = '0.5186';
        }
    }
    return p;
}

function chart(mark = 'line') {
    const p = version();
    p.hidden = false;
    p.summaryMarkdown = '**回款与利润分化**，第五年现金流回升。第三年现金流未披露。';
    p.freshness = '合成数据 · 合并口径';
    p.sourceLabels = ['合成年报 · 第 9 页', '第五年情景假设'];
    p.datasets = {annual: {columns: [
        {id: 'year', label: '年度', kind: 'text', format: 'text'},
        {id: 'measure', label: '项目', kind: 'text', format: 'text'},
        {id: 'amount', label: '年度比较', unit: '百万元', kind: 'decimal', format: 'decimal', basis: 'fiscal'},
        {id: 'phase', label: '性质', kind: 'text', format: 'text'},
    ], rows: ['经营现金流', '净利润'].flatMap((measure, i) => (i ? ['45','68','72','95','103'] : ['48','-12',null,'43','76'])
        .map((amount, j) => ({id: 'row' + i + j, cells: {measure, year: String(2021 + j), amount, phase: j === 4 ? '假设' : '实际'},
            ...(amount === null ? {missing: {amount: '未披露'}} : {evidence: {amount: 'basis'}})})))}};
    p.controls[0] = {id: 'period', label: '时间范围', kind: 'dateWindow', choices: ['最近五年', '最近三年'], enabled: true, value: '最近五年'};
    p.plan.nodes[2] = {id: 'allocation', kind: 'chart', mark, dataset: 'annual', x: 'year', y: 'amount', group: 'measure', boundary: 'phase'};
    p.plan.nodes[3] = {id: 'move', kind: 'dateWindow', param: 'period', onInput: 'preview', onCommit: 'apply'};
    p.plan.nodes[0].children = ['summary','move','allocation','end','source'];
    if (mark === 'band') {
        p.datasets.annual.columns.push({...p.datasets.annual.columns[2], id: 'upper', label: '上界'});
        p.datasets.annual.rows.forEach(row => {row.cells.upper = '120';});
        p.plan.nodes[2].y2 = 'upper';
    }
    return p;
}

// Deterministic response samples exercise the real bundle. This does not replace service-side authorization tests.
async function open(browser, width, options = {}) {
    const page = await browser.newPage({viewport: {width, height: width < 500 ? 844 : 900},
        reducedMotion: 'reduce', hasTouch: width < 500, colorScheme: options.dark ? 'dark' : 'light'});
    page.setDefaultTimeout(7000);
    const errors = [], calls = [], external = [], statuses = [], assetNames = [];
    const state = {p: version(), options, calls, errors, statuses, external, assetNames, privacy: false, inFlight: 0, peak: 0};
    page.on('pageerror', error => {errors.push(error.message); console.error(error.message);});
    await page.addInitScript(() => {
        Object.defineProperty(navigator, 'clipboard', {value: {writeText: async text => {window.copied = text;}}});
        window.print = () => {window.printed = document.querySelector('.result-print')?.textContent;};
    });
    await page.route('**/*', async route => {
        const req = route.request();
        const {origin, pathname: path} = new URL(req.url());
        if (origin !== 'https://linkmind.test') {external.push(origin); return route.abort();}
        if (path === '/' || path.startsWith('/assets/')) {
            assetNames.push(path);
            if (state.failChart && path.includes('/Chart-')) return route.abort();
            return route.fulfill({path: fileURLToPath(new URL('../../dist' + (path === '/' ? '/index.html' : path), import.meta.url))});
        }
        if (!path.startsWith('/api/')) return route.abort();
        const body = req.postData() ? JSON.parse(req.postData()) : undefined;
        const send = (json, status = 200) => route.fulfill({json, status});
        const p = state.p;
        calls.push({path, body, method: req.method(), owner: req.headers()['x-linkmind-owner']});
        if (path === endpoint + '/messages') return send(state.history ?? snapshot(p));
        if (path === root) {
            if (state.delay) await state.delay.promise;
            if (state.rejectRead) return send({}, state.rejectRead);
            return send({...p, link: fresh(p)});
        }
        if (path === endpoint + '/results/check') return send(state.revoked ? [] : [fresh(p)]);
        if (path === root + '/evidence/basis') return send({id: 'basis', text: '合成年报 · 第 9 页 · 第 2 行'});
        if (path === root + '/preview') {
            state.peak = Math.max(++state.inFlight, state.peak);
            if (state.hold) await state.hold.promise;
            state.inFlight--;
            if (state.rejectPreview) return send({}, 422);
            const label = Object.values(body.inputs)[0];
            const projection = {...p, link: fresh(p), summaryMarkdown: '已按新参数试算 · ' + label};
            if (body.inputs.period === '最近三年') {
                projection.datasets = {annual: {...p.datasets.annual, rows: p.datasets.annual.rows.filter(r => r.cells.year >= '2023')}};
            }
            return send({projection, requestSeq: body.requestSeq});
        }
        if (path === root + '/commands') {
            if (state.denyCommand) return send({}, state.denyCommand);
            if (body.kind === 'end') {
                state.p = version(3);
                state.p.link.boundRev = p.link.boundRev;
            } else if (body.kind === 'apply') {
                const next = structuredClone(p);
                const rev = ++next.link.rev;
                next.link.headRev = next.plan.rev = rev;
                next.summaryMarkdown = '本次假设已更新。';
                next.controls[0].value = Object.values(body.inputs)[0];
                state.p = next;
            } else if (body.kind === 'hide' || body.kind === 'reveal') {
                state.p = version();
                state.p.link.privacyEpoch = p.link.privacyEpoch + 1;
                state.p.hidden = body.kind === 'hide';
                state.p.summaryMarkdown = state.p.hidden ? '已隐藏。' : '临时显示 · 仅合成样本';
            }
            if (state.loseReceipt) return route.abort();
            return send({commandId: body.commandId, state: 'succeeded', rev: state.p.link.rev});
        }
        if (path.startsWith(root + '/commands/')) {
            const commandId = path.split('/').at(-1);
            statuses.push(commandId);
            return send({commandId, state: 'succeeded', rev: p.link.rev});
        }
        if (path === root + '/projections') {
            if (body.purpose === 'sharePreview') return send({}, 404);
            return send({copyText: '本次获准文本 · ' + p.summaryMarkdown});
        }
        if (path === '/api/channel/inbox') return send({threads: [{id: ref, title: '合成目标', kind: 'direct'}]});
        if (path.startsWith(endpoint + '/private-inputs')) return send({privateInputRef: ref, kind: 'portfolio', inputRev: 1,
            expiresAt: new Date(Date.now() + 60000).toISOString(), checks: ['核对单位与时点'],
            state: req.method() === 'DELETE' ? 'revoked' : path.endsWith('confirm') ? 'confirmed' : 'pending'});
        const json = {'/api/session': {owner: 'preview'}, '/api/health': {status: 'up'}, '/api/models': [model],
            '/api/conversations/main': main, '/api/conversations': [conversation, main], '/api/activity/attention': {pending: 0},
            '/api/releases': {versions: [], readings: []}, [endpoint + '/access']: snapshot(p).capabilities,
            ['/api/voice/web/' + conversation.id]: {messages: [], choice: {enabled: false, mode: 'TEXT'}},
            [endpoint + '/turns']: {turnId: p.link.turnId}};
        return send(json[path] ?? []);
    });
    const result = page.locator('.message-result');
    const loadPage = async (p = version()) => {
        state.p = p;
        await page.goto('https://linkmind.test/?chat=' + conversation.id);
        await page.locator('article.assistant').waitFor();
    };
    async function layout() {
        assert(await page.locator('.thread-scroll').evaluate(el => el.scrollWidth <= el.clientWidth));
        assert(await result.evaluate(el => el.scrollWidth <= el.clientWidth + 1));
        assert.deepEqual(external, []);
        assert.deepEqual(errors, []);
        assert(!await page.locator('[data-quote-source] .message-result, .message-result [data-quote-offset]').count());
    }
    return {page, result, loadPage, state, layout};
}

async function widths(browser) {
    for (const width of [1440, 390, 320, 760, 761]) {
        const {page, result, loadPage, state, layout} = await open(browser, width, {dark: width === 760 || width === 320});
        try {
            for (const n of [1,2,3,4]) {
                const p = version(n);
                await loadPage(p);
                await result.getByText(p.summaryMarkdown, {exact: true}).waitFor();
                await layout();
                assert.equal(await button(result, '结束模拟').count(), n === 2 ? 1 : 0);
                assert((await result.innerText()).includes(n === 4 ? '48.14%' : '47.37%'));
                if ([1440,390].includes(width) || n === 2) await screenshot(page, 'v' + n + '-' + width);
            }
            assert.equal(state.assetNames.some(a => a.includes('/Chart-')), false);
            await loadPage(chart());
            await result.locator('.result-chart svg').waitFor();
            await layout();
            await screenshot(page, 'plot-' + width);
            const scrubber = result.getByRole('slider');
            await scrubber.focus();
            await page.keyboard.press('Home');
            await page.keyboard.press('ArrowRight');
            assert((await scrubber.getAttribute('aria-valuetext')).includes('-12'));
            await page.keyboard.press('End');
            assert((await scrubber.getAttribute('aria-valuetext')).includes('2025'));
            await page.keyboard.press('Enter');
            await page.getByText('合成年报 · 第 9 页 · 第 2 行', {exact: true}).waitFor();
            await page.keyboard.press('Escape');
            await result.locator('select').selectOption('最近三年');
            await result.getByText(/已按新参数试算/).waitFor();
            assert(!(await result.locator('svg').allTextContents()).join(' ').includes('2021'));
            console.log('PASS four revision projections, plot, keyboard and date window', width);
        } finally {await page.close();}
    }
}

async function controls(browser) {
    const {page, result, loadPage, state, layout} = await open(browser, 390);
    const spin = result.getByRole('spinbutton');
    const requests = path => state.calls.filter(c => c.path === root + path);
    try {
        state.delay = Promise.withResolvers();
        await loadPage();
        await result.getByText(/正在核对结果和资料权限/).waitFor();
        assert.equal(await result.locator('table, svg').count(), 0);
        await screenshot(page, 'loading');
        await button(result, '停止').click();
        state.delay.resolve();
        state.delay = undefined;
        await button(result, '重新核对').click();
        await spin.waitFor();
        await spin.fill('90');
        assert(await button(result, '应用').isDisabled());
        assert.equal(await spin.getAttribute('aria-invalid'), 'true');
        await spin.press('Escape');
        assert.equal(await spin.inputValue(), '10');
        state.rejectPreview = true;
        await spin.fill('11');
        await result.getByText(/此组合无法计算/).waitFor();
        await screenshot(page, 'invalid-preview');
        state.rejectPreview = false;
        await button(result, '重试预览').click();
        await result.getByText('已按新参数试算 · 0.11', {exact: true}).waitFor();
        await spin.press('Escape');
        state.hold = Promise.withResolvers();
        const first = page.waitForRequest('**/preview');
        await spin.fill('12');
        await first;
        await spin.fill('13');
        await spin.fill('14');
        assert.equal(await button(result, '复制结果').count(), 0);
        state.hold.resolve();
        state.hold = undefined;
        await result.getByText('已按新参数试算 · 0.14', {exact: true}).waitFor();
        assert.equal(state.peak, 1);
        assert(!requests('/preview').some(r => r.body.inputs.hkPriceShock === '0.13'));
        await spin.press('Escape');
        const range = result.getByRole('slider');
        await range.press('ArrowUp');
        assert.equal(await spin.inputValue(), '11');
        assert.equal(requests('/commands').length, 0);
        await spin.press('Escape');
        state.loseReceipt = true;
        await spin.fill('15');
        await spin.press('Enter');
        await result.getByText('本次假设已更新。').waitFor();
        const applied = requests('/commands');
        assert.equal(applied.length, 1);
        assert.equal(applied[0].body.inputs.hkPriceShock, '0.15');
        assert.equal(applied[0].body.expectedRev, 2);
        assert.deepEqual(state.statuses, [applied[0].body.commandId]);
        state.loseReceipt = false;
        await button(result, '刷新').click();
        assert.equal(requests('/commands').length, 1);
        await button(page, '仅查看新快照，保留原模拟').click();
        await result.getByText('刷新检查已完成').waitFor();
        assert.deepEqual(requests('/commands').at(-1).body.inputs, {scenarioPolicy:'keep'});
        await button(result, '结束模拟').click();
        await result.getByText(/已结束模拟，恢复/).waitFor();
        assert(!await button(result, '结束模拟').count());
        assert.equal(requests('/commands').at(-1).body.kind, 'end');
        await layout();
        console.log('PASS loading, cancel, invalid, coalesced preview, keyboard, lost receipt, refresh choice and end');
    } finally {state.delay?.resolve(); state.hold?.resolve(); await page.close();}
}

async function outputs(browser) {
    const {page, result, loadPage, state} = await open(browser, 1440);
    const menu = async name => {
        await button(result, '结果操作').click();
        await result.getByRole('menuitem', {name}).click();
    };
    try {
        await loadPage();
        await button(result, '复制结果').click();
        await result.getByText('已复制').waitFor();
        const expected = '本次获准文本 · ' + fixture.summaryMarkdown;
        assert.equal(await page.evaluate(() => window.copied), expected);
        await menu('打印结果');
        await page.waitForFunction(() => !!window.printed);
        assert.equal(await page.evaluate(() => window.printed), expected);
        assert.equal(await page.locator('.result-print').count(), 0);
        const download = page.waitForEvent('download');
        await menu('导出 Markdown');
        const file = await download;
        assert.equal(file.suggestedFilename(), 'LinkMind.md');
        assert.equal(readFileSync(await file.path(), 'utf8'), expected);
        await menu('分享预览');
        const dialog = page.getByRole('dialog');
        await dialog.locator('select').selectOption(ref);
        await button(dialog, '生成预览').click();
        await dialog.getByText(/无法为该收件人/).waitFor();
        await screenshot(page, 'share-denied');
        await page.keyboard.press('Escape');
        assert.deepEqual(state.calls.filter(r => r.path.endsWith('/projections')).map(r => r.body.purpose),
            ['copy', 'print', 'export', 'sharePreview']);
        assert(!state.calls.some(c => c.method === 'POST' && !c.path.endsWith('/projections') && !c.path.endsWith('/check')));
        await button(result, '临时显示').click();
        await result.getByText('临时显示 · 仅合成样本').waitFor();
        state.denyCommand = 422;
        await button(result, '隐藏金额').click();
        await button(result, '重新隐藏').waitFor();
        assert(!(await result.innerText()).includes('仅合成样本'));
        state.denyCommand = null;
        await button(result, '重新隐藏').click();
        await result.getByText('已隐藏。', {exact:true}).waitFor();
        await page.evaluate(() => window.dispatchEvent(new Event('offline')));
        await result.getByText('恢复连接后重新核对结果。').waitFor();
        assert.equal(await result.locator('table').count(), 0);
        await page.evaluate(() => window.dispatchEvent(new Event('online')));
        await result.locator('table').waitFor();
        await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
        await result.getByText('恢复连接后重新核对结果。').waitFor();
        state.rejectRead = 410;
        await page.evaluate(() => window.dispatchEvent(new Event('pageshow')));
        await result.getByText(/资料已到期/).waitFor();
        assert.equal(await result.locator('table').count(), 0);
        assert.deepEqual(state.errors, []);
        console.log('PASS re-authorized outputs, denied preview, hide failure and recovery, offline and bfcache events');
    } finally {await page.close();}
}

async function privateInput(browser) {
    const {page, result, loadPage, state} = await open(browser, 390);
    try {
        await loadPage();
        const body = {asOf: '2026-06-10T10:00:00+08:00', baseCurrency: 'CNY', positions:
            [{positionId: ref, kind: 'cash', currency: 'CNY', cash: '15.00'}]};
        async function upload() {
            await button(page, '添加附件').click();
            await button(page, '仅在本机处理').click();
            const dialog = page.getByRole('dialog');
            await dialog.locator('input[type=file]').setInputFiles({name:marker+'.json', mimeType:'application/json',
                buffer: Buffer.from(JSON.stringify(body))});
            await button(dialog, '在本机校验').click();
            await dialog.getByText('核对单位与时点').waitFor();
            assert.equal(await page.getByText(marker).count(), 0);
        }
        await upload();
        await screenshot(page, 'private-checks');
        await button(page, '取消').click();
        await page.getByRole('dialog').waitFor({state: 'detached'});
        assert(state.calls.some(c => c.path.endsWith('/private-inputs/' + ref) && c.method === 'DELETE'));
        await upload();
        await button(page, '确认并带入').click();
        await page.getByText(/本机 · 组合快照/).waitFor();
        await button(result, '47.37%').click();
        await button(page, '在对话中引用此项').click();
        await page.locator('#message').fill('核对这里的变化');
        const sent = page.waitForRequest('**/api/conversations/*/turns');
        await button(page, '发送').click();
        const submission = (await sent).postDataJSON();
        assert.deepEqual(submission.privateInputRefs, [ref]);
        assert.deepEqual(submission.resultSelection, {resultId: fixture.link.resultId, rev: 2,
            cellId: {dataset:'weights', row:'row1', column:'baseWeight'}});
        assert(!submission.attachments && !submission.requiredToolResult);
        assert(!state.calls.some(c => c.path.endsWith('/media') && c.method === 'POST'));
        assert(!JSON.stringify(state.calls).includes(marker));
        const persisted = await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]));
        for (const token of [marker, ref, fixture.link.resultId, '15.00']) assert(!persisted.includes(token));
        assert(state.calls.filter(c => c.path.includes('/private-inputs')).every(c => c.owner === 'preview'));
        assert.deepEqual(state.errors, []);
        console.log('PASS private file routing, cancellation, confirmation and reference-only submission');
    } finally {await page.close();}
}

async function fallback(browser) {
    const {page, result, loadPage, state, layout} = await open(browser, 320, {dark:true});
    try {
        const p = version();
        p.plan = load('invalid-plan.json');
        p.summaryMarkdown = '**安全摘要** [操作](https://invalid.example) ![图片](https://invalid.example/i) <img onerror=alert(0)>';
        await loadPage(p);
        await result.getByText(/当前图示不可用/).waitFor();
        assert(!await result.locator('img, a, script, [onclick], [onerror]').count());
        await button(result, '结束模拟').waitFor();
        await result.locator('table').waitFor();
        await layout();
        state.failChart = true;
        await loadPage(chart());
        await result.getByText(/图形暂不可用/).waitFor();
        await result.locator('summary').getByText('查看数据表').click();
        await result.getByText('未披露', {exact:true}).waitFor();
        await screenshot(page, 'chart-failure');
        await button(result, '结束模拟').waitFor();
        await layout();
        state.failChart = false;
        const bad = version();
        bad.datasets.weights.rows[0].cells.baseWeight = '0.473723';
        await loadPage(bad);
        await result.getByText(/数据格式已变化/).waitFor();
        assert(!await result.locator('table').count());
        state.history = snapshot(p);
        state.history.messages[1].revision = 'b'.repeat(64);
        const reads = state.calls.filter(r => r.path === root).length;
        await loadPage();
        await button(page, '复制回复').waitFor();
        assert.equal(state.calls.filter(r => r.path === root).length, reads);
        assert.equal(await result.count(), 0);
        console.log('PASS malicious plan, inert Markdown, unavailable Plot, excess private precision, message mismatch');
    } finally {await page.close();}
}

export async function replayResults(browser) {
    await controls(browser);
    await outputs(browser);
    await privateInput(browser);
    await fallback(browser);
    await widths(browser);
}
