import assert from 'node:assert/strict';
import {readFileSync, writeFileSync} from 'node:fs';
import {cpus, platform, release} from 'node:os';
import {gzipSync} from 'node:zlib';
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

export async function checkReplyContrast(footer) {
    const icons = await footer.getByRole('button').locator('svg').evaluateAll(nodes => nodes.map(icon => {
        let background, opacity = Number(getComputedStyle(icon).strokeOpacity);
        for (let node = icon; node; node = node.parentElement) {
            const style = getComputedStyle(node);
            opacity *= Number(style.opacity);
            if (!background && style.backgroundColor !== 'rgba(0, 0, 0, 0)') background = style.backgroundColor;
        }
        return {label: icon.closest('button').getAttribute('aria-label'), ink: getComputedStyle(icon).stroke, background, opacity};
    }));
    const luminance = color => {
        const [r, g, b, alpha = 1] = color.match(/[\d.]+/g).map(Number);
        assert.equal(alpha, 1, 'Expected an opaque button surface');
        const linear = n => n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4;
        return 0.2126 * linear(r / 255) + 0.7152 * linear(g / 255) + 0.0722 * linear(b / 255);
    };
    assert(icons.length);
    for (const {label, ink, background, opacity} of icons) {
        assert.equal(opacity, 1, label);
        const [dark, light] = [luminance(ink), luminance(background)].sort((a, b) => a - b);
        const ratio = (light + 0.05) / (dark + 0.05);
        assert(ratio >= 3, label + ' 对比度 ' + ratio.toFixed(3) + '∶1');
    }
}

