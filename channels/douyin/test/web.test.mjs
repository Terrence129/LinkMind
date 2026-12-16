import {test} from 'node:test'
import assert from 'node:assert/strict'
import {WebSender} from '../src/web.mjs'
import {Journal} from '../src/journal.mjs'
import {receipt} from '../src/content.mjs'

test('only the incompatible SDK is held across restart, not rejected content', async t=>{
  const log=new Journal(':memory:')
  t.after(()=>log.db.close())
  const result=checkCode=>receipt({statusCode:3,checkCode,clientMessageId:'a',requestClientId:'a',echoedClientId:'a'})
  await log.submit('a','room','text',()=>result(8610))
  assert.equal(log.sdkRestricted(),false)
  await log.submit('b','room','text',()=>result(10509))
  assert.equal(log.sdkRestricted(),true)
})

test('dedicated web chat checks identity, drafts, target and pending-to-server correlation',
    {skip:!process.env.LINKMIND_CHROMIUM},async t=>{
  const {chromium}=await import('../../../frontend/node_modules/playwright-core/index.mjs')
  const browser=await chromium.launch({executablePath:process.env.LINKMIND_CHROMIUM,chromiumSandbox:true})
  t.after(()=>browser.close())
  const web=new WebSender()
  const page=web.page=await browser.newPage({serviceWorkers:'block'})
  // No live account, cookies or network traffic. Every request is served from memory.
  await page.route('**/*',route=>route.fulfill({contentType:'text/html',body:`
    <style>textarea {margin-left:50%}</style><textarea></textarea>
    <script>
    const input=document.querySelector('textarea')
    window.submissions=0
    function add(thread,client,server,text) {
      const row=document.createElement('div')
      row.dataset.e2e='message-item'
      row.textContent=text
      const message={isSelf:true,senderId:'10001',conversationId:thread,clientMessageId:client,
        serverId:server,parsedContent:{text}}
      row.__reactProps$fixture={message}
      document.body.appendChild(row)
      return message
    }
    const direct='0:1:10001:20002'
    add(direct,'old','40','test')
    const room=document.createElement('button')
    room.dataset.e2e='conversation-item'
    room.__reactProps$fixture={conversation:{id:'70001'}}
    room.onclick=()=>{
      document.querySelectorAll('div').forEach(el=>el.remove())
      add('70001','older','42','test')
    }
    document.body.appendChild(room)
    input.onkeydown=e=>{
      if(!e.isTrusted || e.key!=='Enter')return
      e.preventDefault()
      window.submissions++
      const current=document.querySelector('div').__reactProps$fixture.message.conversationId
      const row=add(current,'new'+window.submissions,'0',input.value)
      input.value=''
      if (window.fast) {
        row.createTime=Date.now()-(window.fast==='old'?60000:0)
        row.serverId='80'+window.submissions
      } else setTimeout(()=>row.serverId='80'+window.submissions,90)
    }
    </script>`}))
  await page.goto('https://www.douyin.com/chat')
  const direct='0:1:10001:20002'
  assert.equal(await web.surface('99999'),undefined)
  assert.equal(web.issue,'ACCOUNT')
  await page.goto('https://douyin.com/chat')
  await page.evaluate(()=>{
    const row=document.querySelector('div')
    delete row.__reactProps$fixture.message.isSelf
    row.style.justifyContent='flex-end'
  })
  assert.equal(await web.surface('10001'),undefined)
  assert.equal(web.issue,'IDENTITY')
  await page.evaluate(()=>document.querySelector('div').dataset.direction='out')
  assert.ok(await web.surface('10001'))
  assert.ok(await web.surface('99999','10001'))
  assert.equal(await web.surface('99999','88888'),undefined)
  assert.equal(web.issue,'ACCOUNT')
  await page.evaluate(()=>document.querySelector('div').dataset.direction='in')
  assert.equal(await web.surface('10001'),undefined)
  assert.equal(web.issue,'CONFLICT')
  await page.evaluate(()=>document.querySelector('div').dataset.direction='out')
  assert.equal((await web.send('10001','unknown','test','one')).webIssue,'NOT_LISTED')
  await page.fill('textarea','my draft')
  assert.equal((await web.send('10001',direct,'test','two')).state,'FAILED')
  assert.equal((await web.send('10001','70001','test','cross')).state,'FAILED')
  assert.equal(await page.inputValue('textarea'),'my draft')
  assert.equal(web.issue,'DRAFT')
  const first=await web.draft('10001',null,false)
  assert.equal(first.text,'my draft')
  await page.fill('textarea','edited')
  assert.ok(!(await web.draft('10001',null,true,first.token)).ok)
  assert.equal(await page.inputValue('textarea'),'edited')
  const current=await web.draft('10001',null,false)
  assert.ok((await web.draft('10001',null,true,current.token)).ok)
  assert.equal(await page.inputValue('textarea'),'')
  web.visible=true
  assert.equal((await web.send('10001',direct,'test','visible')).webIssue,'AUTH')
  web.visible=false
  assert.equal((await web.send('10001',direct,'test','revoked',null,async()=>false)).webIssue,'AUTH')
  assert.equal(await page.inputValue('textarea'),'')
  assert.equal(await page.evaluate(()=>window.submissions),0)
  assert.deepEqual(await web.send('10001',direct,'test','three'),{state:'ACCEPTED',server:'801',send:'three'})
  assert.deepEqual(await web.send('10001','70001','test','four'),{state:'ACCEPTED',server:'802',send:'four'})
  assert.equal(await page.evaluate(()=>window.submissions),2)

  // A controlled editor renders blank paragraphs and caret markers.
  await page.evaluate(()=>{
    const editor=document.createElement('section')
    editor.contentEditable='true'
    editor.style.marginLeft='50%'
    editor.innerHTML='<p><span data-slate-placeholder>发送消息</span><span data-slate-zero-width>﻿</span></p>'
    document.querySelector('textarea').replaceWith(editor)
    editor.onbeforeinput=e=>{
      e.preventDefault()
      if (!e.isTrusted || !e.data) return
      editor.replaceChildren(...e.data.split('\n').map(line=>{
        const p=document.createElement('p')
        if (line) p.textContent=line
        else p.innerHTML='<span data-slate-zero-width>﻿<br></span>'
        return p
      }))
      if (window.changeThread) document.querySelectorAll('div').forEach(row=>row.__reactProps$fixture.message.conversationId='70002')
    }
    editor.onkeydown=e=>{
      if (!e.isTrusted || e.key!=='Enter') return
      e.preventDefault()
      window.submissions++
      const text=[...editor.children].map(p=>p.textContent.replace(/\uFEFF/g,'')).join('\n')
      const row=add('70001','native','0',text)
      editor.replaceChildren()
      setTimeout(()=>row.serverId='803',90)
    }
  })
  const reply='第一段\n\n第二段\n\n第三段'
  assert.deepEqual(await web.send('10001','70001',reply,'five'),{state:'ACCEPTED',server:'803',send:'five'})
  await page.evaluate(()=>window.changeThread=true)
  assert.equal((await web.send('10001','70001',reply,'six')).webIssue,'COMPOSE')
  assert.equal(await page.evaluate(()=>window.submissions),3)
  assert.equal(await web.surface('10001'),undefined)
  assert.equal(web.issue,'DRAFT')
  await page.reload()
  await page.evaluate(()=>window.fast='old')
  assert.equal((await web.send('10001',direct,'test','seven')).state,'UNKNOWN')
  await page.evaluate(()=>window.fast='now')
  assert.deepEqual(await web.send('10001',direct,'test','eight'),{state:'ACCEPTED',server:'802',send:'eight'})
  for (const changed of ['第一段第二段','第一段\n第三段','第一段\n\n第二段']) {
    const result=await web.send('10001',direct,'第一段\n第二段','changed',null,async()=>{
      await page.fill('textarea',changed)
      return true
    })
    assert.equal(result.webIssue,'COMPOSE')
    assert.equal(await page.inputValue('textarea'),changed)
    await page.fill('textarea','')
  }
  assert.equal(await page.evaluate(()=>window.submissions),2)
})

