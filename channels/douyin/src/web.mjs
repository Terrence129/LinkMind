import {createHash} from 'node:crypto'

// The dedicated browser owns its login. Only stable IDs and the proposed text cross this boundary.
// Selectors and identity fields follow the chat/inbox observations in douyin-agent-bridge.
export function chatSurface({uid,imUid,thread,shortId,action,text,prior=[]}) {
  const reject=reason=>['status','inspect','select'].includes(action) ? reason : null
  if (!['https://www.douyin.com','https://douyin.com'].includes(location.origin) ||
      (window===top && !/^\/chat(?:\/|$)/.test(location.pathname))) return reject('PAGE')
  const visible = selector => [...document.querySelectorAll(selector)].filter(e=>e.getClientRects().length)
  const id = value => typeof value==='number' && !Number.isSafeInteger(value) ? '' : String(value??'')
  function* props(node) {
    for (let depth=0;node && depth<8;node=node.parentElement,depth++) {
      for (const key of Object.keys(node).filter(k=>/^__react(?:Props|Fiber)\$/.test(k))) {
        let f=node[key]
        for (let i=0;f && i<15;i++,f=f.return) yield f.memoizedProps || f
      }
    }
  }
  const accounts=new Set()
  function identify(p) {
    for (const user of [p.currentUser,p.loginUser,p.selfUser]) {
      const value=id(user?.uid)
      if (value) accounts.add(value)
    }
  }
  const messages=[]
  const own=new Set([uid,imUid].filter(Boolean))
  const messageRows=visible('[class*="MessageBoxContentrowBox"],[class*="MessageBoxContentcolumnBox"],[class*="messageMessageBoxcontentBox"],[data-e2e*="message-item"]')
  for (const row of messageRows) {
    for (const p of props(row)) {
      identify(p)
      const m=p.message || p.msg || p.data?.message || p.item?.message
      if (!m || typeof m!=='object' || !(m.content || m.parsedContent || m.messageId || m.serverId || m.clientMessageId)) continue
      const target=id(m.conversationId || m.conversation_id || m.conversation?.id)
      const sender=id(m.sender?.uid || m.sender?.id || m.senderId || m.senderUserId || m.fromUserId || m.sender)
      const container=row.closest('[class*="MessageBoxContentrowBox"],[class*="messageMessageBoxcontentBox"],[data-e2e*="message-item"]') || row
      const side=container.dataset.direction || container.dataset.side
      const flag=[m.isSelf,m.isFromMe,m.isMyMessage,m.isFromSelf].find(v=>typeof v==='boolean')
      const outbound=['out','outgoing','right','self'].includes(side)
      const inbound=['in','incoming','left'].includes(side)
      if ((flag===true && inbound) || (flag===false && outbound)) return reject('CONFLICT')
      const self=flag ?? (outbound ? true : inbound ? false : undefined)
      const server=id(m.serverId || m.serverMessageId || m.server_message_id)
      const client=id(m.clientMessageId || m.client_message_id || m.clientId)
      if (!target || !sender) return reject('FIELDS')
      if (self===true && !own.has(sender)) return reject('ACCOUNT')
      if (self===false && own.has(sender)) return reject('CONFLICT')
      let body=m.parsedContent
      try { body ??= typeof m.content==='string' ? JSON.parse(m.content) : m.content } catch {}
      const time=Number(m.createTime ?? m.create_time ?? m.createdAt)
      const created=time<1e11 ? time*1000 : time
      messages.push({sender,target,self,server,client,created,match:body?.text===text})
      break
    }
  }
  // The inbox can mount before any chat is selected. Read only stable conversation
  // addresses from actual list rows, never a display name or a message preview.
  function conversation(el) {
    const addresses=new Set(),shorts=new Set()
    if (el.dataset.conversationShortId) shorts.add(el.dataset.conversationShortId)
    if (el.dataset.conversationId) addresses.add(el.dataset.conversationId)
    for (const node of [el,...Array.from(el.querySelectorAll('*')).slice(0,12)]) {
      for (const p of props(node)) {
        const c=p.conversation || p.conv || p.conversationInfo || p.data?.conversation || p.item?.conversation
        const key=id(c?.conversationId || c?.conversation_id || p.conversationId || p.conversation_id ||
          p.data?.conversationId || p.item?.conversationId || c?.id)
        const short=id(c?.conversationShortId || c?.conversation_short_id || c?.shortId ||
          p.conversationShortId || p.conversation_short_id || p.item?.conversationShortId || p.data?.conversationShortId)
        if (key) addresses.add(key)
        if (short) shorts.add(short)
        if (key || short) break
      }
    }
    const address=addresses.size===1 ? [...addresses][0] : ''
    // A short SDK address may locate a row. Only the full ID can verify the open chat.
    const matches=addresses.size<=1 && shorts.size<=1 && (!shortId || !shorts.size || shorts.has(shortId)) &&
      (address===thread || (!!shortId && shorts.has(shortId) && (!address || address===shortId)))
    return {address,matches}
  }
  const rowSelector='[class*="conversationConversationItemwrapper"],[data-e2e*="conversation-item"]'
  const headerSelector='[data-e2e="chat-header"],.RightPanelHeadertitle,[class*="box-header-name"],[class*="conversation-title"]'
  const list=visible(rowSelector+',[data-conversation-id]')
    .filter(el=>!el.closest('[data-e2e*="message-item"],[class*="MessageBoxContent"],[contenteditable="true"],textarea') &&
      (el.matches(rowSelector) || !el.closest(headerSelector)))
  const entries=list.map(el=>({el,...conversation(el)}))
  const editors=visible('[contenteditable="true"],textarea').filter(e=>
    e.getBoundingClientRect().left>innerWidth*.25 || e.matches('[data-slate-editor="true"]'))
  const targets=new Set(messages.map(m=>m.target))
  // Only the conversation pane can prove selection. List props often describe a different row.
  for (const el of [...visible(headerSelector),...editors]) {
    if (el.closest(rowSelector+',[data-e2e*="message-item"]')) continue
    if (el.dataset.conversationId) targets.add(el.dataset.conversationId)
    for (const p of props(el)) {
      identify(p)
      for (const c of [p.currentConversation,p.activeConversation,p.conversation,p.conv,p.conversationInfo]) {
        const key=id(c?.conversationId || c?.conversation_id || c?.id)
        if (key) targets.add(key)
      }
      const active=id(p.currentConversationId || p.activeConversationId || p.conversationId || p.conversation_id)
      if (active) targets.add(active)
    }
  }
  for (const el of visible('[data-e2e="user-info"],[data-e2e="user-avatar"]')) {
    for (const p of props(el)) identify(p)
  }
  if ([...accounts].some(a=>!own.has(a))) return reject('ACCOUNT')
  // A single 0:1:a:b pair is symmetric. Only two distinct peers with exactly
  // one common endpoint can identify the account. Re-evaluate for every action.
  const pairs=entries.map(({address})=>/^0:1:([1-9]\d{0,39}):([1-9]\d{0,39})$/.exec(address))
    .filter(pair=>pair && pair[1]!==pair[2])
  let inboxVerified=false
  if (pairs.length) {
    const common=pairs[0].slice(1).filter(user=>pairs.every(pair=>pair[1]===user || pair[2]===user))
    if (!common.some(user=>own.has(user))) return reject('ACCOUNT')
    inboxVerified=common.length===1
  }
  if (!messages.length && messageRows.length) return reject('FIELDS')
  const verified=accounts.size || messages.some(m=>m.self===true && own.has(m.sender))
  // List evidence allows navigation only. Never compose, clear or confirm from it.
  if (!verified && !(inboxVerified && (action==='status' || action==='select'))) {
    if (messages.length || targets.size) return reject('IDENTITY')
    if (action==='inspect' && list.length) return 'NO_CHAT'
    if (list.length) return reject(entries.some(e=>e.address) ? 'INBOX_IDENTITY' : 'INBOX_FIELDS')
    return reject('ROWS')
  }
  const rows=[...new Map(messages.map(m=>[m.client || m.server || m,m])).values()]
  if (targets.size>1) return reject('MULTIPLE')
  // Slate renders placeholders and caret markers as DOM text, and innerText adds
  // visual line breaks between paragraphs. Preserve actual blank lines.
  function draft(el) {
    if (el.value!=null) return el.value
    const copy=el.cloneNode(true)
    copy.querySelectorAll('[data-slate-placeholder],[data-slate-zero-width]').forEach(n=>n.remove())
    const blocks=[...copy.childNodes]
    if (blocks.length && blocks.every(n=>n.matches?.('[data-slate-node="element"],p,div'))) {
      return blocks.map(n=>{
        if (n.children.length===1 && n.firstChild?.tagName==='BR') return ''
        n.querySelectorAll('br').forEach(br=>br.replaceWith('\n'))
        return n.textContent
      }).join('\n')
    }
    if (el.querySelector('[data-slate-placeholder],[data-slate-zero-width]')) return copy.textContent
    return el.innerText
  }
  const normalize=s=>s.replace(/\r\n?/g,'\n').replace(/[\u200B\uFEFF]/g,'').trim()
  const occupied=()=>editors.some(e=>normalize(draft(e)) || e.querySelector('img,[data-slate-void="true"]')) ||
    visible('[class*="quotePreview" i],[data-e2e*="quote-preview"],[class*="uploadPreview" i]').length
  if (action==='status') {
    if (occupied()) return 'DRAFT'
    if (!verified || !targets.size) return entries.some(e=>e.address || e.matches) ? 'INBOX' : 'ROWS'
    return true
  }
  if (action==='select' && occupied()) return 'DRAFT'
  if (action==='select' && targets.has(thread)) return true
  if (action==='select') {
    const matches=entries.filter(item=>item.matches)
    const choices=matches.filter(a=>!matches.some(b=>b!==a && b.el.contains(a.el))).map(item=>item.el)
    if (!choices.length) {
      for (let el=list[0]?.parentElement;el && el!==document.body;el=el.parentElement) {
        if (el.scrollHeight<=el.clientHeight || !['scroll','auto'].includes(getComputedStyle(el).overflowY)) continue
        const last=el.scrollTop
        el.scrollTop=prior.length ? last+Math.max(1,el.clientHeight*0.8) : 0
        return !prior.length || el.scrollTop!==last ? 'scroll' : 'end'
      }
    }
    if (!choices.length) return 'end'
    if (choices.length!==1) return 'AMBIGUOUS'
    return choices[0]
  }
  if (action==='draft' && targets.size===1) thread=[...targets][0]
  if (!targets.has(thread)) return reject(targets.size ? 'WRONG_CHAT' : 'NO_CHAT')
  if (action==='inspect') return occupied() ? 'DRAFT' : editors.length===1 ? true : 'EDITOR'
  if (action==='lookup') {
    const match=rows.filter(m=>m.self===true && own.has(m.sender) && m.client===prior[0])
    return match.length===1 ? match[0].server : null
  }
  if (action==='receipt') {
    const fresh=rows.filter(m=>m.self===true && own.has(m.sender) && m.match && m.client &&
      !prior.clients.includes(m.client) && (!m.server || m.server==='0' || !prior.servers.includes(m.server)))
    if (fresh.length!==1) return null
    const {client,server,created}=fresh[0]
    // Fast acknowledgements can arrive before the first render of a pending bubble.
    // Require a newly created row and a cleared, unique composer in the original chat.
    const immediate=created>=prior.at && created<=Date.now() && editors.length===1 && !occupied()
    return {client,server,immediate}
  }
  const editor=editors[0]
  if (editors.length!==1 || editor.querySelector('img,[data-slate-void="true"]') ||
      visible('[class*="quotePreview" i],[data-e2e*="quote-preview"],[class*="uploadPreview" i]').length) return null
  const value=()=>normalize(draft(editor))
  if (action==='draft' && value()) return {thread,text:draft(editor)}
  if (action==='clear' && value() && draft(editor)===text) {
    editor.focus()
    if (document.activeElement!==editor || draft(editor)!==text) return false
    if (editor.tagName==='TEXTAREA') editor.select()
    else window.getSelection().selectAllChildren(editor)
    return document.execCommand('delete') && !value()
  }
  if (action==='check') return !value()
  if (action==='compose' && !value()) {
    editor.focus()
    return document.activeElement===editor && !value()
  }
  if (action==='submit' && document.activeElement===editor && value()===normalize(text))
    return {clients:rows.map(m=>m.client),servers:rows.map(m=>m.server),at:Date.now()}
  return null
}