// Shared by the ordinary chat replay and isolated browser runs. Stop before file selection.
export async function checkImportFocus(page) {
    const editor = page.getByRole('textbox', {name: '消息', exact: true});
    const dialog = page.getByRole('dialog', {name: '仅在本机处理'});
    const focused = element => element.evaluate(node => document.activeElement === node);
    const draft = '继续写草稿';
    for (const exit of ['Escape', '取消', '关闭']) {
        await editor.fill(draft);
        await editor.press('ArrowLeft');
        await page.keyboard.press('Tab');
        assert(await focused(button(page, '添加附件')));
        await page.keyboard.press('Enter');
        await page.keyboard.press('Tab');
        assert(await focused(button(page, '仅在本机处理')));
        await page.keyboard.press('Enter');
        await dialog.waitFor();
        assert(await focused(button(dialog, '关闭')));
        if (exit === 'Escape') await page.keyboard.press(exit);
        else await button(dialog, exit).click();
        await dialog.waitFor({state: 'detached'});
        assert(await focused(editor), exit + ' 应让焦点回到消息框');
        assert(await editor.evaluate(node => node.matches(':focus-visible')));
        await page.keyboard.insertText('1');
        assert.equal(await editor.inputValue(), draft.slice(0, -1) + '1' + draft.slice(-1));
    }
    await editor.fill('');
}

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
    if (options.measure) await page.addInitScript(() => {
        // Track only observers on result elements, not unrelated workspace observers.
        const watched = new Set();
        window.resultObservers = () => watched.size;
        for (const name of ['IntersectionObserver', 'ResizeObserver']) {
            window[name] = class extends window[name] {
                observe(element, options) {
                    if (element.closest('.message-result')) watched.add(this);
                    super.observe(element, options);
                }
                disconnect() {
                    watched.delete(this);
                    super.disconnect();
                }
            };
        }
    });
    await page.route('**/*', async route => {
        const req = route.request();
        const {origin, pathname: path, search} = new URL(req.url());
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
        calls.push({path, search, body, method: req.method(), owner: req.headers()['x-linkmind-owner']});
        if (path === endpoint + '/messages') return send(state.history ?? snapshot(p));
        if (path === endpoint + '/turns' && state.dropSubmission) return route.abort();
        if (path === root) {
            if (state.delay) await state.delay.promise;
            if (state.rejectRead) return send({}, state.rejectRead);
            const link = fresh(p);
            if (state.leaseMs) link.validUntil = new Date(Date.now() + state.leaseMs).toISOString();
            return send({...p, link});
        }
        if (path === endpoint + '/results/check') {
            const link = fresh(p);
            if (state.leaseMs) link.validUntil = new Date(Date.now() + state.leaseMs).toISOString();
            return send(state.revoked ? [] : [link]);
        }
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
                state.p.link.privacyEpoch = p.link.privacyEpoch;
                state.p.link.rightsEpoch = p.link.rightsEpoch;
            } else if (body.kind === 'apply') {
                const next = structuredClone(p);
                const rev = ++next.link.rev;
                next.link.headRev = next.plan.rev = rev;
                next.summaryMarkdown = '本次假设已更新。';
                next.controls[0].value = Object.values(body.inputs)[0];
                state.p = next;
            } else if (body.kind === 'hide' || body.kind === 'reveal') {
                state.p = version();
                state.p.link.privacyEpoch = p.link.privacyEpoch + (body.kind === 'hide' ? 1 : 0);
                state.p.link.rightsEpoch = body.kind === 'hide' ? 'rights1' : 'revealed';
                state.p.hidden = body.kind === 'hide';
                state.p.summaryMarkdown = state.p.hidden ? '已隐藏。' : '临时显示 · 仅合成样本';
            }
            if (state.loseReceipt) return route.abort();
            return send({commandId: body.commandId, state: 'succeeded', rev: state.p.link.rev});
        }
        if (path.startsWith(root + '/commands/')) {
            const commandId = path.split('/').at(-1);
            statuses.push({commandId, method: req.method(), body});
            if (state.holdStatus) await state.holdStatus.promise;
            if (state.rejectStatus) return send({}, state.rejectStatus);
            if (state.conflict === req.method()) {
                state.conflict = undefined;
                return send({}, 409);
            }
            if (state.ambiguous && req.method() === 'GET') return send({commandId, state: 'unknown'});
            return send({commandId, state: 'succeeded', rev: p.link.rev});
        }
        if (path === root + '/projections') {
            if (body.purpose === 'sharePreview') {
                if (state.holdOutput) await state.holdOutput.promise;
                return state.approved ? send({copyText: state.approved}) : send({}, 404);
            }
            return send({copyText: '本次获准文本 · ' + p.summaryMarkdown});
        }
        if (path === root + '/recipients') return send(state.recipients ?? [{id:ref, title:'合成目标', kind:'direct'}]);
        if (path.startsWith(endpoint + '/private-inputs')) {
            if (path === endpoint + '/private-inputs') {
                if (req.method() === 'GET') return send(state.sources ?? []);
                state.inputKind = body.kind;
                if (state.failImport) return send({}, 422);
            }
            if (state.failRevoke && req.method() === 'DELETE') return send({}, 409);
            return send({privateInputRef: req.method() === 'DELETE' ? path.split('/').at(-1) : ref,
                kind: state.inputKind, inputRev: 1, expiresAt: new Date(Date.now() + 60000).toISOString(), checks: ['核对单位与时点'],
                state: req.method() === 'DELETE' ? 'revoked' : path.endsWith('confirm') ? 'confirmed' : 'pending'});
        }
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
                const stamp = result.locator('.result-meta time');
                assert.equal(await stamp.getAttribute('datetime'), p.asOf);
                assert(await stamp.evaluate(el => el.textContent === new Date(el.dateTime)
                    .toLocaleString('zh-CN', {dateStyle: 'medium', timeStyle: 'short'})));
                await layout();
                assert.equal(await button(result, '结束模拟').count(), n === 2 ? 1 : 0);
                assert((await result.innerText()).includes(n === 4 ? '48.14%' : '47.37%'));
                if (n === 2) {
                    const tree = await result.ariaSnapshot();
                    assert(tree.includes('slider "港股价格变化滑杆": "10"'));
                    assert(tree.includes('columnheader "模拟"') && tree.includes('49.75%') && tree.includes('结束模拟'));
                    assert(!tree.includes(fixture.baseRef) && !tree.includes(fixture.link.resultId));
                    if (artifacts) writeFileSync(join(artifacts, 'v2-' + width + '.aria.txt'), tree);
                    assert(await result.evaluate(el => !el.dispatchEvent(new Event('copy', {cancelable:true, bubbles:true}))));
                }
                if (width === 320) await result.locator('.result-summary').evaluate(el => el.scrollIntoView({block: 'start'}));
                if ([1440,390].includes(width) || n === 2) await screenshot(page, 'v' + n + '-' + width);
            }
            assert.equal(state.assetNames.some(a => a.includes('/Chart-')), false);
            await loadPage(chart());
            await result.locator('.result-chart svg').waitFor();
            await layout();
            await result.locator('.result-summary').evaluate(el => el.scrollIntoView({block: 'start'}));
            await screenshot(page, 'plot-' + width);
            if (width === 760) {
                await page.evaluate(() => {document.documentElement.style.zoom = '200%';});
                await layout();
                await screenshot(page, 'zoom-' + width);
                await page.evaluate(() => {document.documentElement.style.zoom = '';});
            }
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
            await page.getByRole('dialog').waitFor({state: 'detached'});
            assert(await scrubber.evaluate(el => document.activeElement === el));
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
        await spin.press('Enter');
        assert(!requests('/commands').length);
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
        assert.equal(await range.getAttribute('aria-valuetext'), '10%');
        await range.press('ArrowUp');
        assert.equal(await range.inputValue(), '11');
        assert.equal(await spin.inputValue(), '11');
        assert.equal(requests('/commands').length, 0);
        await spin.press('Escape');
        state.loseReceipt = true;
        await spin.fill('15');
        await spin.press('Enter');
        await result.getByText('本次假设已更新。').waitFor();
        await page.getByText('引用第 3 版结果').waitFor();
        const applied = requests('/commands');
        assert.equal(applied.length, 1);
        assert.equal(applied[0].body.inputs.hkPriceShock, '0.15');
        assert.equal(applied[0].body.expectedRev, 2);
        assert.deepEqual(state.statuses, [{method: 'GET', commandId: applied[0].body.commandId, body: undefined}]);
        state.ambiguous = true;
        await button(result, '刷新').click();
        assert.equal(requests('/commands').length, 1);
        await button(page, '仅查看新快照，保留原模拟').click();
        await result.getByText('刷新检查已完成').waitFor();
        const refresh = requests('/commands').at(-1).body;
        assert.deepEqual(refresh.inputs, {scenarioPolicy:'keep'});
        assert.deepEqual(state.statuses.slice(-2), [
            {commandId: refresh.commandId, method:'GET', body:undefined},
            {commandId: refresh.commandId, method:'POST', body:{}},
        ]);
        assert.equal(requests('/commands').length, 2);
        state.loseReceipt = false;
        await button(result, '结束模拟').click();
        await result.getByText(/已结束模拟，恢复/).waitFor();
        assert(!await button(result, '结束模拟').count());
        assert.equal(requests('/commands').at(-1).body.kind, 'end');
        await layout();
        console.log('PASS loading, cancel, invalid, coalesced preview, keyboard, lost receipt, refresh choice and end');
    } finally {state.delay?.resolve(); state.hold?.resolve(); await page.close();}
}

