// Drive the production frontend in the isolated local replay. The backend supplies all API responses.
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'
import assert from 'node:assert/strict'

const require=createRequire(new URL('../frontend/package.json',import.meta.url))
const {chromium}=require(process.env.LINKMIND_PLAYWRIGHT || 'playwright-core')
const {DY_ORIGIN:origin,DY_USER:username,DY_PASSWORD:password,DY_THREAD:thread}=process.env
assert.match(origin,/^http:\/\/127\.0\.0\.1:\d+$/)
const browser=await chromium.launch(process.env.LINKMIND_CHROMIUM?{executablePath:process.env.LINKMIND_CHROMIUM}:{})
try {
  const page=await browser.newPage({viewport:{width:1260,height:820}})
  const errors=[]
  page.on('pageerror',e=>errors.push(e.message))
  page.on('response',r=>{ if (r.status()>=500) errors.push(r.status()+' '+new URL(r.url()).pathname) })
  page.setDefaultTimeout(10000)
  await page.route('**/*',async route=>{
    const url=new URL(route.request().url())
    if(url.origin!==origin) return route.abort()
    if(url.pathname.startsWith('/api/')) return route.continue()
    const asset=url.pathname==='/'?'/index.html':url.pathname
    return route.fulfill({path:fileURLToPath(new URL('../frontend/dist'+asset,import.meta.url))})
  })
  const auth=await page.request.post(origin+'/api/session',{headers:{Origin:origin},data:{username,password}})
  assert.ok(auth.ok())
  await page.goto(origin+'/?channel=inbox&app=douyin&thread='+thread)
  const cards=page.getByLabel('作品卡片',{exact:true})
  const card=cards.first()
  await card.waitFor()
  assert.equal(await cards.count(),2)
  assert.match(await cards.last().innerText(),/7391234567890123457/)
  assert.match(await card.innerText(),/7391234567890123456/)
  assert.match(await card.innerText(),/9007199254740993/)
  assert.doesNotMatch(await page.locator('body').innerText(),/never-include-this|LinkMind-[0-9a-f]{8}-/)
  await card.evaluate(el=>el.closest('article').scrollIntoView({block:'start'}))
  await page.waitForFunction(()=>document.querySelector('.channel-scroll')?.scrollTop<150)
  if(process.env.DY_SNAPSHOTS) await page.screenshot({path:process.env.DY_SNAPSHOTS+'/inbox.png'})
  await page.getByRole('button',{name:'会话配置'}).click()
  await page.getByText('本人配对',{exact:false}).first().waitFor()
  await page.getByRole('button',{name:'微信',exact:true}).click()
  await page.getByRole('button',{name:'微信设置',exact:true}).click()
  const wx=page.getByRole('switch',{name:'微信收发'})
  await wx.waitFor()
  assert.equal(await wx.getAttribute('aria-checked'),'true')
  await page.goto(origin+'/?channel=settings&app=douyin')
  await page.getByRole('switch',{name:'抖音收发'}).waitFor()
  assert.equal(await wx.count(),0)
  assert.equal(await page.getByRole('switch',{name:'抖音收发'}).getAttribute('aria-checked'),'true')
  await page.setViewportSize({width:390,height:844})
  await page.getByText('助手账号',{exact:true}).waitFor()
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
  if(process.env.DY_SNAPSHOTS) await page.screenshot({path:process.env.DY_SNAPSHOTS+'/settings.png'})
  assert.deepEqual(errors,[])
  console.log('PASS browser, card rendering, pairing and mobile settings')
} finally { await browser.close() }
