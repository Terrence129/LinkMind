// Exercise the normal application with disposable accounts and the real browser cookie jar.
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';

export async function checkAccounts(browser, origin, adminPassword, artifacts) {
    assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
    const headers = {origin};
    const url = path => origin + '/api' + path;
    const desktop = await browser.newPage({viewport: {width: 1280, height: 800}, reducedMotion: 'no-preference'});
    const mobile = await browser.newPage({viewport: {width: 390, height: 844}, colorScheme: 'dark', reducedMotion: 'reduce'});
    const username = 'member_' + randomUUID().slice(0, 8);
    const password = randomUUID();
    const button = (page, name) => page.getByRole('button', {name, exact: true});
    const field = (page, name) => page.getByLabel(name, {exact: true});
    const post = (page, path, data) => page.request.post(url(path), {headers, data});
    const errors = [];
    for (const page of [desktop, mobile]) {
        page.setDefaultTimeout(12000);
        page.on('pageerror', error => errors.push(error.message));
    }
    async function capture(page, name) {
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
        if (artifacts) await page.screenshot({path: artifacts + '/' + name + '.png', animations: 'disabled'});
    }
    try {
        await desktop.goto(origin);
        await field(desktop, '用户名').waitFor();
        const splash = desktop.locator('.splash');
        await splash.waitFor();
        if (artifacts) await splash.screenshot({path: artifacts + '/startup.png', animations: 'disabled'});
        await desktop.keyboard.press('Escape');
        await splash.waitFor({state: 'detached'});
        await desktop.reload();
        await field(desktop, '用户名').waitFor();
        assert.equal(await splash.count(), 0);
        await capture(desktop, 'account-login');
        assert.equal(await desktop.getByText('以 local 进入').count(), 0);
        assert.equal((await desktop.request.get(url('/conversations'))).status(), 401);
        assert.equal((await post(desktop, '/session/local')).ok(), false);
        assert.equal((await post(desktop, '/session', {username: 'local', password})).status(), 401);
        for (const reserved of ['Local', 'ADMIN']) {
            assert.equal((await post(desktop, '/session/register', {username: reserved, password})).status(), 409);
        }
        assert.equal((await desktop.request.post(url('/session/register'), {
            headers: {origin: 'https://other.example'}, data: {username, password},
        })).status(), 403);
        await field(desktop, '用户名').fill('admin');
        await field(desktop, '密码').fill(adminPassword);
        await button(desktop, '登录').click();
        await button(desktop, 'admin，账号与安全').waitFor();
        const main = await (await post(desktop, '/conversations/main')).json();
        const owner = await (await desktop.request.get(url('/session'))).json();
        assert.equal(owner.role, 'ADMIN');
        assert.notEqual(owner.owner, 'local');
        const cookie = (await desktop.context().cookies()).find(c => c.name === 'LINKMIND_ACCOUNT');
        assert.ok(cookie?.httpOnly && cookie.sameSite === 'Strict');

        await mobile.goto(origin);
        await field(mobile, '用户名').waitFor();
        assert.equal(await mobile.locator('.splash').count(), 0);
        await button(mobile, '注册').click();
        await field(mobile, '确认密码').waitFor();
        await capture(mobile, 'account-register');
        await field(mobile, '用户名').fill(username);
        await field(mobile, '密码').fill(password);
        await field(mobile, '确认密码').fill('typo');
        await button(mobile, '创建账号').click();
        await mobile.getByText('两次输入的密码不一致').waitFor();
        await field(mobile, '确认密码').fill(password);
        await button(mobile, '创建账号').click();
        await button(mobile, '会话列表').waitFor();
        const user = await (await mobile.request.get(url('/session'))).json();
        assert.equal(user.role, 'USER');
        assert.equal(user.username, username);
        assert.notEqual(user.owner, owner.owner);
        assert.equal((await mobile.request.get(url('/session/users'))).status(), 403);
        assert.equal((await mobile.request.get(url('/releases/1.1.0/engineering'))).status(), 403);
        assert.equal((await mobile.request.get(url('/conversations/' + main.id + '/messages'))).status(), 404);
        assert.equal((await mobile.request.get(url('/conversations'), {headers: {'X-LinkMind-Owner': owner.owner}})).status(), 401);
        assert.equal((await post(mobile, '/session/register', {username: username.toUpperCase(), role: 'ADMIN', password})).status(), 409);
        await mobile.reload();
        await button(mobile, '会话列表').click();
        await button(mobile, username + '，账号与安全').click();
        await button(mobile, '修改密码').click();
        await field(mobile, '当前密码').waitFor();
        await capture(mobile, 'account-password');
        const other = await browser.newPage();
        const credentials = {username, password};
        assert.equal((await post(other, '/session', credentials)).status(), 200);
        const next = randomUUID();
        await field(mobile, '当前密码').fill(password);
        await field(mobile, '新密码').fill(next);
        await field(mobile, '确认密码').fill(next);
        await button(mobile, '保存新密码').click();
        await mobile.getByText(/密码已更新/).waitFor();
        assert.equal((await other.request.get(url('/session'))).status(), 401);
        assert.equal((await post(other, '/session', credentials)).status(), 401);
        await button(mobile, '生成恢复码').click();
        await field(mobile, '当前密码').fill(next);
        await mobile.locator('.account-edit button[type=submit]').click();
        const code = await mobile.locator('.recovery-code code').innerText();
        const reset = {username, code, newPassword: randomUUID()};
        await other.goto(origin);
        await field(other, '用户名').fill(username);
        await button(other, '忘记密码？').click();
        assert.equal(await field(other, '用户名').inputValue(), username);
        await field(other, '恢复码').fill(code);
        await field(other, '新密码').fill(reset.newPassword);
        await field(other, '确认密码').fill(reset.newPassword);
        await button(other, '重置密码').click();
        await other.getByText(/密码已重置/).waitFor();
        assert.equal((await post(other, '/session/recover', reset)).status(), 400);
        assert.equal((await mobile.request.get(url('/session'))).status(), 401);
        assert.equal((await post(other, '/session', {username, password: reset.newPassword})).status(), 200);

        await button(desktop, 'admin，账号与安全').click();
        assert.equal((await desktop.request.put(url('/session/users/' + user.owner), {headers, data: {}})).status(), 400);
        const row = desktop.locator('.settings-row').filter({hasText: username});
        await row.waitFor();
        await capture(desktop, 'account-admin');
        await button(row, '停用').click();
        await button(row, '确认停用').click();
        await button(row, '启用').waitFor();
        assert.equal((await other.request.get(url('/session'))).status(), 401);
        assert.equal((await post(other, '/session', {username, password: reset.newPassword})).status(), 401);
        await button(row, '启用').click();
        await button(row, '停用').waitFor();
        await other.close();
        await desktop.keyboard.press('Escape');
        await button(desktop, '退出').click();
        await button(desktop, '登录').waitFor();
        assert.equal((await desktop.request.get(url('/session'))).status(), 401);
        assert.deepEqual(errors, []);
        console.log('PASS account registration, mobile settings, recovery, revocation, admin controls and isolation');
    } catch (error) {
        if (artifacts) {
            await capture(desktop, 'account-desktop-error');
            await capture(mobile, 'account-mobile-error');
        }
        throw error;
    } finally {
        await desktop.close();
        await mobile.close();
    }
}
