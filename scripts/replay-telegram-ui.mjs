// Runs only inside TelegramDatabaseTest, against its synthetic Bot and disposable account.
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'
import assert from 'node:assert/strict'
const require=createRequire(new URL('../frontend/package.json',import.meta.url))
const {chromium}=require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core')
const origin=process.argv[2]
assert.match(origin,/^http:\/\/127\.0\.0\.1:\d+$/)
const browser=await chromium.launch({executablePath:process.env.LINKMIND_CHROMIUM})
try {
    const page=await browser.newPage({viewport:{width:1280,height:800}})
    const errors=[]
    page.on('pageerror',error=>errors.push(error.message))
    page.setDefaultTimeout(10000)
    const headers={Origin:origin}
    const login=await page.request.post(origin+'/api/session',{headers,data:{username:'replay-a',password:'test1'}})
    assert.ok(login.ok())
    await page.route('**/*',route=>{
        const url=new URL(route.request().url())
        if(url.origin!==origin) return route.abort()
        if(url.pathname.startsWith('/api/')) return route.continue()
        const path=url.pathname==='/'?'/index.html':url.pathname
        return route.fulfill({path:fileURLToPath(new URL('../frontend/dist'+path,import.meta.url))})
    })
    await page.goto(origin+'/?channel=settings&app=telegram')
    const connect=page.getByRole('button',{name:'连接本机 Bot'})
    await connect.waitFor()
    assert.equal(await page.getByLabel('Bot Token').getAttribute('type'),'password')
    for(const width of [1280,390]) {
        await page.setViewportSize({width,height:820})
        assert.ok(await page.locator('.channel-settings:visible').evaluate(el=>el.scrollWidth<=el.clientWidth+1))
    }
    const bound=page.waitForResponse(r=>r.url().endsWith('/telegram/bind'))
    await connect.click()
    assert.equal((await bound).status(),200)
    await page.getByText('@LinkBot',{exact:true}).first().waitFor()
    assert.equal(await page.getByRole('switch',{name:'Telegram收发'}).getAttribute('aria-checked'),'false')
    assert.deepEqual(errors,[])
} finally {
    await browser.close()
}
