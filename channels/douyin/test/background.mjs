// Disposable replay bundle only. No network, no login data.
import {chromium as engine} from 'playwright-core'
import {appendFileSync,existsSync} from 'node:fs'

export const chromium={
  async launchPersistentContext(profile,options) {
    if (!options.headless || !options.chromiumSandbox) throw Error('Expected background browser')
    const ctx=await engine.launchPersistentContext(profile,{...options,channel:undefined,
      executablePath:'CHROME',serviceWorkers:'block'})
    await ctx.exposeFunction('outbound',id=>appendFileSync('../browser-sent',id+'\n'))
    let stall=existsSync('../browser-sent')
    await ctx.route('**/*',route=>{
      if (stall && route.request().resourceType()==='document') {
        stall=false
        appendFileSync('../stalled','1')
        return route.fulfill({contentType:'text/html',body:'<main aria-busy="true"></main>'})
      }
      return route.fulfill({contentType:'text/html',body:`
      <style>textarea{margin-left:50%}</style>
      <div data-e2e="chat-header">Current chat</div>
      <textarea>${existsSync('../browser-sent')?'':'saved draft'}</textarea>
      <script>
      const header=document.querySelector('div')
      const input=document.querySelector('textarea')
      // The web composer folds empty paragraphs and leaves a caret marker on each line.
      input.oninput=()=>{
        input.value=input.value.split(/\\n+/).map(line=>line+'\\u200B').join('\\n')
      }
      const direct='0:1:10001:20002'
      // On restore there is only an inbox, without a selected chat or any message rows.
      if (input.value) header.__reactProps$test={currentUser:{uid:'10001'},conversation:{id:direct}}
      for (const id of [direct,'0:1:40004:10001','70001']) {
        const item=document.createElement('button')
        item.dataset.e2e='conversation-item'
        item.__reactProps$test={conversation:{id}}
        item.textContent='same name'
        item.onpointerdown=e=>{
          if (!e.isTrusted) return
          document.querySelectorAll('p').forEach(el=>el.remove())
          header.__reactProps$test={currentUser:{uid:'10001'},conversation:{id}}
        }
        document.body.appendChild(item)
      }
      input.onkeydown=e=>{
        if (!e.isTrusted || e.key!=='Enter') return
        e.preventDefault()
        const id=header.__reactProps$test.conversation.id
        const row=document.createElement('p')
        row.dataset.e2e='message-item'
        row.textContent=input.value
        const message={isSelf:true,senderId:'10001',conversationId:id,clientMessageId:crypto.randomUUID(),
            serverId:'0',parsedContent:{text:input.value.replaceAll('\\u200B','')}}
        row.__reactProps$test={message}
        document.body.appendChild(row)
        input.value=''
        window.outbound(id)
        setTimeout(()=>message.serverId=String(Date.now()),id===direct?130:1200)
      }
      </script>`})
    })
    return ctx
  }
}