async function refreshRecovery(browser) {
    const {page, result, loadPage, state, layout} = await open(browser, 390);
    const commands = () => state.calls.filter(c => c.path === root + '/commands').map(c => c.body);
    const refresh = async () => {
        await button(result, '刷新').click();
        await button(page, '仅查看新快照，保留原模拟').click();
    };
    const check = button(result, '核对回执');
    try {
        await loadPage();
        state.denyCommand = 409;
        await refresh();
        await result.locator('.result-status').filter({hasText: '版本已变化，请核对最新结果。'}).waitFor();
        assert.equal(await check.count(), 0);
        assert.deepEqual(state.statuses, []);
        state.denyCommand = undefined;
        await button(result, '重新核对').click();
        await button(result, '临时显示').click();
        await result.getByText('临时显示 · 仅合成样本').waitFor();

        // A lost dispatch response followed by a conflict in either status path keeps the same key.
        state.loseReceipt = true;
        state.conflict = 'GET';
        await refresh();
        await check.waitFor();
        const id = commands().at(-1).commandId;
        assert.equal(await button(result, '刷新').count(), 0);
        state.loseReceipt = false;
        state.ambiguous = true;
        state.conflict = 'POST';
        const conflict = page.waitForResponse(r => r.url().endsWith('/commands/' + id) && r.status() === 409);
        await check.click();
        await conflict;
        await check.waitFor();
        assert.deepEqual(state.statuses.map(s => s.method), ['GET', 'GET', 'POST']);

        // Failure must leave the display sealed; a successful hide resumes only the suspended status check.
        state.denyCommand = 422;
        await button(result, '隐藏金额').click();
        await button(result, '重新隐藏').waitFor();
        assert(!(await result.innerText()).includes('仅合成样本'));
        state.denyCommand = undefined;
        await button(result, '重新隐藏').click();
        await result.getByText('已隐藏。', {exact:true}).waitFor();
        assert.equal(await button(result, '刷新').count(), 0);
        await check.click();
        await result.getByText('刷新检查已完成').waitFor();
        assert.deepEqual(state.statuses.map(s => s.method), ['GET', 'GET', 'POST', 'GET', 'POST']);
        assert(state.statuses.every(s => s.commandId === id && (s.method === 'GET' || !Object.keys(s.body).length)));
        assert.deepEqual(commands().map(c => c.kind), ['refresh', 'reveal', 'refresh', 'hide', 'hide']);

        // A late status response must not undo hiding or dispatch the refresh again.
        state.ambiguous = false;
        state.loseReceipt = true;
        state.holdStatus = Promise.withResolvers();
        const waiting = page.waitForRequest('**/commands/*');
        await refresh();
        await waiting;
        const slow = commands().at(-1).commandId;
        state.loseReceipt = false;
        await button(result, '在所有设备隐藏金额').click();
        await result.getByText('已隐藏。', {exact:true}).waitFor();
        state.holdStatus.resolve();
        state.holdStatus = undefined;
        await result.getByText('刷新检查已完成').waitFor();
        assert.deepEqual(state.statuses.slice(5).map(s => s.commandId), [slow, slow]);
        assert.deepEqual(commands().slice(5).map(c => c.kind), ['refresh', 'hide']);
        await layout();

        // Replace the reader while the original check is pending. Revocation must clear the new reader too,
        // even if the independently fetched history still contains a stale binding.
        await button(result, '临时显示').click();
        await result.getByText('临时显示 · 仅合成样本').waitFor();
        state.loseReceipt = true;
        state.conflict = 'GET';
        await refresh();
        await check.waitFor();
        await result.getByText('原操作尚未确认，请核对回执。', {exact:true}).waitFor();
        state.holdStatus = Promise.withResolvers();
        const held = page.waitForRequest('**/commands/*');
        await check.click();
        await held;
        const detail = page.waitForResponse(r => new URL(r.url()).pathname === root);
        await page.evaluate(() => window.dispatchEvent(new Event('focus')));
        await detail;
        await result.getByText('临时显示 · 仅合成样本').waitFor();
        state.rejectStatus = 404;
        state.holdStatus.resolve();
        await result.locator('.result-status').filter({hasText:'此结果暂不可见'}).waitFor();
        assert(!(await result.innerText()).includes('仅合成样本'));
        assert.equal(await result.locator('table').count(), 0);
        assert.equal(await button(result, '刷新').count(), 0);
        assert.deepEqual(commands().slice(7).map(c => c.kind), ['reveal', 'refresh']);
        assert.deepEqual(state.errors, []);
        console.log('PASS dispatch conflict, lost refresh, priority hide and late access denial without redispatch');
    } finally {state.holdStatus?.resolve(); await page.close();}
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
        await dialog.locator('select').selectOption({label:'合成目标 · 私聊'});
        await button(dialog, '生成预览').click();
        await dialog.getByText(/无法为该收件人/).waitFor();
        assert(!state.calls.some(c => c.path === '/api/channel/inbox'));
        assert(!await dialog.getByRole('combobox').count());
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

async function recipients(browser) {
    const directory = root + '/recipients';
    const projections = root + '/projections';
    const direct = {id:ref, kind:'direct', title:'合成目标'};
    const group = {id:'20000000-0000-4000-a000-000000000036', kind:'group', title:'合成研究组'};
    const text = '仅该受众获准查看的摘要。\n时点和结论可见，明细已隐藏。';
    for (const width of [390,1440]) {
        const {page, result, state, loadPage, layout} = await open(browser,width);
        const reads = () => state.calls.filter(c => c.path === directory);
        const writes = () => state.calls.filter(c => c.path === projections);
        const dialog = page.getByRole('dialog', {name:'分享预览'});
        const list = dialog.getByRole('combobox', {name:/收件人/});
        const generate = button(dialog,'生成预览');
        async function show(rows) {
            state.recipients = rows;
            await button(result,'结果操作').click();
            await result.getByRole('menuitem',{name:'分享预览'}).click();
            await dialog.waitFor();
        }
        try {
            await loadPage();
            await result.locator('table').waitFor();
            assert(!reads().length);
            await show([]);
            await dialog.getByText('没有可用的收件人。').waitFor();
            assert(!await generate.count());
            await page.keyboard.press('Escape');
            for (const invalid of [[direct,{...group, kind:'channel'}],[direct,direct],[{...direct,thread:marker}]]) {
                await show(invalid);
                await dialog.getByText(/暂时无法核对获准的收件人/).waitFor();
                assert(!await list.count());
                assert(!(await dialog.innerText()).includes(direct.title));
                await page.keyboard.press('Escape');
            }
            await show([direct,group]);
            await list.waitFor();
            assert.equal(await list.inputValue(),'');
            assert(await generate.isDisabled());
            assert(!writes().length);
            assert.deepEqual(await list.locator('option').allTextContents(),['请选择','合成目标 · 私聊','合成研究组 · 群聊']);
            state.approved = text;
            await list.selectOption({label:'合成研究组 · 群聊'});
            await list.press('Tab');
            assert(await generate.evaluate(el => document.activeElement === el));
            await generate.press('Enter');
            await dialog.getByText(/仅该受众获准查看的摘要/).waitFor();
            const first = writes()[0];
            assert.equal(first.method,'POST');
            assert.equal(first.owner,'preview');
            assert.deepEqual(first.body,{purpose:'sharePreview',format:'text',revision:2,
                privacyEpoch:fixture.link.privacyEpoch,destinationRef:group.id});
            assert(!await dialog.getByRole('link').count());
            const tree = await dialog.ariaSnapshot();
            if (artifacts) writeFileSync(join(artifacts,'share-authorized-'+width+'.aria.txt'),tree);
            const dom = await dialog.evaluate(el => el.outerHTML);
            for (const token of [marker,ref,group.id,fixture.summaryMarkdown]) assert(!(tree+dom).includes(token));
            assert(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth));
            await screenshot(page,'share-authorized-'+width);
            await list.selectOption({label:'合成目标 · 私聊'});
            assert(!(await dialog.innerText()).includes(text));
            state.approved = undefined;
            await generate.click();
            await dialog.getByText(/无法为该收件人/).waitFor();
            assert(!await list.count());
            assert.equal(writes()[1].body.destinationRef,direct.id);
            await screenshot(page,'share-denied-'+width);
            await page.keyboard.press('Escape');
            await show([direct]);
            assert.equal(await list.inputValue(),'');
            assert(!await dialog.getByText(/合成研究组/).count());
            state.approved = text;
            state.holdOutput = Promise.withResolvers();
            await list.selectOption({label:'合成目标 · 私聊'});
            const pending = page.waitForRequest('**/projections');
            await generate.click();
            await pending;
            await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
            await dialog.waitFor({state:'detached'});
            state.holdOutput.resolve();
            await page.evaluate(() => window.dispatchEvent(new Event('pageshow')));
            await result.locator('table').waitFor();
            assert(!await dialog.count());
            await loadPage(version(4));
            await result.getByText(/港股占比 48.14%/).waitFor();
            await show([group]);
            await list.waitFor();
            assert(!await dialog.getByText(/仅该受众获准查看的摘要/).count());
            assert.deepEqual(reads().map(c => c.search), [...Array(6).fill('?revision=2'),'?revision=4']);
            assert.equal(writes().length,3);
            if (width === 1440) {
                await list.selectOption({label:'合成研究组 · 群聊'});
                await generate.click();
                await dialog.getByText(/仅该受众获准查看的摘要/).waitFor();
                await dialog.getByText('请重新核对收件人权限。').waitFor({timeout:19000});
                assert(!await list.count() && !await dialog.getByText(/仅该受众获准查看的摘要/).count());
                state.recipients = [];
                await button(dialog,'重新核对收件人').click();
                await dialog.getByText('没有可用的收件人。').waitFor();
                assert.equal(reads().at(-1).search,'?revision=4');
                assert.equal(writes().length,4);
            }
            await page.keyboard.press('Escape');
            assert(reads().every(c => c.method === 'GET' && c.owner === 'preview' && !c.body));
            assert(!state.calls.some(c => c.path.startsWith('/api/channel/') ||
                c.method !== 'GET' && c.path !== projections && !c.path.endsWith('/check')));
            const retained = await page.evaluate(() => document.body.innerHTML + JSON.stringify([localStorage,sessionStorage]));
            for (const token of [ref,group.id,text,direct.title,group.title]) assert(!retained.includes(token));
            await layout();
        } finally {
            state.holdOutput?.resolve();
            await page.close();
        }
    }
    console.log('PASS authorized recipient reads, keyboard preview, denial, late output, revision change, no inbox or sends');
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
        assert(state.calls.some(c => c.path.endsWith('/private-inputs/' + ref) && c.method === 'GET'));
        assert(await button(page, '发送').isDisabled());
        await button(result, '47.37%').click();
        await button(page, '在对话中引用此项').click();
        await page.locator('#message').fill('核对这里的变化');
        state.dropSubmission = true;
        const sent = page.waitForRequest('**/api/conversations/*/turns');
        await button(page, '发送').click();
        const submission = (await sent).postDataJSON();
        await page.getByText(/还没拿到发送回执/).waitFor();
        state.dropSubmission = false;
        const retry = page.waitForRequest('**/api/conversations/*/turns');
        await button(page, '重试发送').click();
        assert.deepEqual((await retry).postDataJSON(), submission);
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

async function filings(browser) {
    const path = endpoint + '/private-inputs';
    const source = await browser.newPage();
    await source.setContent('<p>Operating cash 1234</p><p>' + marker + '</p>');
    const pdf = await source.pdf();
    await source.close();
    const ixbrl = Buffer.from(`<html xmlns:ix="http://www.xbrl.org/2013/inlineXBRL"
        xmlns:xbrli="http://www.xbrl.org/2003/instance" xmlns:iso4217="http://www.xbrl.org/2003/iso4217"
        xmlns:synthetic="urn:fixture"><xbrli:context id="c">
        <xbrli:entity><xbrli:identifier scheme="urn:test">${ref}</xbrli:identifier></xbrli:entity>
        <xbrli:period><xbrli:instant>2026-01-01</xbrli:instant></xbrli:period></xbrli:context>
        <xbrli:unit id="u"><xbrli:measure>iso4217:USD</xbrli:measure></xbrli:unit>
        <ix:nonFraction contextRef="c" unitRef="u" name="synthetic:Balance">1234</ix:nonFraction>
        <p>${marker}</p></html>`);
    for (const [ext, buffer, width] of [['pdf', pdf, 390], ['ixbrl', ixbrl, 1440]]) {
        const {page, state, loadPage} = await open(browser, width);
        const dialog = page.getByRole('dialog');
        const save = dialog.getByRole('checkbox', {name:/许可期内保存/});
        const allow = dialog.getByRole('checkbox', {name:/本人导出获准的候选/});
        const uploads = () => state.calls.filter(c => c.method === 'POST' && c.path === path);
        const encoded = buffer.toString('base64');
        try {
            await loadPage();
            await button(page,'添加附件').click();
            await button(page,'仅在本机处理').click();
            await dialog.getByRole('combobox').selectOption('filing');
            await dialog.locator('input[type=file]').setInputFiles({name:marker+'.'+ext, mimeType:'application/octet-stream', buffer});
            assert(!await save.isChecked() && !await allow.isChecked());
            assert.equal(await dialog.getByRole('checkbox').count(),2);
            assert.equal(uploads().length,0);
            state.failImport = true;
            for (const [saving, exporting] of [[false,false], [false,true], [true,false], [true,true]]) {
                await save.setChecked(saving);
                await allow.setChecked(exporting);
                await button(dialog,'在本机校验').click();
                await dialog.getByRole('alert').waitFor();
                const request = uploads().at(-1).body;
                assert.equal(request.retention, saving ? 'saved' : 'memory');
                assert.deepEqual(request.purposes, exporting ? ['display','calculate','export'] : ['display','calculate']);
                assert.deepEqual(request.data, {format:ext,contentBase64:encoded});
                assert(!await button(dialog,'确认并带入').count());
            }
            assert.equal(new Set(uploads().map(r => r.body.operationId)).size,4);
            await screenshot(page,'private-'+ext+'-'+width);
            if (artifacts) writeFileSync(join(artifacts,'private-'+ext+'-'+width+'.aria.txt'),await dialog.ariaSnapshot());
            state.failImport = false;
            await button(dialog,'在本机校验').click();
            await dialog.getByText('核对单位与时点').waitFor();
            assert.deepEqual(uploads().at(-1).body,uploads().at(-2).body);
            await button(dialog,'取消').click();
            await dialog.waitFor({state:'detached'});
            assert(!state.calls.some(c => c.method === 'POST' && c.path !== path && !c.path.endsWith('/check')));
            const elsewhere = JSON.stringify(state.calls.filter(c => c.path !== path)) +
                await page.evaluate(() => document.body.innerHTML + JSON.stringify([localStorage, sessionStorage]));
            for (const token of [marker,encoded]) assert(!elsewhere.includes(token));
            assert(!JSON.stringify(state.calls).includes(marker));
            assert.deepEqual(state.errors,[]);
            assert.deepEqual(state.external,[]);
        } finally {await page.close();}
    }
    console.log('PASS PDF and iXBRL independent retention/export choices, permission denial, byte round-trip and no ordinary upload');
}

async function grants(browser) {
    const path = endpoint + '/private-inputs';
    const sample = JSON.stringify({rows:[{metric:'operatingCash', raw:'11.5', unit:'money', currency:'CNY',
        scale:'1000', sign:'reported', decimals:1, period:{start:'2026-01-01', end:'2026-03-31', basis:'ytd',
            fiscalYear:2026, zone:'Asia/Shanghai'}, taxonomy:'local', taxonomyVersion:'1', scope:'consolidated',
        attribution:'all', comparabilityId:'baseline', dimensions:{}, locator:marker}]});
    for (const width of [390, 1440]) {
        const {page, result, state, loadPage} = await open(browser, width);
        const old = {privateInputRef:'20000000-0000-4000-a000-000000000037', kind:'filing', inputRev:1,
            state:'confirmed', confirmedAt:'2026-04-03T00:00:00Z', expiresAt:new Date(Date.now()+300000).toISOString(),
            groupRef:'20000000-0000-4000-a000-000000000039'};
        state.sources = [old];
        const dialog = page.getByRole('dialog');
        const saved = dialog.getByRole('checkbox', {name:/允许在本机保存/});
        const observe = dialog.getByRole('checkbox', {name:/允许本机在保存期内观察/});
        const source = dialog.getByRole('combobox', {name:/与先前的表格关联/});
        const choose = (ext, text) => dialog.locator('input[type=file]').setInputFiles({name:marker+'.'+ext,
            mimeType:'application/octet-stream', buffer:Buffer.from(text)});
        const uploads = () => state.calls.filter(c => c.method === 'POST' && c.path === path);
        async function launch() {
            await button(page, '添加附件').click();
            await button(page, '仅在本机处理').click();
            await dialog.waitFor();
        }
        try {
            await loadPage();
            await launch();
            await dialog.getByRole('combobox').selectOption('filing');
            await choose('json',sample);
            assert(!await observe.isChecked() && await observe.isDisabled() && !await saved.isChecked());
            await saved.check();
            assert(!await observe.isChecked());
            assert(!state.calls.some(c => c.path === path));
            await observe.check();
            await source.selectOption('0');
            if (width === 390) {
                await saved.uncheck();
                assert(!await observe.isChecked() && await observe.isDisabled());
                state.failImport = true;
                await saved.check();
                for (const permitted of [false,true]) {
                    await observe.setChecked(permitted);
                    await button(dialog,'在本机校验').click();
                    await dialog.getByRole('alert').waitFor();
                    const request = uploads().at(-1).body;
                    assert.equal(request.retention,'saved');
                    assert.deepEqual(request.purposes,permitted ? ['display','calculate','observe'] : ['display','calculate']);
                    assert(!('seriesRef' in request.data));
                }
                state.failImport = false;
                await choose('pdf','%PDF-' + marker);
                assert(!await observe.count() && !await source.count());
                assert(!await dialog.getByRole('checkbox',{name:/许可期内保存/}).isChecked());
                await choose('json',sample);
                assert(!await saved.isChecked() && !await observe.isChecked());
                await saved.check();
                await observe.check();
                await source.selectOption('0');
            }
            await screenshot(page,'observe-' + width);
            const tree = await dialog.ariaSnapshot();
            for (const token of [marker, old.groupRef, old.privateInputRef]) assert(!tree.includes(token));
            if (artifacts) writeFileSync(join(artifacts, 'observe-' + width + '.aria.txt'), tree);
            await button(dialog,'在本机校验').click();
            await dialog.getByText(/确认后允许本机观察本表/).waitFor();
            const request = uploads().at(-1).body;
            assert.equal(request.kind,'filing');
            assert.equal(request.retention,'saved');
            assert.deepEqual(request.purposes,['display','calculate','observe']);
            assert.deepEqual(request.data,{format:'json', contentBase64:Buffer.from(sample).toString('base64'),
                seriesRef:old.privateInputRef});
            await button(dialog,'确认并带入').click();
            await page.getByText(/已授权观察/).waitFor();
            await button(page,'撤销授权').click();
            await button(page,'保留').click();
            state.sources = [{...old, privateInputRef:ref}];
            const reads = () => state.calls.filter(c => c.path === path && c.method === 'GET').length;
            const before = reads();
            if (width === 1440) {
                await page.reload();
                await result.locator('table').waitFor();
                assert(!await page.getByText(/已授权观察/).count());
            }
            await launch();
            assert.equal(reads(),before);
            await button(dialog,'管理已授权的观察表格').click();
            await button(dialog,'撤销授权').click();
            assert.equal(reads(),before+1);
            await screenshot(page,'observe-revoke-' + width);
            assert(!state.calls.some(c=>c.method === 'DELETE'));
            state.failRevoke = true;
            await button(dialog,'确认撤销并删除').click();
            await dialog.getByRole('alert').waitFor();
            assert(await button(dialog,'确认撤销并删除').isEnabled());
            if (width === 390) assert(await page.getByText(/已授权观察/).count());
            state.failRevoke = false;
            state.history = {...snapshot(state.p), results:[]};
            await button(dialog,'确认撤销并删除').click();
            await dialog.getByText('当前没有已授权的观察表格。').waitFor();
            await result.waitFor({state:'detached'});
            await page.getByText(/已授权观察/).waitFor({state:'detached'});
            assert.deepEqual(state.calls.filter(c => c.method === 'DELETE').map(c => c.path), [path + '/' + ref, path + '/' + ref]);
            assert(!state.calls.some(c => c.method === 'POST' && !c.path.startsWith(path) && !c.path.endsWith('/check')));
            assert(!JSON.stringify(state.calls).includes(marker));
            const persisted = await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]));
            for (const token of [marker,ref,old.groupRef,old.privateInputRef]) assert(!persisted.includes(token));
            assert.deepEqual(state.errors,[]);
            assert.deepEqual(state.external,[]);
        } finally {await page.close();}
    }
    console.log('PASS H filing contracts, explicit observation, linked series, reload, failed revoke and confirmed withdrawal');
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

