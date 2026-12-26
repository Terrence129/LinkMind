// Build frontend first. The browser receives only local assets and synthetic account responses.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {fileURLToPath} from 'node:url';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM
    ? {executablePath: process.env.LINKMIND_CHROMIUM} : {channel: 'chrome'});
const model = {provider: 'fixture', model: 'preview'};
const chat = {entry: 'CHAT', id: crypto.randomUUID(), title: '跟进安排'};
const main = {entry: 'MAIN', id: crypto.randomUUID(), title: '私人助手'};
const result = JSON.parse(readFileSync(new URL('../backend/src/test/resources/com/linkmind/conversation/result/projection.json', import.meta.url)));
const fixtures = {
    '/api/session': {owner: 'preview'}, '/api/health': {status: 'up'}, '/api/models': [model],
    '/api/assistant/profile': {displayName: '小林', paused: false, deleted: false, introduced: true, generation: 1},
    '/api/conversations/main': main, '/api/conversations': [chat, main], '/api/activity/attention': {pending: 0},
    '/api/releases': {versions: [], readings: []}, '/api/activity/records': {entries: [], next: null},
    '/api/connectors/activity': {connections: [], watches: [], history: []},
    '/api/channel/accounts': [{label: '合成账户', enabled: true, overrides: [], threads: []}],
    [`/api/conversations/${chat.id}/access`]: {send: true, fork: true, organize: true, work: true, notices: true},
    [`/api/voice/web/${chat.id}`]: {messages: [], choice: {enabled: false, mode: 'TEXT'}},
    [`/api/conversations/${chat.id}/messages`]: {conversation: chat, turns: [], messages: [], tools: []},
};
const button = (page, name) => page.getByRole('button', {name, exact: true});
const take = (page, name) => process.env.LINKMIND_REPLAY_ARTIFACTS &&
    page.screenshot({path: process.env.LINKMIND_REPLAY_ARTIFACTS + '/automation-' + name + '.png'});
const fits = async area => assert(await area.evaluate(node => node.scrollWidth <= node.clientWidth + 1), '内容不能横向溢出');
const focused = async entry => assert(await entry.evaluate(node => node === document.activeElement),
    '焦点应在 ' + await entry.evaluate(node => node.getAttribute('aria-label') ?? node.textContent));