const navigationTimeout=10000

export class WebSender {
  failures=0
  retryAt=0
  visible=false

  start() {
    if (this.opening || this.closed || this.failures>=3 || Date.now()<this.retryAt ||
        (this.page && !this.page.isClosed())) return
    this.issue='STARTING'
    this.opening=this.open().catch(async()=>{
      await this.context?.close().catch(()=>{})
      this.issue='UNAVAILABLE'
      this.retryAt=Date.now()+3000*2**this.failures++
    }).finally(()=>{this.opening=null})
  }

  async open() {
    if (this.page && !this.page.isClosed()) return
    const {chromium}=await import('./playwright-core/index.mjs')
    await this.context?.close()
    this.context=await chromium.launchPersistentContext('web-login',{channel:'chrome',headless:!this.visible,
      chromiumSandbox:true,timeout:12000,acceptDownloads:false})
    this.page=this.context.pages()[0] || await this.context.newPage()
    const context=this.context
    this.page.on('crash',()=>void context.close().catch(()=>{}))
    await this.page.goto('https://www.douyin.com/chat',{waitUntil:'commit',timeout:navigationTimeout})
  }

  async close() {
    this.closed=true
    await this.opening
    await this.context?.close()
  }

  // A committed navigation can leave the background shell mounted without a chat.
  // Allow one normal load and one reload. Never navigate a verification or editing surface.
  async recoverInbox(now=Date.now()) {
    if (this.visible || this.issue!=='ROWS') {
      this.stalledAt=undefined
      return
    }
    this.stalledAt??=now
    const elapsed=now-this.stalledAt
    if (elapsed>=2*navigationTimeout) return
    this.issue='LOADING'
    if (elapsed<navigationTimeout || this.reloaded) return
    const page=this.page
    if (!await page.evaluate(()=>{
      const guarded='textarea,[contenteditable],input:not([type="hidden"]),dialog,[role="dialog"],iframe,canvas,'+
        '[data-e2e*="login"],[data-e2e*="captcha"],[data-e2e*="conversation-item"],[data-e2e*="message-item"]'
      return window===top && ['https://www.douyin.com','https://douyin.com'].includes(location.origin) &&
        location.pathname==='/chat' && document.readyState!=='loading' &&
        ![...document.querySelectorAll(guarded)].some(el=>el.getClientRects().length)
    })) return
    this.reloaded=true
    await page.reload({waitUntil:'commit',timeout:navigationTimeout})
  }