async function narrative(browser) {
    const {page, result, state, loadPage, layout} = await open(browser, 320);
    try {
        const p = version(1);
        p.controls = [];
        p.hidden = false;
        p.summaryMarkdown = '合成研究草稿 · 本版增加了反证与下一次复查条件。';
        const columns = ['类别','论点与依据','核验状态','反证与缺口','版本差异'].map((label, i) =>
            ({id: 'col' + i, label, kind:'text', format:'text'}));
        const finding = '应收增长快于收入。若下一期回款没有恢复，需要重新核对客户集中度和账期变化，并对照坏账准备附注。';
        const rows = Array.from({length: 51}, (_, index) => ({id:'r' + index, cells: {
            col0:'待核对 ' + (index + 1), col1: finding, col2:'假设', col3:'缺少账龄表', col4:'补充复查条件',
        }, evidence:{col1:'basis'}}));
        p.datasets = {claims:{columns,rows}};
        p.plan = {...p.plan, root:'claims', nodes:[{id:'claims', kind:'table', dataset:'claims', label:'col0',
            columns:columns.slice(1).map(c => c.id)}]};
        await loadPage(p);
        await result.locator('dl').waitFor();
        assert.equal(await result.locator('dt').count(), 50);
        await result.locator('.result-summary').evaluate(el => el.scrollIntoView({block:'start'}));
        await layout();
        await screenshot(page, 'research-320');
        await button(result, '下一页').click();
        await button(result, '待核对 51').waitFor();
        await button(result, '切换为表格').click();
        assert.equal(await result.locator('tbody tr').count(), 1);
        await layout();
        await button(result, finding).click();
        await page.getByText('合成年报 · 第 9 页 · 第 2 行', {exact: true}).waitFor();
        await page.keyboard.press('Escape');
        assert.deepEqual(state.errors, []);
        console.log('PASS long-form evidence, accessible list/table, pagination and original row identity');
    } finally {await page.close();}
}

