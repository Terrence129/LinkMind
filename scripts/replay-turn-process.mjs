// Build frontend first. Serve only that bundle and synthetic snapshots to an isolated browser.
import assert from 'node:assert/strict';
import {checkImportFocus, checkReplyContrast, replayResults} from '../frontend/src/results/replay.mjs';
import {createRequire} from 'node:module';
import {fileURLToPath} from 'node:url';

const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core');
const browser = await chromium.launch({ignoreDefaultArgs: ['--hide-scrollbars'],
    ...(process.env.LINKMIND_CHROMIUM ? {executablePath: process.env.LINKMIND_CHROMIUM} : {channel: 'chrome'})});
const model = {provider: 'fixture', model: 'preview'};
const main = {entry: 'MAIN', id: '30000000-0000-4000-a000-000000000001', title: '私人助手'};
const chat = {entry: 'CHAT', id: '30000000-0000-4000-a000-000000000002', title: '普通聊天'};
const call = (tool, state = 'SUCCEEDED', reason = null, receipt = null) => ({tool, state, reason, receipt});
const archive = Array.from({length: 9}, () => call('get_engineering_notes'));
const hidden = 'MATERIAL_UNAVAILABLE';
const thought = {call: 1, block: 'a', text: '可展示的摘要', outcome: 'COMPLETED'};
const empty = Array.from({length: 9}, (_, i) => ({...thought, call: i + 2, text: i % 2 ? '' : '  \n'}));

function snapshot(conversation, tools, reasoning = [], answer = '这里是本轮的最终答复。') {
    const turnId = 'sample';
    const messages = [{role: 'user', text: '帮我梳理一下最近的技术改动。', modelStep: 1}];
    if (answer) messages.push({role: 'assistant', text: answer, modelStep: null});
    return {conversation, turns: [{...model, id: turnId, state: answer ? 'COMPLETED' : 'RUNNING', cursor: 0}],
        messages: messages.map((message, sequence) => ({...message, turnId, sequence, id: 'message-' + sequence, revision: '1'})),
        tools: tools.map((item, i) => ({...item, turnId, step: i + 1, operationId: 'op-' + i})),
        reasoning: reasoning.map(part => ({...part, turnId}))};
}

// One earlier answer has an independent basis. Only the later turn used the affected source.
function sourceHistory(tool, item, detail, revoked = false) {
    const receipt = tool === 'read_work' ? item : {workId: item.id, version: item.version,
        state: item.state, sources: item.sources, scope: item.scope, destination: item.destinationKind};
    const history = snapshot(main, [revoked ? call(tool, 'SUCCEEDED', hidden) : call(tool, 'SUCCEEDED', null, receipt)],
        revoked ? [] : [{...thought, text: '推演' + detail}], revoked ? '' : '来源摘要' + detail);
    history.turns[0].state = 'COMPLETED';
    history.turns.unshift({...history.turns[0], id: 'independent'});
    history.messages[0].text = '只在私聊里跟进这两个来源。';
    history.messages = [
        {id: 'a-user', turnId: 'independent', sequence: 0, role: 'user', modelStep: 1, revision: '1', text: '先总结甲组。'},
        {id: 'a-reply', turnId: 'independent', sequence: 1, role: 'assistant', modelStep: null, revision: '1', text: '甲组独立摘要'},
        ...history.messages.map(message => ({...message, sequence: message.sequence + 2})),
    ];
    return history;
}