  async loginCode() {
    const trusted=url=>['https://www.douyin.com','https://douyin.com'].includes(new URL(url).origin)
    if (!this.page || this.page.isClosed() || this.visible || !trusted(this.page.url())) return
    // Only expose the platform login element. Never capture chat images or the viewport.
    const codes=[]
    for (const frame of this.page.frames()) {
      if (!trusted(frame.url())) continue
      const code=frame.locator('[data-e2e="login-qrcode"] :is(img,canvas), [class*="login" i] [class*="qrcode" i] :is(img,canvas)')
      if (await code.count()===1 && await code.isVisible() &&
          await code.evaluate(el=>!el.closest('[data-e2e*="message"],[class*="MessageBox"]'))) codes.push(code)
    }
    if (codes.length!==1) return
    const box=await codes[0].boundingBox()
    if (!box || box.width<80 || box.width>500 || Math.abs(box.width-box.height)>12) return
    const png=await codes[0].screenshot({type:'png',timeout:900})
    if (png.length<350000) return png.toString('base64')
  }

  async draft(uid,imUid,clear,token) {
    const frame=await this.surface(uid,imUid,true)
    if (!frame || this.issue!=='DRAFT') return {}
    const current=await frame.evaluate(chatSurface,{uid,imUid,action:'draft'})
    if (!current || current.text.length>16000) return {}
    const key=createHash('sha256').update(JSON.stringify(current)).digest('hex')
    if (!clear) return {ok:true,token:key,text:current.text}
    if (key!==token) return {}
    const ok=await frame.evaluate(chatSurface,{uid,imUid,...current,action:'clear'})
    await this.page.waitForTimeout(100)
    return {ok:!!ok && !!await frame.evaluate(chatSurface,{uid,imUid,thread:current.thread,action:'check'})}
  }

