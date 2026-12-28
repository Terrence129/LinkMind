// Runs only inside ClawBotDatabaseTest, against its synthetic Bot and disposable account.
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
    await page.goto(origin+'/?channel=settings&app=clawbot')
    const connect=page.getByRole('button',{name:'扫码连接'})
    await connect.waitFor()
    let ready
    const inspect=new Promise(resolve=>{ready=resolve})
    await page.route('**/api/channel/clawbot/poll',async route=>{
        await inspect
        return route.continue()
    })
    await connect.click()
    const qr=page.getByRole('img',{name:'微信 ClawBot 绑定二维码'})
    await qr.waitFor()
    for(const colorScheme of ['dark','light']) {
        await page.emulateMedia({colorScheme})
        await page.evaluate(theme=>document.documentElement.dataset.theme=theme,colorScheme)
        const black=await qr.evaluate(canvas=>{
            const {data}=canvas.getContext('2d').getImageData(0,0,canvas.width,canvas.height)
            let count=0
            for(let i=0;i<data.length;i+=4) if(data[i]===0 && data[i+3]===255) count++
            return count/(canvas.width*canvas.height)
        })
        assert.ok(black>0.1 && black<0.6)
    }
    async function layouts() {
        for(const width of [1280,390]) {
            await page.setViewportSize({width,height:820})
            assert.ok(await page.locator('.channel-settings:visible').evaluate(el=>el.scrollWidth<=el.clientWidth+1))
        }
    }
    await layouts()
    ready()
    await page.getByLabel('微信验证码').fill('0071')
    await page.getByRole('button',{name:'确认验证码'}).click()
    await page.getByText('已绑定微信 ClawBot',{exact:true}).waitFor()
    assert.equal(await page.getByRole('switch',{name:'微信 ClawBot收发'}).getAttribute('aria-checked'),'false')
    assert.equal(await page.getByRole('switch',{name:/群聊|好友|历史|自动回复新消息/}).count(),0)
    await page.getByRole('switch',{name:'读取图片和语音转写'}).waitFor()
    await layouts()
    await page.getByRole('button',{name:'返回会话'}).click()
    const apps=page.getByRole('navigation',{name:'消息应用'})
    await apps.getByRole('button',{name:'微信',exact:true}).waitFor()
    await apps.getByRole('button',{name:'微信 ClawBot',exact:true}).waitFor()
    assert.equal(await page.getByRole('group',{name:'会话类型'}).count(),0)
    assert.deepEqual(errors,[])
} finally {
    await browser.close()
}