async function currentCells(browser) {
    for (const width of [1440, 390]) {
        const {page, result, state, loadPage, layout} = await open(browser, width, {dark: width === 390});
        try {
            const p = load('current-cell.json');
            p.link = fresh(p);
            await loadPage(p);
            const current = result.locator('td[aria-current=true]');
            await current.waitFor();
            assert.equal(await current.count(), 1);
            assert.equal(await current.evaluate(el => getComputedStyle(el).outlineWidth), '2px');
            await button(current, '当前基准格 49.75%').waitFor();
            await layout();
            await screenshot(page, 'current-cell-' + width);
            const grid = version(1);
            grid.hidden = false;
            grid.summaryMarkdown = '合成估值区间 · 其余假设保持不变。';
            grid.freshness = '未核实的情景假设';
            grid.controls = [];
            grid.datasets = {grid: {
                columns: [{id:'rate', kind:'text', format:'text', label:'折现率'},
                    ...['较低','中性','较高'].map((label, i) => ({id:'g' + i, kind:'decimal', format:'decimal',
                        unit:'元', label:'增长率' + label}))],
                rows: [['低','84.21','91.22','99.06'], ['中','71.94','78.08','—'], ['高','65.12','71.26','76.48']]
                    .map(([rate,g0,g1,g2], i) => ({id:'rate' + i, cells:{rate,g0,g1,g2:g2 === '—' ? null : g2},
                        ...(g2 === '—' ? {missing:{g2:'口径不符'}} : {}), evidence:{g1:'basis'}})),
                currentCell:{row:'rate1', column:'g1'},
            }};
            grid.plan = {...grid.plan, root:'table', nodes:[{id:'table', kind:'table', dataset:'grid',
                label:'rate', columns:['g0','g1','g2']}]};
            await loadPage(grid);
            await button(current, '当前基准格 78.08').waitFor();
            await layout();
            const tree = await result.ariaSnapshot();
            assert(tree.includes('当前基准格 78.08') && !tree.includes('rate1'));
            if (artifacts) writeFileSync(join(artifacts, 'grid-' + width + '.aria.txt'), tree);
            await screenshot(page, 'grid-' + width);
            await button(result, '逐项阅读').click();
            await button(result.locator('dd[aria-current=true]'), '当前基准格 78.08').waitFor();
            await layout();
            grid.datasets.grid.rows.reverse();
            grid.datasets.grid.currentCell = {row:'rate0',column:'g0'};
            await loadPage(grid);
            await button(current, '当前基准格 84.21').waitFor();
            if (width === 390) {
                const invalid = load('invalid-current-cell.json');
                invalid.link = fresh(invalid);
                await loadPage(invalid);
                await result.getByText(/数据格式已变化/).waitFor();
                for (const cell of [{row:'rate1',column:'g2'}, {row:'中',column:'g1'},
                    {row:'constructor',column:'g0'}, {row:'rate1',column:'g0',value:'42'}, {row:1,column:0}]) {
                    grid.datasets.grid.currentCell = cell;
                    await loadPage(grid);
                    await result.getByText(/数据格式已变化/).waitFor();
                    assert(!await result.locator('table, [aria-current=true]').count());
                }
            }
            assert.deepEqual(state.errors, []);
        } finally {await page.close();}
    }
    console.log('PASS V current-cell fixtures, reordered sensitivity grid, stable IDs and withdrawn cells');
}