test('only a matching delayed outgoing echo can settle a pending web operation',async t=>{
  const log=new Journal(':memory:')
  t.after(()=>log.db.close())
  await log.submit('op','70001','draft',async()=>{
    log.pending('op','70001','client')
    throw Error('lost browser')
  })
  const echo={id:'235',thread:'70001',text:'draft',outgoing:true}
  for (const mismatch of [{id:'0'},{thread:'other'},{text:'other'},{outgoing:false}])
    log.confirmEcho({...echo,...mismatch},'client')
  log.confirmEcho(echo,'other')
  assert.equal(log.lookup('op','70001').state,'UNKNOWN')
  log.confirmEcho(echo,'client')
  const replay=await log.submit('op','70001','draft',()=>assert.fail('duplicate'))
  assert.deepEqual(replay,{state:'ACCEPTED',server:'235',send:'op'})
})

test('background startup stops after bounded failures',async()=>{
  const web=new WebSender()
  let calls=0
  web.open=async()=>{ calls++; throw Error('missing browser') }
  for (let n=0;n<5;n++) {
    web.retryAt=0
    web.start()
    await web.opening
  }
  assert.equal(web.issue,'UNAVAILABLE')
  assert.equal(calls,3)
})

test('an empty background inbox reloads at most once and leaves interactive pages alone',
    {skip:!process.env.LINKMIND_CHROMIUM},async t=>{
  const {chromium}=await import('../../../frontend/node_modules/playwright-core/index.mjs')
  const browser=await chromium.launch({executablePath:process.env.LINKMIND_CHROMIUM,chromiumSandbox:true})
  t.after(()=>browser.close())
  const web=new WebSender()
  const page=web.page=await browser.newPage({serviceWorkers:'block'})
  let loads=0
  await page.route('**/*',route=>{
    if (route.request().resourceType()==='document') loads++
    return route.fulfill({contentType:'text/html',body:'<main></main>'})
  })
  await page.goto('https://www.douyin.com/chat')
  async function inspect(time) {
    await web.surface('10001')
    await web.recoverInbox(time)
    return web.issue
  }
  assert.equal(await inspect(0),'LOADING')
  for (const content of ['<textarea>mine</textarea>','<div role="dialog">verify</div>','<canvas></canvas>']) {
    await page.evaluate(html=>document.body.innerHTML=html,content)
    await inspect(11000)
    assert.equal(loads,1)
  }
  await page.evaluate(()=>document.body.replaceChildren())
  assert.equal(await inspect(12000),'LOADING')
  await page.waitForLoadState()
  await inspect(15000)
  assert.equal(await inspect(22000),'ROWS')
  assert.equal(loads,2)
})

