// Run through replay-wechat.py --release-ui with disposable local identities.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {pathToFileURL} from 'node:url';
const releases = JSON.parse(readFileSync(new URL('../backend/src/main/resources/releases/published.json', import.meta.url), 'utf8'));
const [latest] = releases;
// Keep diagram, link and source search checks on the release that contains those examples.
const examples = releases.find(entry => entry.version === '1.3.0');
const require = createRequire(new URL('../frontend/package.json', import.meta.url));
const {chromium} = require('playwright-core');
const {createServer} = await import(pathToFileURL(require.resolve('vite')));
const {RELEASE_WEB,RELEASE_CREATOR,RELEASE_PASSWORD,RELEASE_USER,RELEASE_USER_PASSWORD} = process.env;
const server = await createServer({server:{port:Number(RELEASE_WEB),strictPort:true}});
await server.listen();
const browser = await chromium.launch(process.env.LINKMIND_CHROMIUM ? {executablePath:process.env.LINKMIND_CHROMIUM} : {});
try {
    for (const creator of [true,false]) {
        const page = await browser.newPage({viewport:{width:1260,height:840}});
        page.setDefaultTimeout(15000);
        page.on('pageerror', error => console.error(error.message));
        await page.goto('http://127.0.0.1:' + RELEASE_WEB);
        await page.getByLabel('用户名', {exact: true}).fill(creator ? RELEASE_CREATOR : RELEASE_USER);
        await page.getByLabel('密码', {exact: true}).fill(creator ? RELEASE_PASSWORD : RELEASE_USER_PASSWORD);
        await page.getByRole('button',{name:'登录',exact:true}).click();
        const intro = page.getByLabel('助手升级介绍');
        if (!latest.announce) {
            await page.locator('.release-entry i').waitFor();
            assert.equal(await intro.count(),0);
            await page.locator('.release-entry').click();
        } else if (creator) {
            await intro.getByLabel('关闭升级提醒').click();
            await page.waitForFunction(async () => (await (await fetch('/api/releases')).json()).readings[0]?.dismissed);
            await page.reload();
            await page.locator('.release-entry i').waitFor();
            await page.locator('.release-entry').click();
        } else await intro.getByText('看看这次更新',{exact:false}).click();
        const dialog = page.locator('.release-dialog');
        await dialog.getByRole('heading',{name:latest.title}).waitFor();
        const article = dialog.locator('article');
        const archive = dialog.getByText('技术档案',{exact:true});
        const resource = file => readFileSync(new URL('../backend/src/main/resources/releases/' +
            latest.version + '/' + file, import.meta.url), 'utf8');
        const sections = [...resource('whats-new.md').matchAll(/^## (.+)$/gm)];
        for (const [,title] of sections) await article.getByRole('heading',{name:title,exact:true}).waitFor();
        assert.equal(await archive.count(),creator ? 1 : 0);
        if (creator) {
            await archive.click();
            const chapters = [...resource('engineering.md').matchAll(/^## [\w-]+ (.+)$/gm)];
            await article.getByRole('heading',{name:chapters[0][1],exact:true}).waitFor();
            assert.equal(await dialog.locator('.release-list button').count(),chapters.length);
            if (resource('engineering.md').split(/^## /m)[1].includes('```mermaid')) {
                await page.waitForFunction(() => document.querySelector('.release-grid figure img')?.naturalWidth > 0);
            }
            await dialog.getByRole('button',{name:'产品更新'}).click();
            await article.getByRole('heading',{name:latest.title}).waitFor();
        }
        const versions = dialog.locator('.release-list');
        await versions.getByText('v' + examples.version,{exact:true}).click();
        await dialog.getByRole('heading',{name:examples.title}).waitFor();
        await dialog.getByText('查看活动',{exact:false}).waitFor();
        if (process.env.RELEASE_SHOTS && creator) await page.screenshot({path:process.env.RELEASE_SHOTS+'/product.png'});
        if (!creator) {
            assert.equal(await archive.count(),0);
            await dialog.getByText('查看活动',{exact:false}).click();
            await page.locator('#activity-title').waitFor();
            assert.equal(await dialog.count(),0);
            await page.close();
            continue;
        }
        await archive.click();
        await dialog.getByRole('heading',{name:'版本范围与产品决策'}).waitFor();
        await dialog.getByRole('button',{name:'架构前后与数据所有权'}).click();
        await page.waitForFunction(() => document.querySelectorAll('.release-grid figure img').length === 2 &&
            [...document.querySelectorAll('.release-grid figure img')].every(im => im.naturalWidth > 0));
        if (process.env.RELEASE_SHOTS) await page.screenshot({path:process.env.RELEASE_SHOTS+'/technical.png'});
        await dialog.getByLabel('全屏阅读').click();
        await page.setViewportSize({width:390,height:844});
        await dialog.getByLabel('搜索本版技术档案').fill('SpeechCloud.speak');
        await dialog.locator('pre .hljs-string').first().waitFor();
        assert(await dialog.locator('article').evaluate(el => el.scrollWidth <= el.clientWidth));
        if (process.env.RELEASE_SHOTS) await page.screenshot({path:process.env.RELEASE_SHOTS+'/mobile.png'});
        await dialog.getByText('让助手讲解这章').click();
        await page.waitForFunction(() => document.querySelector('#message')?.value.includes('音色选择与合成'));
        await page.reload();
        await page.getByRole('button',{name:'会话列表',exact:true}).click();
        await page.locator('.release-entry').getByText(latest.version).waitFor();
        assert.equal(await page.locator('.release-entry i').count(),0);
        await page.locator('.release-entry').click();
        await page.keyboard.press('Escape');
        await dialog.waitFor({state:'detached'});
        await page.close();
    }
    console.log('Passed introduction/read state, private visibility, diagrams, code search, mobile layout, navigation and Esc');
} finally {
    await browser.close();
    await server.close();
}