async function changes(browser) {
    const {page, result, state, loadPage, layout} = await open(browser, 390);
    try {
        const p = version();
        p.research = {researchId: ref, expectedHead: 7};
        p.controls.push(...['save', 'deleteResearch'].map(id => ({kind: 'action', id, enabled: true})));
        p.controls[0].step = '0.0001';
        await loadPage(p);
        const spin = result.getByRole('spinbutton');
        await spin.press('ArrowUp');
        assert.equal(await spin.inputValue(), '10.01');
        await result.getByText('每步 1 基点').waitFor();
        await result.getByText('已按新参数试算 · 0.1001').waitFor();
        await result.getByRole('slider').press('ArrowRight');
        assert.equal(await spin.inputValue(), '10.02');
        await result.getByText('已按新参数试算 · 0.1002').waitFor();
        await spin.press('Escape');
        for (const [label, kind] of [['保存', 'save'], ['删除', 'deleteResearch']]) {
            await button(result, label + '研究').click();
            const confirm = button(page, '确认' + label);
            await confirm.waitFor();
            assert(!state.calls.some(c => c.body?.kind === kind));
            await confirm.click();
            await result.getByText('已' + label + '研究').waitFor();
            assert.deepEqual(state.calls.find(c => c.body?.kind === kind).body.inputs,
                {researchId: ref, expectedHead: '7'});
        }
        const revealed = version();
        revealed.hidden = false;
        revealed.link.rightsEpoch = 'temporary';
        revealed.summaryMarkdown = '仅本设备临时可见';
        state.leaseMs = 1800;
        await loadPage(revealed);
        await result.getByText('仅本设备临时可见').waitFor();
        state.p = version();
        await result.getByText(fixture.summaryMarkdown).waitFor();
        const check = state.calls.find(c => c.path.endsWith('/results/check') && c.body[0]?.rightsEpoch === 'temporary');
        assert(check && check.body.length === 1);
        assert(!(await result.innerText()).includes('仅本设备临时可见'));
        await layout();
        state.revoked = true;
        state.history = {...snapshot(state.p), results: []};
        await result.waitFor({state: 'detached'});
        await button(page, '复制回复').waitFor();
        console.log('PASS basis point step, archive confirmations, expired device reveal, revoked empty history');
    } finally {await page.close();}
}