test('login QR is only exposed on a dedicated login surface', {skip:!process.env.LINKMIND_CHROMIUM},async t=>{
  const {chromium}=await import('../../../frontend/node_modules/playwright-core/index.mjs')
  const browser=await chromium.launch({executablePath:process.env.LINKMIND_CHROMIUM,chromiumSandbox:true})
  t.after(()=>browser.close())
  const web=new WebSender()
  const page=web.page=await browser.newPage({serviceWorkers:'block'})
  await page.route('**/*',route=>route.fulfill({contentType:'text/html',body:
    '<div data-e2e="login-qrcode"><canvas width="128" height="128"></canvas></div>'}))
  await page.goto('https://test.invalid/chat')
  assert.equal(await web.loginCode(),undefined)
  await page.goto('https://www.douyin.com/chat')
  assert.ok((await web.loginCode()).startsWith('iVBOR'))
  await page.evaluate(()=>document.body.dataset.e2e='message-item')
  assert.equal(await web.loginCode(),undefined)
})

test('interruption before and after native submission preserves the boundary and prevents retries',async t=>{
  const log=new Journal(':memory:')
  t.after(()=>log.db.close())
  for (const submitted of [false,true]) {
    const id=String(submitted)
    const result=await log.submit(id,'70001','test',async()=>{
      if (submitted) log.submitting(id,'70001',['prior-message'])
      throw Error('interrupted')
    },true)
    assert.equal(result.state,submitted?'UNKNOWN':'FAILED')
    assert.ok(!JSON.stringify(result).includes('prior-message'))
    assert.deepEqual(await log.submit(id,'70001','test',()=>assert.fail('duplicate'),true),result)
  }
})