try {
    for (const [width, conversation] of [[1280, main], [375, chat]]) {
        const page = await browser.newPage({viewport: {width, height: 820}, reducedMotion: 'reduce',
            colorScheme: width === 375 ? 'light' : 'dark', hasTouch: width === 375});
        page.setDefaultTimeout(4000);
        const errors = [];
        page.on('pageerror', failure => {errors.push(failure.message); console.error(failure.message);});
        // Do not touch the developer's clipboard.
        await page.addInitScript(() => {
            Object.defineProperty(navigator, 'clipboard', {value: {writeText: async text => {
                if (window.refuseCopy) throw new Error('denied');
                window.copied = text;
            }}});
        });
        let history, disclosure, work = [], media = [], hits = [], searches = 0, historyReads = 0;
        await page.route('**/*', async route => {
            const {pathname} = new URL(route.request().url());
            if (pathname === '/' || pathname.startsWith('/assets/')) {
                const file = pathname === '/' ? '/index.html' : pathname;
                return route.fulfill({path: fileURLToPath(new URL('../frontend/dist' + file, import.meta.url))});
            }
            if (!pathname.startsWith('/api/')) return route.abort();
            if (pathname === `/api/conversations/${conversation.id}/messages`) historyReads++;
            if (pathname === '/api/conversations/search') {
                searches++;
                return route.fulfill({json: {hits, next: null}});
            }
            const json = {'/api/session': {owner: 'preview'}, '/api/health': {status: 'up'}, '/api/models': [model],
                '/api/assistant/profile': {displayName:'小林', paused:false, deleted:false, introduced:true, generation:1},
                '/api/conversations/main': main, '/api/conversations': [chat, main], '/api/activity/attention': {pending: 0},
                '/api/releases': {versions: [], readings: []}, [`/api/conversations/${conversation.id}/work`]: work,
                [`/api/conversations/${conversation.id}/media`]: media,
                [`/api/conversations/${conversation.id}/access`]: {send:true, fork:conversation === chat, organize:conversation === chat,
                    work:conversation === main, notices:conversation === main},
                [`/api/voice/web/${conversation.id}`]: {messages: [], choice: {enabled: false, mode: 'TEXT'}},
                [`/api/conversations/${conversation.id}/messages`]: history};
            const headers = disclosure && (pathname.endsWith('/work') || pathname.endsWith('/messages'))
                ? {'X-LinkMind-Work-Disclosure': disclosure} : {};
            return route.fulfill({json: json[pathname] ?? [], headers});
        });
        const load = async (...args) => {
            history = snapshot(conversation, ...args);
            await page.goto('https://linkmind.test/?chat=' + conversation.id);
            await page.locator('article.user').waitFor();
        };
        const log = page.locator('.turn-process');
        const summary = log.locator(':scope > summary');
        const reply = page.locator('article.assistant');
        await load(archive, [thought, ...empty], '最近的改动涉及记忆检索、会话权限和应用连接。\n\n本人私聊与普通群聊可用的工具不同，还需要分别验证授权范围。');
        const pinned = page.locator('.sidebar-primary .assistant-link');
        assert.equal(await pinned.textContent(), '小林');
        assert.equal(await pinned.getAttribute('aria-current'), conversation === main ? 'page' : null);
        assert.equal(await page.locator('.session-list [data-conversation-id="' + main.id + '"]').count(), 0);
        assert.equal(await log.count(), 1);
        assert.equal(await summary.innerText(), '查阅私人技术档案 · 9 次');
        assert.equal(await page.locator('.process-step:visible, .tool-status, .message-status').count(), 0);
        assert((await summary.boundingBox()).y < (await reply.boundingBox()).y);
        if (process.env.LINKMIND_REPLAY_ARTIFACTS) await page.screenshot({path: process.env.LINKMIND_REPLAY_ARTIFACTS + '/turn-' + width + '.png'});
        const footer = reply.getByRole('group', {name: '回复操作'});
        await checkReplyContrast(footer);
        await checkImportFocus(page);
        await footer.getByRole('button', {name: '复制回复'}).click();
        await footer.getByRole('button', {name: '已复制'}).waitFor();
        assert.equal(await page.evaluate(() => window.copied), history.messages[1].text);
        assert.equal(await footer.getByRole('button', {name: '重新生成'}).count(), conversation === main ? 0 : 1);
        const quote = page.getByRole('button', {name: '引用', exact: true});
        const preview = page.getByRole('group', {name: '引用内容'});
        const editor = page.locator('#message');
        assert.equal(await quote.count(), 0);
        await editor.fill('详细讲讲这一点');
        const rect = await reply.locator('[data-quote-offset]').first().evaluate(body => {
            const range = document.createRange();
            range.setStart(body.firstChild, 0);
            range.setEnd(body.firstChild, 11);
            return range.getBoundingClientRect().toJSON();
        });
        await page.mouse.move(rect.x + 1, rect.y + rect.height / 2);
        await page.mouse.down();
        await page.mouse.move(rect.right - 1, rect.y + rect.height / 2, {steps: 10});
        await page.mouse.up();
        await quote.waitFor();
        if (process.env.LINKMIND_REPLAY_ARTIFACTS) await page.screenshot({path: process.env.LINKMIND_REPLAY_ARTIFACTS + '/select-' + width + '.png'});
        await quote.click();
        assert.equal(await preview.locator('blockquote').innerText(), history.messages[1].text.slice(0, 11));
        assert(await preview.locator('blockquote').evaluate(el => el.scrollHeight <= el.clientHeight));
        assert.equal(await editor.inputValue(), '详细讲讲这一点');
        assert(await editor.evaluate(node => document.activeElement === node));
        const bar = await preview.boundingBox();
        assert(bar.y + bar.height <= (await page.locator('form.composer').boundingBox()).y);
        if (process.env.LINKMIND_REPLAY_ARTIFACTS) await page.screenshot({path: process.env.LINKMIND_REPLAY_ARTIFACTS + '/quote-' + width + '.png'});
        await page.getByRole('button', {name: '移除引用'}).click();
        assert.equal(await preview.count(), 0);
        assert.equal(await editor.inputValue(), '详细讲讲这一点');
        await summary.focus();
        await page.keyboard.press('Enter');
        assert.equal(await log.locator('.process-step').innerText(), '查阅私人技术档案已完成 × 9');
        await log.locator('.reasoning-details summary').click();
        await log.getByText(thought.text).waitFor();
        assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
        await summary.click();
        await page.reload();
        await summary.waitFor();
        assert.equal(await page.locator('.turn-process[open]').count(), 0);
        await load(archive, empty, '明确渠道和数据边界\n会话、轮次、记忆、渠道、连接器和事项分别负责各自的数据与权限。\n本人私聊和普通群聊可用的工具不同。\n\n需要分别验证授权范围。');
        await reply.locator('[data-quote-offset]').first().waitFor();
        await reply.locator('[data-quote-source]').evaluate(el => getSelection().selectAllChildren(el));
        await quote.click();
        const scroll = preview.locator('blockquote');
        const geometry = await scroll.evaluate(el => ({
            width: getComputedStyle(el, '::-webkit-scrollbar').width,
            edge: el.parentElement.getBoundingClientRect().right - el.getBoundingClientRect().right,
            gap: el.getBoundingClientRect().right - el.nextElementSibling.getBoundingClientRect().right
        }));
        assert.equal(geometry.width, '4px');
        assert(geometry.edge <= 6 && geometry.gap >= 5);
        if (process.env.LINKMIND_REPLAY_ARTIFACTS) await page.screenshot({path: process.env.LINKMIND_REPLAY_ARTIFACTS + '/scroll-' + width + '.png'});
        assert(await scroll.evaluate(el => {el.scrollTop = el.scrollHeight; return el.scrollTop > 0;}));
        await preview.getByRole('button').click();
        assert.equal(await preview.count(), 0);
        await load(archive, empty);
        assert.equal(await summary.count(), 0);
        assert.equal(await log.innerText(), '查阅私人技术档案 · 9 次');
        if (process.env.LINKMIND_REPLAY_ARTIFACTS) await page.screenshot({path: process.env.LINKMIND_REPLAY_ARTIFACTS + '/no-summary-' + width + '.png'});
        await page.evaluate(() => {window.refuseCopy = true;});
        await footer.getByRole('button', {name: '复制回复'}).click();
        await footer.getByText(/复制失败/).waitFor();
        const formatted = [
            '## 操作步骤', '先检查 **参数**，再运行 `build`。\n单行换行保留。',
            '- [x] 准备环境\n- [ ] 运行测试', '> 仅供参考\n> 请复核',
            '| 项目 | 结果 | 负责人 | 日期 |\n|---|---|---|---|\n| 编译 | 通过 | 示例 | 今天 |',
            '```js\n  const value = "' + 'a'.repeat(128) + '";\n```',
            '[文档](https://example.org/docs) [无效](javascript:alert) ![图示](https://example.org/img.png) <img src=x>',
        ].join('\n\n');
        await load([], [], formatted);
        history.messages[0].text = '**列出步骤**\n*附文档*';
        await page.reload();
        const user = page.locator('article.user');
        assert.equal(await user.locator('strong').innerText(), '列出步骤');
        assert.equal(await user.locator('.message-text').innerText(), '列出步骤\n附文档');
        assert.equal(await reply.locator('h2').innerText(), '操作步骤');
        assert.equal(await reply.locator('p').first().innerText(), '先检查 参数，再运行 build。\n单行换行保留。');
        assert.equal(await reply.locator('li input:disabled').count(), 2);
        assert.equal(await reply.locator('blockquote').innerText(), '仅供参考\n请复核');
        assert.equal(await reply.locator('th').count(), 4);
        assert((await reply.locator('pre code').textContent()).startsWith('  const value'));
        assert.equal(await reply.locator('img, script').count(), 0);
        assert.equal(await reply.locator('a').getAttribute('href'), 'https://example.org/docs');
        assert(await page.locator('.thread-scroll').evaluate(node => node.scrollWidth <= node.clientWidth));
        assert(await reply.locator('pre').evaluate(node => node.scrollWidth > node.clientWidth));
        if (width === 375) assert(await reply.locator('.message-table').evaluate(node => node.scrollWidth > node.clientWidth));
        if (process.env.LINKMIND_REPLAY_ARTIFACTS) await page.screenshot({path: process.env.LINKMIND_REPLAY_ARTIFACTS + '/markdown-' + width + '.png'});
        await footer.getByRole('button', {name: '复制回复'}).click();
        await footer.getByRole('button', {name: '已复制'}).waitFor();
        assert.equal(await page.evaluate(() => window.copied), formatted);
        await reply.locator('blockquote [data-quote-offset]').last().evaluate(node => getSelection().selectAllChildren(node));
        await quote.click();
        assert.equal(await preview.locator('blockquote').innerText(), '请复核');
        await preview.getByRole('button').click();
        if (conversation === chat) {
            await user.getByRole('button', {name: '修改消息'}).click();
            assert.equal(await user.locator('textarea').inputValue(), history.messages[0].text);
        }
        const markdown = '重复🙂 和 **重复🙂** [示例](https://example.org/)';
        await load([call('web_search', 'SUCCEEDED', null, {sources: [{url: 'https://example.org/', title: '示例来源', snippet: '来源摘要'}]})], [], markdown);
        assert.equal(await reply.locator('.web-cite').getAttribute('href'), 'https://example.org/');
        await footer.getByRole('button', {name: /查看来源/}).click();
        await page.getByRole('dialog', {name: '网页来源'}).waitFor();
        await page.keyboard.press('Escape');
        await reply.locator('strong').evaluate(node => {
            const text = node.firstChild.firstChild;
            getSelection().setBaseAndExtent(text, text.length, text, 0);
        });
        await quote.click();
        assert.equal(await preview.locator('blockquote').innerText(), '重复🙂');
        await editor.fill('用这段');
        const request = page.waitForRequest('**/api/conversations/*/turns', {timeout: 4000});
        await page.getByRole('button', {name: '发送', exact: true}).click();
        const start = markdown.lastIndexOf('重复🙂');
        assert.deepEqual((await request).postDataJSON().quote, {messageId: 'message-1', revision: '1', start, end: start + 4});
        await preview.waitFor({state: 'detached'});
        await load([call('resolve_instrument', 'SKIPPED', 'REQUIRES_SOLE_CALL'),
            call('propose_message', 'SKIPPED', 'SHARE_NOT_AUTHORIZED'),
            call('stock_market', 'SUCCEEDED', 'STOCK_PARTIAL'), call('financial_data', 'FAILED', 'NO_FINANCIAL_DATA')]);
        await summary.click();
        await log.getByText('提交消息请求未执行 · LinkMind 未确认受保护内容的分享授权，未提交到渠道').waitFor();
        await log.getByText('核对本地证券身份未执行 · 该工具需要单独调用').waitFor();
        await log.getByText('查询同花顺股票数据 · 仅取得部分数据').waitFor();
        await log.getByText('查询金融数据 · 未取得符合条件的数据').waitFor();

        await load([call('memory_revise', 'FAILED', 'CONFLICT')], empty);
        const conflict = page.locator('[data-operation-id="op-0"]');
        await log.filter({has: conflict}).locator('summary').first().getByText('处理过程 · 1 次失败').click();
        await conflict.getByText('纠正记忆失败 · 版本已变化', {exact: true}).waitFor();

        await load([call('connector_search'), call('connector_call', 'SUCCEEDED', hidden),
            call('memory_search', 'SUCCEEDED', hidden)], [thought]);
        assert.equal(await log.count(), 1);
        await summary.click();
        assert.equal(await log.getByText(/详情目前不可查看/).count(), 2);
        assert.equal(await log.getByRole('button', {name: '查看查询出处'}).count(), 0);
        assert.equal(await log.getByText(/权限已变化/).count(), 0);

        await load([call('connector_call', 'SUCCEEDED', null, {status: 'UNKNOWN'}),
            call('connector_call', 'SUCCEEDED', null, {status: 'REVIEW'}), call('lookup_rooms'), ...archive]);
        await page.getByText(/结果待核对，请勿重复提交/).waitFor();
        await page.getByText('应用操作等待你确认').waitFor();
        await page.getByRole('button', {name: '带入这条回执'}).click();
        await page.getByRole('button', {name: '移除回执'}).waitFor();
        assert.equal(await log.getAttribute('open'), null);
        await load([], [thought, ...empty]);
        await summary.click();
        await log.getByText(thought.text).waitFor();
        work = [{...model, id: 'one', state: 'COMPLETED', title: '示例事项', version: 1, deliveries: [], receipts: [],
            reasoning: [thought, ...empty].map(part => ({...part, turnId: 'work'}))}];
        await load([], empty);
        assert.equal(await log.count(), 0);
        if (conversation === main) {
            await page.locator('.work-item .reasoning-details summary').click();
            await page.locator('.work-item').getByText(thought.text).waitFor();
            // A work read can affect both a later answer and a generated attachment.
            const safe = {id: 'private', version: 0, kind: 'RESULT', text: '独立交付'};
            work[0].deliveries = [safe, {id: 'group', version: 1, kind: 'RESULT', text: '已读取的测试群材料'}];
            media = [{id: 'generated', kind: 'pdf', name: '群材料摘要.pdf', messageId: 'message-1', turnId: 'sample', generated: true}];
            await load([call('read_work')], [], '基于群材料的测试答复');
            await page.getByText('已读取的测试群材料').waitFor();
            await page.getByText('群材料摘要.pdf').waitFor();
            await reply.getByRole('button', {name: '纠正这条回复'}).click();
            const quoteGroup = page.getByRole('group', {name: '纠正回复'});
            await quoteGroup.getByText('基于群材料的测试答复').waitFor();
            await editor.fill('保留用户自己的草稿');
            const fresh = page.waitForResponse(response => response.url().endsWith('/messages'));
            history.messages = history.messages.slice(0, 1);
            history.tools[0].reason = hidden;
            media = [];
            work[0].deliveries = [safe];
            await fresh;
            await page.getByText('已读取的测试群材料').waitFor({state: 'detached'});
            await page.getByText('独立交付').waitFor();
            await quoteGroup.getByText('引用原文暂不可用').waitFor();
            assert.equal(await page.getByText('基于群材料的测试答复').count(), 0);
            assert.equal(await page.getByText('群材料摘要.pdf').count(), 0);
            assert.equal(await editor.inputValue(), '保留用户自己的草稿');
            assert(await page.getByRole('button', {name: '发送', exact: true}).isDisabled());
            await page.getByText(history.messages[0].text, {exact: true}).waitFor();
            await summary.click();
            await log.getByText('查看事项 · 详情目前不可查看').waitFor();

            const openSearch = async snippet => {
                hits = [{conversationId: main.id, title: '查看任务', messageId: 'message-1', snippet, archived: false}];
                await page.getByRole('button', {name: '搜索', exact: true}).click();
                await page.getByRole('combobox', {name: '搜索聊天'}).fill('引用摘要');
                await page.getByRole('option').filter({hasText: snippet}).waitFor();
            };
            const palette = page.locator('#palette-results');
            const freshSearch = () => page.waitForResponse(r => r.url().includes('/conversations/search?'));
            const member = '合成成员甲', secret = '引用摘要' + member;
            work[0].scope = {current: true, reads: [], confirmations: [{thread: 'group', senderId: member}]};
            work[0].deliveries = [];
            await load([call('read_work')], [{...thought, text: '推演' + member}], secret);
            await reply.getByText(secret).waitFor();
            await page.locator('.work-item').waitFor();
            assert((await log.textContent()).includes(member));
            await openSearch(secret);
            // Hold a row across revocation. There was never any event or delivery to remove.
            await palette.getByRole('option').dispatchEvent('pointerdown', {button: 0});
            const changed = freshSearch();
            hits = [];
            history.messages = history.messages.slice(0, 1);
            history.tools[0].reason = hidden;
            history.reasoning = [];
            work[0].scope = {current: false, reads: [], confirmations: []};
            await changed;
            await page.getByText('没有匹配的对话或操作').waitFor();
            await page.waitForFunction(s => !document.querySelector('.workspace-chat').textContent.includes(s), member);
            assert.equal(await palette.getByRole('option').count(), 0);
            assert.equal(searches, 2);
            await page.keyboard.press('Escape');
            assert(!(await palette.textContent()).includes(member));

            // Removing only the later report must keep the earlier authorized answer and reasoning.
            const earlier = '引用摘要独立版本';
            work[0].scope = {current: true, reads: []};
            work[0].deliveries = [safe, {...safe, id: 'later', text: '后续单独报告'}];
            await load([call('read_work')], [{...thought, text: '推演独立版本'}], earlier);
            await page.getByText('后续单独报告').waitFor();
            await openSearch(earlier);
            const retained = freshSearch();
            work[0].deliveries = [safe];
            await retained;
            await palette.getByText(earlier).waitFor();
            await reply.getByText(earlier).waitFor();
            assert((await log.textContent()).includes('推演独立版本'));
            await page.evaluate(() => window.dispatchEvent(new Event('offline')));
            assert(!(await palette.textContent()).includes(earlier));
            await page.evaluate(() => window.dispatchEvent(new Event('online')));
            await palette.getByText(earlier).waitFor();
            await page.keyboard.press('Escape');
            await page.locator('#history-search').waitFor({state: 'hidden'});
            assert(!(await palette.textContent()).includes(earlier));
            console.log('PASS open search, pressed row, no-event revocation, independent reasoning, offline and closed search');

            // No incoming event or delivery. A registration or management receipt alone can disclose members.
            const [a, b] = ['甲', '乙'].map(label => ({id: 'source-' + label, threadId: 'thread-' + label,
                label, title: label + '组', application: 'fixture', kind: 'group', available: true, observeAll: false}));
            const scope = {events: true, current: true, reads: [], confirmations: []};
            const endpoint = `https://linkmind.test/api/conversations/${main.id}`;
            const workPoll = () => page.waitForResponse(endpoint + '/work');
            const messages = endpoint + '/messages';
            const dispatch = event => page.evaluate(type => window.dispatchEvent(new Event(type)), event);
            for (const [tool, revoked, suspend, resume] of [
                ['accept_recurring_work', {scope: {...scope, current: false},
                    sources: [a, b].map(source => ({...source, available: false}))}],
                ['manage_work', {sources: [a, {...b, available: false}]}, 'offline', 'online'],
                ['manage_schedule', {scope: {...scope, current: false}}, 'pagehide', 'pageshow'],
                ['read_work', {version: 4, sources: [a]}],
            ]) {
                const read = tool === 'read_work';
                const detail = read ? b.title : member;
                const cleared = () => page.waitForFunction(s => !document.querySelector('.workspace-chat')?.textContent.includes(s), detail);
                const item = {...model, id: 'watch', state: 'WAITING', title: '合成委托', version: 3, destinationKind: 'OWNER_WEB',
                    originConversationId: main.id, sources: [a, b], deliveries: [], receipts: [], reasoning: [],
                    scope: read ? scope : {...scope, confirmations: [{thread: b.threadId, senderId: member}]}};
                work = [item];
                history = sourceHistory(tool, item, detail);
                await page.goto('https://linkmind.test/?chat=' + main.id);
                await page.locator('.work-item').waitFor();
                const answer = reply.filter({hasText: '来源摘要' + detail});
                await answer.waitFor();
                assert((await log.textContent()).includes('推演' + detail));
                await answer.getByRole('button', {name: '纠正这条回复'}).click();
                await quoteGroup.getByText('来源摘要' + detail).waitFor();
                await editor.fill('仅保留我的草稿');

                const before = historyReads;
                await workPoll();
                if (read) await workPoll();
                assert.equal(historyReads, before, tool + ' unchanged poll reread history');
                const release = Promise.withResolvers();
                try {
                    if (suspend) {
                        await dispatch(suspend);
                        await cleared();
                    } else if (read) {
                        // Hold another tab's refresh until the newer, redacted snapshot has arrived.
                        const stale = history;
                        await page.route(messages, async route => {
                            await release.promise;
                            await route.fulfill({json: stale});
                        }, {times: 1});
                        const started = page.waitForRequest(messages);
                        await page.evaluate(id => {
                            const peer = new BroadcastChannel('linkmind.conversation.preview.' + id);
                            peer.postMessage('changed');
                            peer.close();
                        }, main.id);
                        await started;
                    }
                    const refreshed = page.waitForResponse(messages);
                    work = [{...item, scope, ...revoked}];
                    history = sourceHistory(tool, item, detail, true);
                    if (resume) await dispatch(resume);
                    await refreshed;
                    await log.getByText(/详情目前不可查看/).waitFor({state: 'attached'});
                } finally {
                    release.resolve();
                }
                await workPoll();
                assert.equal(historyReads, before + 1, tool + ' should recheck once');
                await cleared();
                await reply.getByText('甲组独立摘要').waitFor();
                await page.getByText('只在私聊里跟进这两个来源。', {exact: true}).waitFor();
                await quoteGroup.getByText('引用原文暂不可用').waitFor();
                assert.equal(await editor.inputValue(), '仅保留我的草稿');
                assert(await page.getByRole('button', {name: '发送', exact: true}).isDisabled());
                console.log('PASS source revocation', tool, resume ?? 'visible');
            }

            // A tracked receipt can fall outside the task list. Invalidate on the header alone, even
            // if both the list and the message count stay unchanged. Two losses race an old live turn.
            const offPage = {id: 'other-page', sources: [a, b], scope};
            const eventPath = '**/api/turns/sample/events*';
            const oldStream = Promise.withResolvers(), oldRead = Promise.withResolvers();
            work = [];
            disclosure = 'clear';
            history = sourceHistory('manage_work', offPage, member);
            history.turns.at(-1).state = 'RUNNING';
            media = [{id: 'generated', messageId: 'message-1', turnId: 'sample', kind: 'txt',
                name: '旧附件' + member, generated: true}];
            await page.route(eventPath, async route => {
                await oldStream.promise;
                const event = {sequence: 1, kind: 'delta', payload: {messageId: 'late', sequence: 5, text: '晚到' + member}};
                await route.fulfill({contentType: 'text/event-stream', body: 'data: ' + JSON.stringify(event) + '\n\n'});
            }, {times: 1});
            try {
                const stream = page.waitForRequest(eventPath);
                await page.goto('https://linkmind.test/?chat=' + main.id);
                await stream;
                await page.getByText('旧附件' + member).waitFor();
                await editor.fill('不要刷新我的草稿');
                const stale = history;
                await page.route(messages, async route => {
                    await oldRead.promise;
                    await route.fulfill({json: stale, headers: {'X-LinkMind-Work-Disclosure': 'first'}});
                }, {times: 1});
                const started = page.waitForRequest(messages);
                disclosure = 'first';
                await started;
                await page.waitForFunction(secret => !document.querySelector('.workspace-chat').textContent.includes(secret), member);
                media = [];
                history = sourceHistory('manage_work', offPage, member, true);
                history.messages.push({...stale.messages.at(-1), text: '仍有独立权限的内容', revision: '2'});
                disclosure = 'second';
                await reply.getByText('仍有独立权限的内容').waitFor();
            } finally {
                oldRead.resolve();
                oldStream.resolve();
            }
            const stable = historyReads;
            await workPoll();
            await workPoll();
            assert.equal(historyReads, stable, 'unchanged disclosure must not download history');
            assert(!(await page.locator('.workspace-chat').textContent()).includes(member));
            await reply.getByText('甲组独立摘要').waitFor();
            assert.equal(await editor.inputValue(), '不要刷新我的草稿');
            assert(await editor.evaluate(e => e === document.activeElement));
            disclosure = undefined;
            console.log('PASS disclosure header only, consecutive losses, late SSE and held history, attachment, focus, stable polls');
        }
        work = [];
        // Deliver actual SSE framing after the empty start marker. Ignore a replayed operation.
        const gate = Promise.withResolvers();
        await page.route('**/api/turns/sample/events*', async route => {
            const events = await gate.promise;
            return route.fulfill({contentType: 'text/event-stream', body: events.map((payload, index) =>
                'data: ' + JSON.stringify({sequence: index + 1, ...payload}) + '\n\n').join('')});
        });
        await load([...archive, call('connector_search')], [{...thought, text: '', outcome: null}], '');
        await summary.click();
        assert.equal(await log.locator('[data-reasoning-call]').count(), 0);
        gate.resolve([{kind: 'reasoning', payload: {...thought, turnId: 'sample', outcome: null}},
            {kind: 'tool', payload: history.tools[0]},
            {kind: 'delta', payload: {messageId: 'reply', sequence: 2, text: '**正在'}},
            {kind: 'delta', payload: {messageId: 'reply', sequence: 2, text: '回复**'}}]);
        assert.equal(await reply.locator('strong').innerText(), '正在回复');
        assert(await log.evaluate(node => node.open));
        assert.equal(await log.locator('.process-step').first().innerText(), '查阅私人技术档案已完成 × 9');
        assert.equal(await footer.count(), 0);
        await log.locator('.reasoning-details summary').click();
        await log.getByText(thought.text).waitFor();
        assert.deepEqual(errors, []);
        await page.close();
        console.log('PASS', conversation.entry, width);
    }
    await replayResults(browser);
} finally { await browser.close(); }