async function marks(browser) {
    const {page, result, state, loadPage, layout} = await open(browser, 761);
    try {
        for (const mark of ['bar','rule','band','dot']) {
            await loadPage(chart(mark));
            await result.locator('.result-chart svg').waitFor();
            await layout();
            await screenshot(page, 'plot-' + mark);
        }
        for (const change of [
            p => p.plan.nodes[0].children.push('body'),
            p => p.plan.nodes[0].children.push('summary'),
            p => p.plan.nodes[2].x = 'constructor',
            p => p.datasets.annual.columns.at(-1).unit = 'USD',
            p => p.plan.version = 9,
            p => p.plan.nodes[2].href = 'https://invalid.example',
        ]) {
            const p = chart('band');
            change(p);
            await loadPage(p);
            await result.getByText(/当前图示不可用/).waitFor();
            assert(!await result.locator('.result-chart').count());
            await result.locator('table').waitFor();
            await button(result, '结束模拟').waitFor();
        }
        assert.deepEqual(state.errors, []);
        assert.deepEqual(state.external, []);
        console.log('PASS additional four chart marks, cycles, shared nodes, prototype, mixed units, unknown version and href');
    } finally {await page.close();}
}

async function contexts(browser) {
    const a = await open(browser, 1440);
    const b = await open(browser, 390);
    try {
        assert.notEqual(a.page.context(), b.page.context());
        a.state.leaseMs = 1800;
        await Promise.all([a.loadPage(), b.loadPage()]);
        await button(a.result, '临时显示').click();
        await a.result.getByText('临时显示 · 仅合成样本').waitFor();
        await b.result.getByText(fixture.summaryMarkdown).waitFor();
        assert(!(await b.result.innerText()).includes('临时显示 · 仅合成样本'));
        a.state.hold = Promise.withResolvers();
        const preview = a.page.waitForRequest('**/preview');
        await a.result.getByRole('spinbutton').fill('13');
        await preview;
        await button(b.result, '在所有设备隐藏金额').click();
        await b.result.getByText('已更新所有设备的隐藏设置').waitFor();
        const hide = b.state.calls.find(c => c.body?.kind === 'hide');
        assert(hide && hide.body.expectedRev === 2 && hide.body.privacyEpoch === fixture.link.privacyEpoch);
        assert.deepEqual(hide.body.inputs, {});
        await b.result.getByText('已隐藏。', {exact:true}).waitFor();
        // This is a wire replay, with two independent browser contexts and no shared account or session.
        a.state.p = structuredClone(b.state.p);
        await a.result.getByText('已隐藏。', {exact:true}).waitFor();
        await screenshot(a.page, 'hide-all-1440');
        await screenshot(b.page, 'hide-all-390');
        a.state.hold.resolve();
        await a.page.waitForFunction(() => document.querySelector('.message-result table'));
        assert(!(await a.result.innerText()).includes('已按新参数试算'));
        assert(!(await a.result.innerText()).includes('仅合成样本'));
        assert(!a.state.calls.some(c => c.body?.kind === 'apply'));
        await button(b.result, '结束模拟').click();
        await b.result.getByText(/已结束模拟，恢复/).waitFor();
        a.state.p = structuredClone(b.state.p);
        await a.result.getByText(/已结束模拟，恢复/).waitFor();
        assert(!await button(a.result,'结束模拟').count());
        assert(!(await a.result.innerText()).includes('仅合成样本'));
        const checks = () => a.state.calls.filter(c => c.path.endsWith('/results/check')).length;
        await a.page.evaluate(() => document.dispatchEvent(new Event('freeze')));
        await a.result.getByText('恢复连接后重新核对结果。').waitFor();
        assert(!await a.result.locator('table').count());
        const before = checks();
        await new Promise(resolve => setTimeout(resolve, 1900));
        assert.equal(checks(), before);
        a.state.rejectRead = 404;
        await a.page.evaluate(() => document.dispatchEvent(new Event('resume')));
        await a.result.getByText(/此结果暂不可见/).waitFor();
        assert(!await a.result.locator('table').count());
        assert.deepEqual([...a.state.errors, ...b.state.errors], []);
        console.log('PASS two synthetic browser contexts, global hide, late preview, end, freeze without checks and denied return');
    } finally {
        a.state.hold?.resolve();
        await Promise.all([a.page.close(), b.page.close()]);
    }
}