test('inbox-only bootstrap needs distinct peers and does not authorize editing or submission',
    {skip:!process.env.LINKMIND_CHROMIUM},async t=>{
  const {chromium}=await import('../../../frontend/node_modules/playwright-core/index.mjs')
  const browser=await chromium.launch({executablePath:process.env.LINKMIND_CHROMIUM,chromiumSandbox:true})
  t.after(()=>browser.close())
  const web=new WebSender()
  const page=web.page=await browser.newPage({serviceWorkers:'block'})
  await page.route('**/*',route=>route.fulfill({contentType:'text/html',body:`
    <style>textarea{margin-left:50%}</style><textarea></textarea>
    <button data-e2e="conversation-item"><span>same</span></button>
    <button data-e2e="conversation-item">same</button>
    <script>
      window.clicks=0
      document.querySelector('button').onclick=()=>window.clicks++
    </script>`}))
  await page.goto('https://www.douyin.com/chat')
  assert.equal(await web.surface('10001'),undefined)
  assert.equal(web.issue,'INBOX_FIELDS')
  const target='0:1:10001:20002'
  await page.evaluate(id=>{
    document.querySelector('span').__reactProps$test={item:{conversationId:id}}
    document.querySelectorAll('button')[1].dataset.conversationId='0:1:20002:10001'
  },target)
  assert.equal(await web.surface('10001'),undefined)
  assert.equal(web.issue,'INBOX_IDENTITY')
  await page.evaluate(()=>document.querySelectorAll('button')[1].dataset.conversationId='0:1:30003:10001')
  assert.equal(await web.surface('20002'),undefined)
  assert.equal(web.issue,'ACCOUNT')
  assert.ok(await web.surface('10001'))
  assert.equal(web.inbox,true)
  assert.equal(await page.evaluate(()=>window.clicks),0)
  assert.equal((await web.send('10001',target,'secret','blocked')).webIssue,'NO_CHAT')
  assert.equal(await page.evaluate(()=>window.clicks),1)
  assert.equal(await page.inputValue('textarea'),'')
  await page.fill('textarea','old draft')
  assert.equal((await web.send('10001',target,'new','draft')).webIssue,'DRAFT')
  assert.equal(await page.evaluate(()=>window.clicks),1)
  assert.equal(await page.inputValue('textarea'),'old draft')
  await page.fill('textarea','')
  await page.evaluate(()=>{
    const item=document.createElement('button')
    item.dataset.e2e='conversation-item'
    item.dataset.conversationShortId='90001'
    item.onclick=()=>{
      window.clicks++
      setTimeout(()=>{
        const row=document.createElement('div')
        row.dataset.e2e='message-item'
        row.__reactProps$test={currentUser:{uid:'10001'},message:{
          conversationId:'0:1:10001:50005',senderId:'50005',serverId:'44',content:'{}'}}
        document.body.appendChild(row)
      },2000)
    }
    document.body.append(item,item.cloneNode())
  })
  const send=()=>web.send('10001','0:1:10001:50005','reply','op',null,async()=>false,undefined,undefined,'90001')
  assert.equal((await send()).webIssue,'AMBIGUOUS')
  assert.equal(await page.evaluate(()=>window.clicks),1)
  await page.evaluate(()=>{
    document.querySelector('button:last-of-type').remove()
    document.querySelector('textarea').oninput=e=>{if(e.target.value)window.typed=e.target.value}
  })
  // A single click, delayed render, full address and current account verified, authorization revoked.
  assert.equal((await send()).webIssue,'AUTH')
  assert.equal(await page.evaluate(()=>window.clicks),2)
  assert.equal(await page.evaluate(()=>window.typed),'reply')
  assert.equal(await page.inputValue('textarea'),'')
})

