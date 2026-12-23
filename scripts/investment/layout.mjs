import assert from 'node:assert/strict';

const settle = page => page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))));

async function swipeUp(page, box) {
    // Playwright's touchscreen API offers taps only. Send a finger gesture in this disposable Chrome tab.
    const input = await page.context().newCDPSession(page);
    try {
        await input.send('Emulation.setTouchEmulationEnabled', {enabled:true});
        for (let i=0; i<=10; i++) {
            const y = box.y + box.height * (.9 - .08 * i);
            await input.send('Input.dispatchTouchEvent', {type: i ? 'touchMove' : 'touchStart',
                touchPoints:[{x:box.x + 15, y}]});
        }
        await input.send('Input.dispatchTouchEvent', {type:'touchEnd', touchPoints:[]});
    } finally {
        await input.send('Emulation.setTouchEmulationEnabled', {enabled:false});
        await input.detach();
    }
}

// Observe the real scroll container. No test writes scrollTop or focuses an off-screen result button.
export async function checkScroll(page, annual) {
    const thread = page.locator('.thread-scroll');
    const period = annual.getByRole('combobox', {name: /图表期间/});
    const latest = page.getByRole('button', {name: '回到最新'});
    const table = annual.getByText('查看数据表', {exact:true});
    const source = annual.getByText('查看口径与来源', {exact:true});
    async function bottom() {
        await page.waitForFunction(() => {
            const el = document.querySelector('.thread-scroll');
            return el && el.scrollHeight - el.clientHeight - el.scrollTop < 2;
        }, null, {timeout:2500});
        await settle(page);
        assert(await source.evaluate(el => {
            const box = el.getBoundingClientRect(), frame = el.closest('.thread-scroll').getBoundingClientRect();
            return box.top >= frame.top && box.bottom <= frame.bottom;
        }), 'Source control must be visible above the composer');
    }
    const sizes = [[1440,805,'light'], [1440,806,'light'], [1440,805,'dark'], [1440,806,'dark'],
        [1440,900,'dark'], [1707,833,'dark'], [760,900,'light'], [761,900,'dark'],
        [390,844,'light'], [320,740,'dark']];
    for (const [width,height,colorScheme] of sizes) {
        await page.setViewportSize({width,height});
        await page.emulateMedia({colorScheme});
        await page.reload();
        await annual.locator('figure svg').waitFor();
        const box = await thread.boundingBox();
        await page.mouse.move(box.x + 8, box.y + box.height / 2);
        await page.mouse.wheel(0,3000);
        await bottom();
        await period.focus();
        const before = await thread.evaluate(el => el.scrollTop);
        await period.selectOption('2023-12-31');
        await settle(page);
        const after = await thread.evaluate(el => el.scrollTop);
        console.log('Scroll after period change', width, height, colorScheme, before, after);
        assert(Math.abs(before - after) <= 1, 'Switching periods moved the current reading position');
        await page.keyboard.press('Tab');
        assert(await annual.getByRole('slider').evaluate(el => document.activeElement === el));
        for (let i=0; i<6 && !await source.evaluate(el => document.activeElement === el); i++) {
            await page.keyboard.press('Tab');
            await settle(page);
            assert(await thread.evaluate(el => {
                const focus = document.activeElement.getBoundingClientRect(), frame = el.getBoundingClientRect();
                return focus.height && focus.bottom <= frame.bottom + 1 && focus.top >= frame.top - 1;
            }), 'Tab focus was clipped by the composer');
        }
        assert(await source.evaluate(el => document.activeElement === el));
        await page.mouse.move(box.x + 8, box.y + box.height / 2);
        await page.mouse.wheel(0,-3000);
        await latest.waitFor();
        await page.mouse.wheel(0,3000);
        await bottom();
        await page.mouse.wheel(0,-3000);
        await latest.click();
        await bottom();
        if (width === 390) {
            await page.mouse.wheel(0,-3000);
            await latest.waitFor();
            await swipeUp(page, box);
            await bottom();
            console.log('PASS emulated Chrome touch scroll to source controls');
        }
        await table.click();
        await period.selectOption('');
        await period.selectOption('2023-12-31');
        await page.mouse.move(box.x + 8, box.y + box.height / 2);
        await page.mouse.wheel(0,5000);
        await bottom();
        console.log('PASS collapsed and expanded table, tab focus, wheel and return to latest', width, height);
    }
    await page.reload();
    await annual.locator('figure svg').waitFor();
}

export async function checkType(page, prose) {
    const sizes = () => prose.evaluate(node => Object.fromEntries(['p','h2','p code','pre code','th','td']
        .map(selector => [selector, parseFloat(getComputedStyle(node.querySelector(selector)).fontSize)])));
    const defaults = await sizes();
    // Production CSS minification rounds fractional em values.
    for (const [selector, size] of Object.entries({p:14,h2:17,th:12.5,td:13.5,'pre code':12.5})) {
        assert(Math.abs(defaults[selector] - size) < .01, selector + ' default size: ' + defaults[selector]);
    }
    await page.setViewportSize({width:1440,height:900});
    await page.getByRole('button', {name:'设置', exact:true}).click();
    const settings = page.getByRole('dialog', {name:'设置', exact:true});
    await settings.getByRole('button', {name:'外观', exact:true}).click();
    await settings.getByLabel('字号', {exact:true}).selectOption('22');
    await page.keyboard.press('Escape');
    await settings.waitFor({state:'hidden'});
    for (const [width, colorScheme] of [[1440,'light'], [320,'dark']]) {
        await page.setViewportSize({width,height:800});
        await page.emulateMedia({colorScheme});
        const scaled = await sizes();
        for (const [element, baseline] of Object.entries(defaults)) {
            assert(Math.abs(scaled[element] - baseline*22/14) < .02, element + ' failed to scale: ' + scaled[element]);
        }
        assert(await page.locator('.thread-scroll').evaluate(el => el.scrollWidth <= el.clientWidth));
        console.log('PASS 14 to 22px proportional Markdown', width, colorScheme, scaled);
    }
    await prose.getByRole('button', {name:'自动换行', exact:true}).click();
    assert(await prose.locator('.message-code.wrap pre').evaluate(el => el.scrollWidth <= el.clientWidth));
}