async function timing(browser) {
    const {page, result, loadPage, state} = await open(browser, 1440, {measure: true});
    try {
        await loadPage(chart());
        await result.locator('.result-chart svg').waitFor();
        const coldMs = await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => resolve(performance.now()))));
        const asset = state.assetNames.find(a => a.includes('/Chart-'));
        const chartGzipBytes = gzipSync(readFileSync(new URL('../../dist' + asset, import.meta.url))).length;
        assert(await page.evaluate(() => window.resultObservers() >= 2));
        // Make the binding disappear on a live page, then verify cleanup before navigating.
        state.history = {...snapshot(state.p), results: []};
        await page.evaluate(() => {
            const broadcast = new BroadcastChannel('linkmind.results.preview');
            broadcast.postMessage('changed');
            broadcast.close();
        });
        await result.waitFor({state: 'detached'});
        const observersAfterRemoval = await page.evaluate(() => window.resultObservers());
        assert.equal(observersAfterRemoval, 0);
        state.history = undefined;
        await loadPage();
        await result.getByRole('spinbutton').waitFor();
        const before = state.calls.length;
        const samples = await page.evaluate(async () => {
            const root = document.querySelector('.message-result');
            const input = root.querySelector('[role=spinbutton]');
            const range = root.querySelector('input[type=range]');
            const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
            const frame = () => new Promise(r => requestAnimationFrame(r));
            const samples = [];
            for (let i = 11; i <= 40; i++) {
                const index = Number(range.value);
                const start = performance.now();
                set.call(input, String(i));
                input.dispatchEvent(new Event('input', {bubbles:true}));
                await frame();
                if (Number(range.value) !== index + 1) throw Error('slider out of sync');
                const feedbackMs = performance.now() - start;
                while (!root.querySelector('.result-summary')?.textContent.includes('0.' + i)) {
                    if (performance.now() - start > 4000) throw Error('preview stalled');
                    await frame();
                }
                await frame();
                samples.push({feedbackMs, paintMs: performance.now() - start});
            }
            return samples;
        });
        const calls = state.calls.slice(before).filter(r => r.method === 'POST');
        assert(calls.every(c => c.path === root + '/preview' || c.path === endpoint + '/results/check'));
        const requests = calls.filter(c => c.path.endsWith('/preview'));
        assert.equal(requests.length, 30);
        assert.equal(new Set(requests.map(r => r.body.requestSeq)).size, 30);
        assert.equal(state.peak, 1);
        assert.deepEqual(state.external, []);
        const stats = key => {
            const sorted = samples.map(s => s[key]).sort((a,b) => a-b);
            return [0.5,0.95].map(p => +sorted[Math.ceil(p * sorted.length) - 1].toFixed(1));
        };
        const metrics = {device: [platform(), release(), cpus()[0].model].join(' '), browser: browser.version(),
            coldChartRows: 10, coldMs, chartGzipBytes, observersAfterRemoval, warmTableRows: 2,
            previewRequests: requests.length, peak: state.peak, feedbackMs: stats('feedbackMs'), paintMs: stats('paintMs')};
        console.log('PASS synthetic UI timing (p50/p95, no backend)', JSON.stringify(metrics));
        if (artifacts) writeFileSync(join(artifacts, 'synthetic-timing.json'), JSON.stringify({...metrics, samples}, null, 2));
    } finally {await page.close();}
}

export async function replayResults(browser) {
    await controls(browser);
    await refreshRecovery(browser);
    await outputs(browser);
    await recipients(browser);
    await privateInput(browser);
    await filings(browser);
    await grants(browser);
    await fallback(browser);
    await narrative(browser);
    await currentCells(browser);
    await changes(browser);
    await contexts(browser);
    await marks(browser);
    await widths(browser);
    await timing(browser);
}