async function replay(width) {
    const mobile = width <= 760;
    const page = await browser.newPage({viewport: {width, height: mobile ? 844 : 900}, timezoneId: 'America/New_York',
        colorScheme: mobile ? 'dark' : 'light', reducedMotion: 'reduce', hasTouch: mobile, serviceWorkers: 'block'});
    page.setDefaultTimeout(5000);
    const link = () => ({...result.link, expiresAt: new Date(Date.now() + 120000).toISOString(),
        validUntil: new Date(Date.now() + 15000).toISOString()});
    const scheduledFor = '2030-03-29T01:00:00Z';
    const nextAt = '2030-04-30T01:00:00Z';
    const run = {id: crypto.randomUUID(), scheduledFor, at: scheduledFor, status: 'QUIET', source: 'SCHEDULE'};
    const item = {...model, id: crypto.randomUUID(), title: '跟进客户项目的里程碑', state: 'WAITING', version: 3,
        originConversationId: chat.id, originMessageId: crypto.randomUUID(), destinationKind: 'OWNER_WEB',
        goal: '每天早上八点通知我。', receipts: [], sources: [], turnState: null, runs: [run,
            {...run, id: 'manual', source: 'manual', status: 'FAILED', at: '2030-03-29T01:00:00.001834Z'},
            {...run, id: 'same', status: 'PARTIAL', at: '2030-03-29T01:00:00.015Z'},
            {...run, id: 'late', status: 'MISSED', at: '2030-03-29T02:00:10Z'}],
        scope: {web: true, followUp: true, until: null, reads: ['已授权来源'], current: true,
            quietStart: '21:00', quietEnd: '07:00', changesOnly: true, fixed: false, events: true},
        deliveries: [{id: crypto.randomUUID(), version: 2, kind: 'RESULT', createdAt: scheduledFor,
            text: '**最新进展**\n\n- 项目已更新。\n\n![不可加载](https://invalid.test/input) [危险链接](javascript:alert)', result: link()}],
        schedule: {days: [], time: '', zone: 'Asia/Singapore', nextAt, revision: 1, lastStatus: run.status,
            paused: false, upcoming: [nextAt, '2030-06-01T00:00:00Z'],
            lastAt: run.at, lastScheduledFor: run.scheduledFor, moves: [], triggers: [
                {start: '2030-01-31T09:00:00+08:00', rrule: 'FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1;COUNT=12', except: ['2030-05-31']},
                {start: '2030-06-01T08:00:00+08:00', rrule: null, except: []}]}};
    const delivery = item.deliveries[0];
    const errors = [], external = [], requests = [];
    let reads = 0, chatPolls = 0, lost = false, stale = false, rows = [item], details = 0, delayed;
    const title = item.title;
    const operations = new Map();
    const path = '/api/work/' + item.id + '/schedule';
    page.on('pageerror', error => {errors.push(error.message); console.error(error.message);});
    await page.route('**/*', route => {
        const request = route.request();
        const {origin, pathname, searchParams} = new URL(request.url());
        if (origin !== 'https://linkmind.test') {
            external.push(origin);
            return route.abort();
        }
        if (pathname === '/' || pathname.startsWith('/assets/')) {
            const file = pathname === '/' ? '/index.html' : pathname;
            return route.fulfill({path: fileURLToPath(new URL('../frontend/dist' + file, import.meta.url))});
        }
        if (!pathname.startsWith('/api/')) return route.abort();
        if (pathname.endsWith('/results/check')) return route.fulfill({json: delivery.result ? [link()] : []});
        if (request.method() !== 'GET') {
            const data = request.postDataJSON();
            requests.push([pathname, data]);
            if (pathname === path) {
                if (operations.has(data.operationId)) {
                    assert.deepEqual(data, operations.get(data.operationId));
                    return route.fulfill({json: item});
                }
                if (stale || data.version !== item.version) return route.fulfill({status: 409, json: {message: '安排已更新'}});
                operations.set(data.operationId, data);
                item.version++;
                if (data.action === 'RUN' && !lost) {
                    lost = true;
                    return route.abort();
                }
                if (data.action === 'RUN' && delayed) {
                    const snapshot = structuredClone(item);
                    delayed.received.resolve();
                    return delayed.release.promise.then(() => route.fulfill({json: snapshot}));
                }
                if (data.action === 'PAUSE_TRIGGER' || data.action === 'RESUME_TRIGGER')
                    item.schedule.paused = data.action === 'PAUSE_TRIGGER';
                if (data.action === 'PAUSE') item.state = 'PAUSED';
                if (data.action === 'RESUME' || data.action === 'STOP') item.state = 'WAITING';
                if (data.action === 'CANCEL') item.state = 'WITHDRAWN';
                const suspended = item.schedule.paused || item.state === 'PAUSED';
                item.schedule.nextAt = suspended ? null : nextAt;
                item.schedule.upcoming = suspended ? [] : [nextAt, '2030-06-01T00:00:00Z'];
                return route.fulfill({json: item});
            }
            return route.fulfill({status: 403, json: {message: '测试未授权'}});
        }
        if (pathname === `/api/turns/${result.link.turnId}/results/${result.link.resultId}`) {
            reads++;
            return route.fulfill({json: {...result, link: link()}});
        }
        if (pathname === `/api/conversations/${chat.id}/work`) {
            chatPolls++;
            return route.fulfill({json: [item]});
        }
        if (pathname === '/api/conversations/search') {
            const hits = item.scope.current ? [{conversationId: chat.id, title: item.title,
                messageId: item.originMessageId, snippet: '引用摘要成员甲', archived: false}] : [];
            return route.fulfill({json: {hits, next: null}});
        }
        if (pathname === '/api/activity/work') {
            const entries = searchParams.get('openOnly') === 'false' ? rows :
                rows.filter(row => !['WITHDRAWN', 'COMPLETED'].includes(row.state));
            return route.fulfill({json: searchParams.has('pendingOnly') ? [] : entries});
        }
        if (pathname.startsWith('/api/work/')) {
            details++;
            return route.fulfill({json: item});
        }
        return route.fulfill({json: fixtures[pathname] ?? []});
    });

    const startAt = 'https://linkmind.test/?chat=' + chat.id;
    const card = page.locator('.workspace-chat [data-work-id="' + item.id + '"]');
    const editor = page.locator('#message');
    if (width === 1440 || width === 390) {
        // Ordinary delegated work uses the same composer too. Direct steering stays opt-in.
        const {schedule, scope, deliveries} = item;
        Object.assign(item, {schedule: null, scope: null, deliveries: []});
        await page.goto(startAt);
        await button(card, '在对话中修改').click();
        await page.getByRole('group', {name: '引用任务'}).waitFor();
        assert(await editor.evaluate(node => node === document.activeElement));
        assert.equal(await card.getByRole('textbox').count(), 0);
        await button(page, '移除任务引用').click();
        await card.getByText('直接控制执行').click();
        await card.getByLabel('补充事项要求').fill('只在直接控制时显示');
        await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
        await card.waitFor({state: 'detached'});
        await page.evaluate(() => window.dispatchEvent(new Event('pageshow')));
        await card.getByText('直接控制执行').click();
        assert.equal(await card.getByLabel('补充事项要求').inputValue(), '只在直接控制时显示');
        Object.assign(item, {schedule, scope, deliveries});
        await page.reload();
    } else await page.goto(startAt);
    await editor.fill('保留原草稿');
    await card.getByText('最新进展', {exact: true}).waitFor();
    await card.locator('.result-summary').getByText(result.summaryMarkdown).waitFor();
    assert.equal(await card.getByRole('textbox').count(), 0);
    assert.match(await card.innerText(), /2030-04-30 09:00 Asia\/Singapore/);
    assert.match(await card.innerText(), /2030-03-29 09:00 Asia\/Singapore/);
    assert.equal(await card.locator('.message-markdown :is(img,script,a)').count(), 0);
    assert.equal(reads, 1);
    await fits(page.locator('.thread-scroll'));
    await button(card, '在活动中查看').click();
    const activity = page.locator('.activity-view');
    await activity.getByText(item.title, {exact: true}).first().waitFor();
    const positions = await activity.locator('.work-nav button').evaluateAll(nodes => nodes.map(node => node.offsetTop));
    assert.equal(new Set(positions).size, 1, '详情导航在同一行');
    const original = activity.getByText(item.goal, {exact: true});
    assert(await original.isHidden());
    await activity.getByText('原始委托').click();
    await original.waitFor();
    await activity.getByText('原始委托').click();
    await activity.locator('summary').filter({hasText: '最近运行'}).click();
    const runs = activity.locator('.work-runs');
    await runs.getByText('定时 · 已检查，未提醒', {exact: true}).waitFor();
    assert.deepEqual(await runs.locator('li small').allTextContents(), ['原定 2030-03-29 09:00 GMT+8']);
    assert.match(await activity.innerText(), /跳过 2030-05-31/);
    assert.match(await activity.innerText(), /仅一次 · 2030-06-01 08:00/);
    assert.match(await activity.innerText(), /21:00 至 07:00 Asia\/Singapore/);
    assert.match(await activity.innerText(), /仅从不满足变为满足时提醒/);
    assert.match(await activity.innerText(), /已订阅来源变化/);
    const hidden = chatPolls;
    assert.equal(await activity.locator('.message-result').count(), 0);
    await fits(page.locator('.activity-scroll'));
    await take(page, 'detail-' + width);
    assert.equal(chatPolls, hidden);
    await button(activity, '在原对话中查看结果').click();
    await card.locator('.result-summary').waitFor();
    assert.equal(await editor.inputValue(), '保留原草稿');
    assert.equal(await page.evaluate(() => document.activeElement?.dataset.deliveryId), delivery.id);
    delivery.result = null;
    await card.locator('.message-result').waitFor({state: 'detached'});
    assert.equal(await card.locator('.result-summary').count(), 0);
    assert.deepEqual(requests, []);
    await button(card, '在活动中查看').click();
    const menu = button(activity, '管理任务 ' + item.title);
    const choice = label => activity.getByRole('menuitem', {name: label, exact: true});
    const act = async label => {
        await menu.click();
        await choice(label).click();
    };
    await act('在对话中修改');
    const reference = page.getByRole('group', {name: '引用任务'});
    await reference.getByText(item.title).waitFor();
    await card.waitFor();
    assert.equal(await button(card, '在活动中查看').count(), 0);
    assert.equal(await editor.inputValue(), '保留原草稿');
    assert(await editor.evaluate(node => document.activeElement === node));
    await take(page, 'reference-' + width);
    if (width === 390) {
        item.version++;
        item.state = 'WITHDRAWN';
        await page.getByText('任务已更新或结束，请重新选择。').waitFor();
        assert.equal(await editor.inputValue(), '保留原草稿');
        assert(await button(page, '发送').isDisabled());
        item.version--;
        item.state = 'WAITING';
        await button(card, '管理任务 ' + item.title).waitFor();
    }
    await button(reference, '移除任务引用').click();
    assert.equal(await reference.count(), 0);
    assert(await editor.evaluate(node => document.activeElement === node));
    await button(card, '管理任务 ' + item.title).click();
    await page.getByRole('menuitem', {name: '在对话中修改'}).click();
    await editor.fill('明天改到午后，之后照旧。');
    await button(page, '发送').click();
    await page.getByText('测试未授权').waitFor();
    assert.equal(requests.length, 1);
    const [endpoint, request] = requests.shift();
    assert.equal(endpoint, '/api/conversations/' + chat.id + '/turns');
    assert.equal(request.text, '明天改到午后，之后照旧。');
    assert.deepEqual(request.workReference, {workId: item.id, version: 3});
    await button(reference, '查看任务').click();
    await button(activity, '返回关注列表').click();
    const row = activity.locator('button.schedule-summary');
    await row.waitFor();
    await page.waitForFunction(() => document.activeElement?.classList.contains('schedule-summary'));
    await fits(page.locator('.activity-scroll'));
    await take(page, 'list-' + width);
    await row.press('Enter');
    await menu.press('Enter');
    await page.keyboard.press('End');
    assert(await choice('结束任务').evaluate(node => node === document.activeElement));
    await page.keyboard.press('Escape');
    await act('仅改一次');
    const occurrence = page.getByLabel('选择一次安排', {exact: false});
    await occurrence.selectOption({index: 1});
    const date = page.getByLabel('改到（Asia/Singapore）');
    assert.equal(await date.inputValue(), '2030-06-01T08:00');
    await date.fill('2030-06-02T19:30:22');
    await take(page, 'move-' + width);
    await fits(page.locator('.activity-scroll'));
    await date.press('Escape');
    await page.waitForFunction(() => document.activeElement?.getAttribute('aria-haspopup') === 'menu');
    assert.equal(requests.length, 0);
    await act('仅改一次');
    await occurrence.selectOption({index: 1});
    await date.fill('2030-06-02T19:30:22');
    await button(activity, '确认改期').click();
    await menu.waitFor();
    await focused(menu);
    assert.equal(requests[0][1].action, 'MOVE');
    assert.equal(requests[0][1].targetAt, '2030-06-01T00:00:00Z');
    assert.equal(requests[0][1].moveTo, '2030-06-02T19:30:22');
    await act('立即运行');
    await button(activity, '核对原操作').waitFor();
    await focused(button(activity, '核对原操作'));
    await page.reload();
    await button(activity, '核对原操作').click();
    await menu.waitFor();
    await focused(menu);
    assert.deepEqual(requests[1], requests[2]);
    assert.equal(operations.size, 2, '重试只核对原操作');
    stale = true;
    await act('跳过一次');
    await button(activity, '确认跳过').click();
    await activity.getByText('安排已更新').waitFor();
    await focused(button(activity, '返回'));
    await button(activity, '返回').click();
    await focused(menu);
    await act('立即运行');
    await activity.getByText('安排已更新').waitFor();
    await focused(menu);
    stale = false;
    for (const action of ['仅暂停定时', '恢复定时', '暂停任务', '恢复任务']) {
        await act(action);
        await menu.waitFor();
        await focused(menu);
    }
    assert.deepEqual(requests.slice(-4).map(([, r]) => r.action), ['PAUSE_TRIGGER', 'RESUME_TRIGGER', 'PAUSE', 'RESUME']);
    if (width === 1440) {
        // A later poll can observe a newer state before a successful POST reply arrives.
        delayed = {received: Promise.withResolvers(), release: Promise.withResolvers()};
        await act('立即运行');
        await activity.getByText('正在提交…').waitFor();
        await delayed.received.promise;
        item.version++;
        item.state = 'PAUSED';
        const paused = activity.locator('[data-work-state="PAUSED"]');
        await paused.waitFor();
        delayed.release.resolve();
        await menu.waitFor();
        assert(await paused.isVisible(), '迟到的操作回执不能覆盖新状态');
        delayed = undefined;
    }
    if (width === 1440 || width === 390) {
        const before = item.schedule;
        item.state = 'WAITING';
        const repeated = ['2030-11-03T05:30:00Z', '2030-11-03T06:30:00Z'];
        item.schedule = {...before, zone: 'America/New_York', nextAt: repeated[0], upcoming: repeated,
            triggers: [{start: repeated[0], rrule: 'FREQ=HOURLY;UNTIL=20301103T063000Z', except: []}]};
        await page.reload();
        await act('跳过一次');
        await activity.getByText(/截至 2030-11-03 01:30/).waitFor();
        assert.deepEqual(await occurrence.locator('option').allTextContents(),
            ['2030-11-03 01:30 GMT-4', '2030-11-03 01:30 GMT-5']);
        await occurrence.selectOption({index: 1});
        await button(activity, '确认跳过').click();
        await menu.waitFor();
        await focused(menu);
        assert.equal(requests.at(-1)[1].targetAt, repeated[1]);
        item.schedule = {...before, triggers: [], nextAt: null, upcoming: []};
        // An app subscription can exist even with no channel threads attached.
        item.sources = [];
        await page.reload();
        await activity.getByText('等待来源变化').waitFor();
        await menu.click();
        assert.equal(await choice('仅改一次').count(), 0);
        assert.equal(await choice('仅暂停定时').count(), 0);
        await choice('立即运行').waitFor();
        await page.keyboard.press('Escape');
        item.schedule = before;
        const scope = item.scope;
        item.scope = {web: false, followUp: false, until: null, reads: [], current: true, fixed: true, events: false};
        await page.reload();
        await activity.getByText('仅发送固定提醒').waitFor();
        assert.equal(await button(activity, '添加来源').count(), 0);
        item.scope = scope;
    }
    item.state = 'ACTIVE';
    item.turnState = 'RUNNING';
    item.runs = [{...run, status: 'RUNNING', source: 'manual'}];
    await page.reload();
    await act('停止本次运行');
    await menu.waitFor();
    assert.equal(requests.at(-1)[1].action, 'STOP');
    item.destinationKind = 'CHANNEL';
    item.runs = [{...run, status: 'UNKNOWN'}];
    item.scope.current = false;
    await page.reload();
    await activity.getByText(/回执未知，请勿重发/).first().waitFor();
    assert.match(await activity.innerText(), /待授权/);
    assert.doesNotMatch(await activity.innerText(), /网页对话|已交付/);
    await menu.click();
    assert.equal(await choice('在对话中修改').count(), 0);
    assert.equal(await choice('立即运行').count(), 0);
    await choice('结束任务').click();
    await button(activity, '确认结束').click();
    await activity.getByText('已撤回', {exact: true}).waitFor();
    assert.equal(requests.at(-1)[1].action, 'CANCEL');
    // One list query, no per-row detail reads. Closed tasks are still discoverable without a delivery.
    const statuses = ['ACCEPTED', 'GENERATED', 'DELIVERY_FAILED', 'NO_ACCESS', 'PARTIAL', 'BUDGET',
        'MISSED', 'INTERRUPTED', 'MUTED', 'FAILED', 'BACKOFF', 'TOO_CLOSE', 'WAITING', 'COMPLETED'];
    item.title = title.repeat(7);
    item.deliveries = [];
    rows = [item, ...Array.from({length: 99}, (_, index) => ({...item, id: crypto.randomUUID(),
        title: item.title + ' ' + index, state: index % 2 ? 'WAITING' : 'PAUSED', scope: {...item.scope, current: true},
        runs: [{...run, status: statuses[index % statuses.length]}]}))];
    await button(activity, '返回关注列表').click();
    await activity.locator('button.schedule-summary').nth(98).waitFor();
    const all = activity.getByRole('checkbox', {name: '包含已结束'});
    const start = details;
    await all.check();
    await activity.locator('button.schedule-summary').nth(99).waitFor();
    await fits(page.locator('.activity-scroll'));
    await take(page, 'many-' + width);
    const list = await activity.innerText();
    for (const status of ['已撤回', '渠道已接受', '已生成，尚未送达', '发送失败', '无权限', '部分来源', '未补发', '已中断',
        '免打扰', '稍后再查', '等待下一次跟进或输入', '该次运行已结束']) {
        assert(list.includes(status), status);
    }
    if (width === 1440) {
        const timings = [];
        for (let i = 0; i < 23; i++) {
            const before = performance.now();
            await all.click();
            await page.waitForFunction(n => document.querySelectorAll('button.schedule-summary').length === n, i % 2 ? 100 : 99);
            if (i >= 3) timings.push(performance.now() - before);
        }
        timings.sort((a, b) => a - b);
        console.log('100-row synthetic filter click → DOM (Chrome, local fixtures, 3 warmups / 20 samples):',
            'p50', Math.round(timings[9]), 'ms, p95', Math.round(timings[18]), 'ms');
    }
    assert.equal(details, start, 'rows must use the list snapshot');
    if (width === 1440 || width === 390) {
        const safe = {id: crypto.randomUUID(), version: 1, kind: 'RESULT', text: '独立私人报告仍可用', createdAt: scheduledFor};
        const source = {threadId: crypto.randomUUID(), kind: 'group', label: '合成账户', title: '确认群', available: true};
        const approvals = ['成员甲', '成员乙'].map(senderId => ({senderId, thread: source.threadId}));
        Object.assign(item, {title, state: 'WAITING', turnState: null, destinationKind: 'OWNER_WEB', sources: [source],
            runs: [{...run, status: 'RESULT'}], deliveries: [safe, delivery]});
        Object.assign(item.scope, {current: true, confirmations: approvals, remindIfMissing: true});
        delivery.result = link();
        rows = [item];
        await page.goto(startAt);
        await card.locator('.result-summary').waitFor();
        await editor.fill('保留新的草稿');
        await button(card, '管理任务 ' + title).click();
        await page.getByRole('menuitem', {name: '在对话中修改'}).click();
        await reference.getByText(title).waitFor();
        const version = item.version;
        // The server filters affected deliveries while retaining authorized history. No version bump.
        function revoke() {
            source.available = false;
            item.scope.current = false;
            item.scope.confirmations = [];
            item.deliveries = [safe];
        }
        revoke();
        await reference.getByText('已失效 · 原任务').waitFor();
        assert(await button(page, '发送').isDisabled());
        await card.getByText(safe.text).waitFor();
        assert.equal(await card.locator('.message-result').count(), 0);
        assert.equal(await card.getByText('最新进展').count(), 0);
        assert.equal(await editor.inputValue(), '保留新的草稿');
        assert.equal(item.version, version);
        // Explicit re-delegation is still reachable, without quoting revoked content.
        await button(card, '管理任务 ' + title).click();
        await page.getByRole('menuitem', {name: '在对话中修改'}).click();
        await reference.getByText('重新委托原任务').waitFor();
        assert(await button(page, '发送').isEnabled());
        await button(reference, '移除任务引用').click();
        await page.evaluate(() => window.dispatchEvent(new Event('offline')));
        await card.waitFor({state: 'detached'});
        await page.evaluate(() => window.dispatchEvent(new Event('online')));
        await card.getByText(safe.text).waitFor();
        await button(card, '在活动中查看').click();
        await activity.getByText(safe.text).waitFor();
        assert.equal(await card.count(), 0, '后台面板已清除敏感快照');
        assert.equal(await activity.locator('.work-delivery').count(), 1);
        assert.equal(await activity.getByText(/成员甲|成员乙/).count(), 0);
        assert.doesNotMatch(await activity.innerText(), /允许联网|可自行安排跟进|已订阅来源变化/);
        assert.equal(await button(activity, '在原对话中查看结果').count(), 0);
        await take(page, 'revoked-' + width);

        // Hold an authorized response until a same-version detail poll has removed the report.
        source.available = true;
        item.scope.current = true;
        item.scope.confirmations = approvals;
        item.deliveries = [safe, delivery];
        await page.reload();
        await activity.getByText('确认群 · 成员甲').waitFor();
        await activity.getByText('确认群 · 成员乙').waitFor();
        await activity.getByText(/到期时若仍未收齐可核实的回复/).waitFor();
        await button(activity, '添加来源').click();
        const reply = activity.getByLabel('处理方式');
        await reply.waitFor();
        assert(await reply.isDisabled());
        assert.equal(await reply.inputValue(), 'watch');
        await button(activity, '取消').click();
        await button(activity, '查看先前交付').click();
        await activity.getByText(safe.text).waitFor();
        await activity.getByText('最新进展').waitFor();
        delayed = {received: Promise.withResolvers(), release: Promise.withResolvers()};
        await act('立即运行');
        await delayed.received.promise;
        const posted = item.version;
        if (mobile) await button(page, '会话列表').click();
        await button(page, '搜索').click();
        await page.getByRole('combobox', {name: '搜索聊天'}).fill('引用摘要');
        await page.getByRole('option').filter({hasText: '引用摘要成员甲'}).waitFor();
        revoke();
        await page.getByText('没有匹配的对话或操作').waitFor();
        await page.keyboard.press('Escape');
        await page.locator('#history-search').waitFor({state: 'hidden'});
        if (mobile && await page.locator('.sidebar-overlay').count()) await page.keyboard.press('Escape');
        await page.locator('.sidebar-overlay').waitFor({state: 'detached'});
        assert(!(await page.locator('#palette-results').textContent()).includes('成员甲'));
        await activity.getByText('最新进展').waitFor({state: 'detached'});
        await page.evaluate(() => {
            window.exposed = false;
            new MutationObserver(entries => {
                if (entries.some(entry => [...entry.addedNodes].some(node => node.textContent.includes('最新进展'))))
                    window.exposed = true;
            }).observe(document.body, {subtree: true, childList: true});
        });
        const afterPost = page.waitForResponse(response => response.url().endsWith('/work/' + item.id));
        delayed.release.resolve();
        await menu.waitFor();
        await afterPost;
        assert.equal(item.version, posted);
        assert.equal(await page.evaluate(() => window.exposed), false, '同版本迟到回执不能恢复已移除的交付');
        await activity.getByText(safe.text).waitFor();
        await activity.getByText('最近运行 · 1 次').waitFor();
        await page.reload();
        await activity.getByText(safe.text).waitFor();
        assert.equal(await activity.getByText('最新进展').count(), 0);
        assert.equal(await button(activity, '在原对话中查看结果').count(), 0);
    }
    assert.deepEqual(external, []);
    assert.deepEqual(errors, []);
    await page.close();
    console.log('PASS automation', width, 'Markdown, result, drafts, revocation, reference, zone, keyboard, MOVE, replay, conflict, pause, stop, unknown',
        width === 1440 || width === 390 ? 'ordinary work, DST, event-only, same-version revocation, independent history, required members' : '',
        width === 1440 ? 'late response' : '');
}

try {
    for (const width of [1440, 390, 320, 760, 761, 1024]) await replay(width);
} finally {
    await browser.close();
}