  async lookup(uid,imUid,thread,client) {
    const frame=await this.surface(uid,imUid,true)
    return frame?.evaluate(chatSurface,{uid,imUid,thread,action:'lookup',prior:[client]})
  }

  async surface(uid,imUid,allowDraft=false) {
    if (this.opening || this.failures && (!this.page || this.page.isClosed())) return
    let draft=false
    this.inbox=false
    this.issue='CLOSED'
    if (!this.page || this.page.isClosed()) return
    this.issue='PAGE'
    const url=new URL(this.page.url())
    if (!['https://douyin.com','https://www.douyin.com'].includes(url.origin) || !/^\/chat(?:\/|$)/.test(url.pathname)) return
    const matches=[],inboxes=[]
    this.navigation=null
    for (const f of this.page.frames()) {
      if (!/^https:\/\/(www\.)?douyin\.com\//.test(f.url())) continue
      if (f.parentFrame() && !await (await f.frameElement()).isVisible()) continue
      const result=await f.evaluate(chatSurface,{uid,imUid,action:'status'})
      if (result==='DRAFT' && allowDraft) { draft=true; matches.push(f) }
      else if (result==='INBOX') inboxes.push(f)
      else if (result===true) matches.push(f)
      else if (result==='DRAFT' || result==='ACCOUNT' || result==='CONFLICT' || result==='MULTIPLE') {
        this.issue=result
        return
      } else if (result!=='ROWS' || this.issue==='PAGE') this.issue=result
    }
    if (matches.length>1 || inboxes.length>1) { this.issue='MULTIPLE'; return }
    if (matches.length || inboxes.length) {
      this.navigation=inboxes[0]
      this.inbox=!matches.length
      this.failures=0
      this.reloaded=false
      this.stalledAt=undefined
      this.issue=draft ? 'DRAFT' : undefined
      return matches[0] || this.navigation
    }
  }

  async send(uid,thread,text,send,imUid,authorize=async()=>true,pendingId=()=>{},submitting=()=>{},shortId) {
    const failed={state:'FAILED',send,webBlocked:true}
    if (this.visible) return {...failed,webIssue:'AUTH'}
    const unknown={state:'UNKNOWN',send}
    let frame=await this.surface(uid,imUid)
    if (!frame || !text) return {...failed,webIssue:this.issue}
    const run=(action,prior)=>frame.evaluate(chatSurface,{uid,imUid,thread,shortId,text,action,prior})
    const list=this.navigation || frame
    // Keep the exact matched element. A synthetic DOM click omits pointer events.
    const select=async prior=>{
      const choice=await list.evaluateHandle(chatSurface,{uid,imUid,thread,shortId,action:'select',prior})
      try {
        const row=choice.asElement()
        if (!row) return await choice.jsonValue()
        await row.click({timeout:2500})
        return 'switch'
      } catch { return 'CLICK' }
      finally { await choice.dispose() }
    }
    let selection=list!==frame && await run('inspect')===true ? true : await select()
    let end=0
    for (let i=0;i<32 && (selection==='scroll' || selection==='end');i++) {
      end=selection==='end' ? end+1 : 0
      if (end>3) break
      await this.page.waitForTimeout(end ? 250 : 120)
      selection=await select([i])
    }
    if (selection==='scroll' || selection==='end') return {...failed,webIssue:'NOT_LISTED'}
    if (selection!=='switch' && selection!==true) return {...failed,webIssue:selection || 'TARGET'}
    // The chat may mount in a different frame. Never click again or compose in the list.
    let check
    for (let i=0;i<=28;i++) {
      if (i) await this.page.waitForTimeout(150)
      frame=await this.surface(uid,imUid)
      check=frame ? await run('inspect') : this.issue
      if (check===true || ['ACCOUNT','CONFLICT','DRAFT'].includes(check)) break
    }
    if (check!==true) return {...failed,webIssue:check || 'SWITCH'}
    if (!await run('compose')) return {...failed,webIssue:'EDITOR'}
    await this.page.keyboard.insertText(text)
    // Wait for the controlled editor to render, then verify identity, target,
    // focus and full draft again before the single native Enter.
    await this.page.waitForTimeout(120)
    if (!await authorize()) {
      if (!this.visible && await run('submit')) await run('clear')
      return {...failed,webIssue:'AUTH'}
    }
    const before=await run('submit')
    if (!before) return {...failed,webIssue:'COMPOSE'}
    submitting(before)
    await this.page.keyboard.press('Enter')
    // Follow one new client ID through either a pending bubble or a fast acknowledgement.
    // Text, a matching historical row or an empty composer alone cannot establish acceptance.
    let pending
    for (let i=0;i<7;i++) {
      const row=await run('receipt',before)
      if (row && !pending && (!row.server || row.server==='0' || row.immediate)) { pending=row.client; pendingId(pending) }
      if (pending && row?.client===pending && /^[1-9]\d{0,39}$/.test(row.server))
        return {state:'ACCEPTED',send,server:row.server}
      await this.page.waitForTimeout(80)
    }
    return pending ? {...unknown,client:pending} : unknown
  }
}