test('a native row press can mount a new chat frame with identity on the composer',
    {skip:!process.env.LINKMIND_CHROMIUM},async t=>{
  const {chromium}=await import('../../../frontend/node_modules/playwright-core/index.mjs')
  const browser=await chromium.launch({executablePath:process.env.LINKMIND_CHROMIUM,chromiumSandbox:true})
  t.after(()=>browser.close())
  const web=new WebSender()
  const page=web.page=await browser.newPage({serviceWorkers:'block'})
  const thread='0:1:10001:20002'
  await page.route('**/*',route=>route.fulfill({contentType:'text/html',body:
    route.request().url().endsWith('/chat') ? `
    <button data-conversation-id="${thread}">same</button>
    <button data-conversation-id="0:1:10001:30003">same</button>
    <script>
      window.presses=0
      document.querySelector('button').onpointerdown=e=>{
        if (!e.isTrusted) return
        window.presses++
        const pane=document.createElement('iframe')
        pane.src='/pane'
        document.body.appendChild(pane)
      }
    </script>` : `
    <textarea style="margin-left:35%"></textarea>
    <script>
      const editor=document.querySelector('textarea')
      editor.__reactProps$fixture={currentUser:{uid:'10001'},currentConversation:{conversationId:'${thread}'}}
      window.sent=[]
      editor.onkeydown=e=>{
        if (!e.isTrusted || e.key!=='Enter') return
        e.preventDefault()
        window.sent.push(editor.value)
        const row=document.createElement('div')
        row.dataset.e2e='message-item'
        row.__reactProps$fixture={message:{isSelf:true,senderId:'10001',conversationId:'${thread}',
          clientMessageId:'fresh',serverId:'9001',createTime:Date.now(),parsedContent:{text:editor.value}}}
        document.body.appendChild(row)
        editor.value=''
      }
    </script>`}))
  await page.goto('https://www.douyin.com/chat')
  assert.deepEqual(await web.send('10001',thread,'one','op'),{state:'ACCEPTED',send:'op',server:'9001'})
  assert.equal(await page.evaluate(()=>window.presses),1)
  const pane=page.frames().find(f=>f.url().endsWith('/pane'))
  assert.deepEqual(await pane.evaluate(()=>window.sent),['one'])
  assert.equal(await web.lookup('10001',null,thread,'fresh'),'9001')
  await pane.evaluate(()=>document.querySelector('textarea').__reactProps$fixture.currentConversation.conversationId='0:1:10001:30003')
  assert.equal((await web.send('10001',thread,'never','wrong')).webIssue,'MULTIPLE')
  assert.deepEqual(await pane.evaluate(()=>window.sent),['one'])
})

test('cached outbound evidence is only authoritative with a matching original client key',async t=>{
  const log=new Journal(':memory:')
  t.after(()=>log.db.close())
  const since=Date.now()-1000
  const row={outgoing:true,thread:'room',text:'hello',id:'123',client:'c1',createdAt:new Date().toISOString()}
  await log.submit('op','room','hello',async()=>({state:'UNKNOWN',send:'op'}))
  for (const other of [{outgoing:false},{thread:'other'},{text:'other'},{createdAt:new Date(0).toISOString()}])
    assert.ok(!log.reconcile('op','room',since,[{...row,...other}]).matchingOutgoing)
  assert.ok(!log.reconcile('op','room',since,[row,{...row,id:'124'}]).matchingOutgoing)
  assert.deepEqual(log.reconcile('op','room',since,[row]),{state:'UNKNOWN',send:'op',matchingOutgoing:true})
  log.pending('op','room','c1')
  assert.equal(log.reconcile('op','room',since,[{...row,client:'c2'}]).state,'UNKNOWN')
  assert.deepEqual(log.reconcile('op','room',since,[row]),{state:'ACCEPTED',server:'123',send:'op'})
})
