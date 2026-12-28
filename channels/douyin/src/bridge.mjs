import {ContactDirectory,eligible,restoreFriend} from './directory.mjs'
import {accountId, directMedia, envelope, receipt, threadId} from './content.mjs'
import {WebSender} from './web.mjs'
import {Profiles,label} from './profiles.mjs'

// Same wire format as ChannelInbox.linkCode. Exclude codes from both preview and unread IDs.
const pairingCode = m => /^LinkMind-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(m.text.trim())

function transient(error) {
  const code=error?.cause?.code ?? error?.code
  return ['ECONNRESET','ECONNABORTED','ETIMEDOUT','EAI_AGAIN','ENOTFOUND','UND_ERR_CONNECT_TIMEOUT',
    'UND_ERR_SOCKET','UND_ERR_HEADERS_TIMEOUT'].includes(code) ||
    (error?.kind==='http' && [502,503,504].includes(error.status))
}

export class Bridge {
  state = 'STARTING'
  revision = 0
  gap = false
  incomplete = false
  recovered = new Map()
  recovery = null
  qr = null
  lastReceived = null
  restricted = false

  constructor(client, expected, openJournal, restore = false) {
    this.gap = restore
    this.client = client
    this.account = client.createAccount(restore ? {accountId: expected} : {login:{method:'qr'}})
    const a = this.account
    let challenge
    // Never forward raw errors, login URLs or challenge tokens.
    let polling=false
    const fail = error => {
      challenge = null
      this.verifyLogin=null
      this.qr = null
      if (['VERIFY','VERIFYING'].includes(this.state)) this.state = 'VERIFY_FAILED'
      else if (this.state==='STARTING' && !restore) {
        if (error?.name==='PassportRequestError') this.state='QR_REJECTED'
        else if (error?.name==='DouyinResponseError') this.state='QR_RESPONSE'
        else if (transient(error)) this.state='QR_NETWORK'
        else this.state='QR_FAILED'
      } else if (this.state==='SCAN' || this.state==='SCANNED') this.state='QR_INTERRUPTED'
      else if (['STARTING','QR_RETRY','AUTHENTICATING','ONLINE','RECONNECTING'].includes(this.state)) this.state='LOGIN_REQUIRED'
    }
    // The account emits the specific error before Client.login rejects with an AggregateError.
    let loginError
    client.on('system.login.error',({account,error})=>{ if (account===a) loginError=error })
    client.on('system.login.qrcode.status',({account,status})=>{
      if (account!==a || !['SCAN','SCANNED'].includes(this.state)) return
      if (['scanned','2'].includes(status)) { this.state='SCANNED'; this.qr=null }
      if (['refused','5'].includes(status)) { this.state='QR_REFUSED'; this.qr=null }
      if (['expired','4'].includes(status)) { this.state='EXPIRED'; this.qr=null }
    })
    client.on('system.login.qrcode', ({account, qrcodeBase64}) => {
      if (account !== a) return
      if (restore || typeof qrcodeBase64!=='string' || !qrcodeBase64 || qrcodeBase64.length>=500000 ||
          !/^[A-Za-z0-9+/]+=*$/.test(qrcodeBase64)) return fail()
      this.state = 'SCAN'
      this.qr = qrcodeBase64
      // A refreshed code belongs to the SDK's current poll loop.
      if (!polling) {
        polling=true
        account.continueLogin().catch(fail)
      }
    })
    client.on('system.login.verification', async ({verification}) => {
      if (challenge === verification) return
      challenge = verification
      this.state = 'VERIFY'
      this.qr = null
      this.verifyLogin=async()=>{
        if (this.state!=='VERIFY' || challenge!==verification) return
        this.verifyLogin=null
        this.state='VERIFYING'
        try {
          // The SDK owns the loopback page and its short-lived challenge token.
          await verification.open()
          if (challenge !== verification || this.state !== 'VERIFYING') return
          challenge = null
          this.state = this.readyAccount() ? 'ONLINE' : 'AUTHENTICATING'
        } catch {
          if (challenge === verification && this.state === 'VERIFYING') fail()
        }
      }
    })
    client.on('system.offline', fail)
    client.on('system.reconnecting', () => { this.interrupted(); this.state = 'RECONNECTING' })
    client.on('system.online', ({account}) => {
      challenge = null
      this.qr = null
      if (account !== a || !accountId(a.uid) || !accountId(a.imUid) ||
          (expected && a.uid !== expected) || (this.uid && (a.uid !== this.uid || a.imUid !== this.imUid))) {
        this.state = 'ACCOUNT_MISMATCH'
        void client.logout().catch(fail)
        return
      }
      this.historyPages = new Map()
      this.directory = new ContactDirectory(a)
      this.profiles = new Profiles(a)
      this.uid = a.uid
      this.imUid = a.imUid
      this.journal ??= openJournal(this.uid)
      this.restricted ||= this.journal.sdkRestricted?.() ?? false
      this.state = 'ONLINE'
    })
    client.on('message', event => {
      if (!this.ready() || event.account !== a || !this.revision || !['private','group'].includes(event.chatType)) return
      const c = event.chatType === 'group' ? event.group : event.friend && restoreFriend(a,event.friend,event)
      if (!c || !eligible(c) || (event.chatType === 'group') !== Boolean(c.groupId)) return
      const m = envelope(a, c, {msgId:event.serverMessageId, threadId:event.threadId,
        senderUid:event.senderUid, content:event.rawContent, status:event.status,
        createTime:event.createTime, msgType:event.messageType, referenceInfo:event.referenceInfo})
      if (!m || m.incomplete) { this.incomplete = this.gap = true; return }
      if (m.outgoing) {
        this.journal.confirmEcho?.(m,event.clientMessageId)
        return
      }
      this.lastReceived = new Date().toISOString()
      this.journal.remember(m,event.clientMessageId)
      this.journal.append(this.revision, {op:'message', ...m, title:label(c),
        mentioned:!m.share && event.isMentionMe === true,
        mentionsOthers:event.mentions?.some(person=>person.uid!==a.uid && person.uid!==a.imUid) ?? false})
    })
    for (const type of ['notice.message.recall','notice.message.delete']) {
      client.on(type, event => this.invalidate(event.conversationId, event.serverMessageId))
    }
    client.on('notice.message.update', event => this.updated(event.message))
    client.on('notice.message.batch-update', event => {
      // A catch-up page is not evidence that the entire offline interval was read.
      if (!this.gap) this.interrupted()
      if (!this.journal) return
      for (const update of event.updates) for (const row of update.messages) this.updated(row)
      for (const key of event.deletedClientMessageIds) {
        for (const saved of this.journal.byClient(key)) this.invalidate(saved.thread,saved.id)
      }
    })
    // Retry only a transient failure before a code was issued. After that the SDK owns polling.
    const login=async retry=>{
      loginError=null
      try { await client.login() }
      catch (failure) {
        const error=loginError ?? failure?.errors?.[0] ?? failure
        if (!retry || this.state!=='STARTING' || !transient(error)) return fail(error)
        this.state='QR_RETRY'
        await new Promise(resolve=>setTimeout(resolve,1500))
        if (this.state!=='QR_RETRY') return
        this.state='STARTING'
        await login(false)
      }
    }
    void login(!restore)
  }

  interrupted() {
    this.gap=true
    this.recovery=null
  }

  // One bounded page per configuration refresh. Never feed history to the live event queue.
  async recoverPage(job) {
    if (!job?.queue.length || job.busy || !this.ready()) return
    const item=job.queue[0]
    if (item.retryAt>Date.now()) return
    job.busy=true
    try {
      const page=await this.history({thread:item.thread,before:item.cursor,recover:true})
      if (this.recovery!==job || !this.ready()) return
      if (page.source!=='platform') throw Error('History unavailable')
      const boundary=page.messages.findIndex(m=>m.id===item.anchor)
      const fresh=boundary<0 ? page.messages : page.messages.slice(0,boundary)
      const saved=this.recovered.get(item.thread) ?? new Map()
      const cached=new Set(this.contact(item.thread).getCachedHistory(500).map(m=>m.msgId))
      for (const m of fresh) {
        if (cached.has(m.id) || saved.has(m.id)) continue
        if (saved.size>=500) { item.partial=true; break }
        saved.set(m.id,m)
        job.recovered++
      }
      this.recovered.set(item.thread,saved)
      job.queue.shift()
      item.partial ||= page.filtered
      if (boundary>=0) {
        if (!item.partial) job.checked++
      } else if (item.anchor && page.nextCursor && item.seen.size<9 && !item.seen.has(page.nextCursor)) {
        item.seen.add(page.nextCursor)
        item.cursor=page.nextCursor
        job.queue.push(item)
      }
      if (job.checked===job.total && !this.incomplete) this.gap=false
    } catch {
      if (this.recovery!==job) return
      job.queue.shift()
      if (++item.failures<4) {
        item.retryAt=Date.now()+2000*2**item.failures
        job.queue.push(item)
      }
    } finally { job.busy=false }
  }

  updated(row) {
    if (!this.journal || !threadId(row.threadId) || !accountId(row.msgId)) return
    this.recovered.get(row.threadId)?.delete(row.msgId)
    const current = envelope(this.account,{threadId:row.threadId,groupId:row.conversationType===2,
      uid:row.senderUid},row)
    if (this.journal.changed(row.threadId,row.msgId,current)) this.invalidate(row.threadId,row.msgId)
  }

  invalidate(thread, id) {
    if (!this.journal || !threadId(thread)) return
    if (id) this.recovered.get(thread)?.delete(id)
    else this.recovered.delete(thread)
    this.journal.append(0,{op:'change', thread, id:accountId(id)})
  }

  readyAccount() {
    const a = this.account
    return Boolean(this.uid) && a.state === 'online' && this.uid === a.uid && this.imUid === a.imUid
  }

  ready() {
    return this.state === 'ONLINE' && this.readyAccount()
  }

  contacts() {
    return this.directory.contacts()
  }

  contact(thread) {
    return this.contacts().find(c => c.threadId === thread)
  }

  snapshot(c, count=500) {
    const rows=this.normalize(c,c.getCachedHistory(count))
    const saved=this.recovered.get(c.threadId)
    if (!saved?.size) return rows
    const merged=new Map(saved)
    for (const m of rows) merged.set(m.id,m)
    return [...merged.values()].sort((a,b)=>a.createdAt.localeCompare(b.createdAt)).slice(-count)
  }

  normalize(c, rows) {
    return rows.map(row => {
      const message = envelope(this.account,c,row)
      const name = message && c.memberList?.get(message.sender)?.nickname
      if (typeof name === 'string' && !name.includes('\0')) message.senderName = name.slice(0,80)
      return message
    }).filter(Boolean)
  }

  // Never open a conversation as a side effect of an owner read.
  page(c, before, anchor) {
    const rows = this.snapshot(c)
    const end = before ? rows.findIndex(m => m.id === before) : rows.length
    if (end < 0) return {messages:[],partial:true}
    const messages = rows.slice(Math.max(0,end-50),end)
    return {messages:messages.toReversed(), partial:true, nextCursor:end>50 ? messages[0].id : null,
      anchor:anchor ? rows.find(m => m.id === anchor) : null}
  }

  // Owner browsing and authorized recovery use the inbox query directly:
  // opening a conversation or importing its history would change local state.
  async history({thread,before,anchor,recover=false}) {
    const c = this.contact(thread)
    if (!c || !eligible(c) || (c.groupId && (c.groupId !== thread || c.isParticipant !== true))) throw Error('Unavailable conversation')
    const type = c.groupId ? 2 : 1
    const short = c.conversationShortId
    const pages = this.historyPages
    const page = anchor ? pages.get(thread+'/'+anchor) : before
    const local = () => ({...this.page(c,before,anchor),source:'fallback'})
    if (page && accountId(page)) return local()
    const cursor = page?.startsWith('platform:') ? accountId(page.slice('platform:'.length)) : ''
    if (page && !cursor) throw Error('Invalid cursor')
    const im = this.account.im
    let result
    try {
      result = await im.getMessages({threadId:thread,conversationShortId:short,conversationType:type,
        inboxType:c.inboxType ?? 0,count:50,direction:'older',cursor:cursor || undefined})
    } catch { /* Network failures can only fall back on the initial page. */ }
    const current = this.contact(thread)
    if (!this.ready() || pages !== this.historyPages || this.account.im !== im ||
        !current || !eligible(current) || current.conversationShortId !== short ||
        (type===2 ? current.groupId !== thread || current.isParticipant !== true : current.groupId || current.uid !== c.uid))
      throw Error('Conversation changed')
    if (result?.statusCode !== 0 || !Array.isArray(result.messages)) {
      if (cursor) throw Error('Platform page unavailable')
      return local()
    }
    const messages = this.normalize(current,result.messages.filter(row => {
      if (row.threadId !== thread || (row.conversationType != null && row.conversationType !== type) ||
          (row.conversationShortId && row.conversationShortId !== short) || !accountId(row.msgId)) return false
      const cached = current.getCachedMessage?.(row.msgId)
      return !cached?.deleted && cached?.status !== 1
    })).filter(m => !m.incomplete && !pairingCode(m)).sort((a,b)=>b.createdAt.localeCompare(a.createdAt))
    if (recover) {
      const next=result.hasMore && accountId(result.cursor)
      return {source:'platform',messages,filtered:messages.length!==result.messages.length,
        nextCursor:next && next!==cursor ? 'platform:'+next : null}
    }
    // Long-message details re-read their original page. Retain only keys, never message bodies.
    for (const m of messages) {
      const key = thread+'/'+m.id
      pages.delete(key)
      pages.set(key,page || '')
      if (pages.size > 500) pages.delete(pages.keys().next().value)
    }
    const next = result.hasMore && accountId(result.cursor)
    return {source:'platform',messages,partial:true,anchor:anchor ? messages.find(m=>m.id===anchor) : null,
      nextCursor:next && next !== cursor ? 'platform:'+next : null}
  }

  async verify(request) {
    const c = this.contact(request.thread)
    if (!c || !this.ready()) return false
    const list = c.groupId ? await this.account.getGroupList(true) : await this.account.getFriendList()
    const verified = list.find(t => t.threadId===c.threadId && (c.groupId ? eligible(t) : restoreFriend(this.account,t)))
    if (!verified || !this.ready() || (c.groupId ? verified.groupId!==c.groupId || verified.isParticipant!==true : verified.uid!==c.uid)) return false
    const s = request.source
    if (!s) return true
    const original = this.contact(s.thread)
    if (!original) return false
    return this.normalize(original,original.getCachedHistory(500)).some(m => !m.outgoing && !m.incomplete && m.id===s.id &&
      m.sender===s.sender && m.text===s.text && !this.journal.changed(m.thread,m.id,m))
  }

  async handle(r,authorize) {
    if (r.op==='verifyLogin') {
      if (!this.verifyLogin || this.state!=='VERIFY') throw Error('Inactive challenge')
      void this.verifyLogin()
      return {}
    }
    if (r.op === 'status') {
      const verified=this.web && this.ready() && !this.web.visible && await this.web.surface(this.uid,this.imUid).catch(()=>{this.web.issue="READ"; return null})
      if (this.web?.visible) this.web.issue='VERIFYING'
      const webQr=!verified && ['PAGE','ROWS','IDENTITY'].includes(this.web?.issue) && this.ready()
          ? await this.web.loginCode().catch(()=>null) : null
      if (webQr) this.web.issue='LOGIN'
      if (this.web && this.ready() && !verified) await this.web.recoverInbox().catch(()=>{this.web.issue='ROWS'})
      const web = !this.web ? 'OFF' : !verified ? 'UNVERIFIED' : this.web.inbox ? 'INBOX' : 'READY'
      const job=this.recovery
      const recovery=job && {total:job.total,unanchored:job.unanchored,checked:job.checked,pending:job.queue.length,
        recovered:job.recovered,incomplete:this.incomplete}
      return {webQr,visible:this.web?.visible,recovery,state:this.state, uid:this.uid, imUid:this.imUid, qr:this.qr,
        nickname:this.account.nickname?.slice(0,80),
        gap:this.gap, web, webIssue:this.web?.issue, restricted:this.web ? !verified : this.restricted, lastReceived:this.lastReceived}
    }
    if (!this.uid || this.uid!==r.account || this.imUid!==r.identity) throw Error('Wrong account')
    if (r.op === 'receipt') {
      let old=this.journal.lookup(r.operation,r.thread)
      if (old.state!=='UNKNOWN' || !this.ready() || old.send!==r.operation) return old
      const contact=this.contact(r.thread)
      if (contact && (old.client || r.since>0)) {
        const cached=old.client ? [contact.getCachedMessageByClientId(old.client)] : contact.getCachedHistory(500)
        const rows=cached.flatMap(row=>{
          if (row?.status!==0 || !row.clientMessageId || row.threadId!==r.thread) return []
          const m=envelope(this.account,contact,row)
          return m?.outgoing ? [{...m,client:row.clientMessageId}] : []
        })
        old=this.journal.reconcile(r.operation,r.thread,r.since,rows)
      }
      if (!old.client || old.state!=='UNKNOWN' || !this.web) return old
      const server=await this.web.lookup(this.uid,this.imUid,r.thread,old.client).catch(()=>null)
      return this.journal.confirm(r.operation,r.thread,old.client,server)
    }
    if (r.op === 'configure') {
      this.revision = 0
      try { this.journal.ack(r.cursor) }
      catch (error) { this.gap = true; throw error }
      if (this.scopeRevision!==r.revision) {
        this.scopeRevision=r.revision
        this.recovered.clear()
        this.recovery=null
      }
      this.revision = r.revision
      if (this.revision && this.ready()) void this.recoverPage(this.recovery)
      return {needsScope:Boolean(this.gap && !this.recovery && this.revision && this.ready())}
    }
    if (!this.ready()) throw Error('Offline')
    switch (r.op) {
      case 'recover': {
        if (!this.revision || this.revision!==r.revision || this.recovery || !this.gap) return {}
        const queue=r.scope.map(({thread,anchor})=>({thread,anchor,seen:new Set(),failures:0}))
        this.recovery={total:queue.length,unanchored:queue.filter(item=>!item.anchor).length,checked:0,recovered:0,queue}
        void this.recoverPage(this.recovery)
        return {}
      }
      case 'draft': return this.web?.draft(this.uid,this.imUid,r.clear,r.token) ?? {}
      case 'restoreWeb':
      case 'web': {
        if (this.web && (!r.enabled || r.op==='web')) {
          await this.web.close()
          this.web=undefined
        }
        if (r.enabled) {
          if (!this.web) {
            this.web=new WebSender()
            this.web.visible=r.op==='web' && !!r.visible
          }
          if (r.op==='web' || !this.web.visible) this.web.start()
        }
        return {}
      }
      case 'next': return {event:this.journal.next(r.cursor)}
      case 'directory': {
        const d = this.directory
        d.refresh()
        const peers = this.contacts().map(c=>{
          const rows = this.snapshot(c).filter(m=>!pairingCode(m))
          return {thread:c.threadId,uid:c.groupId ? undefined : c.uid,title:label(c),kind:c.groupId?'group':'direct',latest:rows.at(-1),
            faces:this.profiles.directory(c,rows),
            incoming:rows.filter(m=>!m.outgoing && !m.incomplete).map(m=>m.id)}
        })
        return {self:this.profiles.self(),peers,status:d.status(peers.length),group:d.groups.complete,direct:d.friends.complete}
      }
      case 'media': {
        const c=this.contact(r.thread)
        const row=c?.getCachedHistory(500).find(x=>x.msgId===r.message)
        const descriptor=row && eligible(c) && envelope(this.account,c,row)
        if (!descriptor?.media || descriptor.mediaRevision!==r.mediaRevision) throw Error('Missing or changed media')
        const {parseMessageContent}=await import('./sdk/lib/services/im/content.js')
        const {pickImageUrl,decryptImage,sniffImageFormat}=await import('./sdk/lib/services/im/media.js')
        const image=descriptor.media==='image'?parseMessageContent(row.content,row.msgType).image:null
        const url=new URL(image?pickImageUrl(image):directMedia(row.msgType,JSON.parse(row.content)))
        if (url.protocol!=='https:' || url.port || url.username || url.password ||
            !['.douyinpic.com','.byteimg.com','.douyinvod.com'].some(domain=>url.hostname.endsWith(domain))) throw Error('Unsupported host')
        const response=await fetch(url,{redirect:'error',signal:AbortSignal.timeout(8000)})
        if (!response.ok) throw Error('Media unavailable')
        const chunks=[]
        let length=0
        for await (const part of response.body) {
          if ((length+=part.length)>6000000) throw Error('Media too large')
          chunks.push(part)
        }
        const raw=Buffer.concat(chunks)
        const bytes=image?.skey ? decryptImage(raw,image.skey) : raw
        if (!bytes.length || (image && !['jpeg','png','gif','webp'].includes(sniffImageFormat(bytes))) ||
            !this.ready() || this.contact(r.thread)!==c ||
            !c.getCachedHistory(500).some(x=>x.msgId===row.msgId && x.senderUid===row.senderUid && x.content===row.content && !x.deleted))
          throw Error('Unavailable media')
        return {id:r.message,thread:r.thread,media:descriptor.media,name:descriptor.name,data:bytes.toString('base64')}
      }
      case 'members': {
        const group = this.contact(r.thread)
        if (!group?.groupId || group.isParticipant !== true || !eligible(group)) throw Error('Unavailable group')
        const roster = group.getMemberList ? await group.getMemberList() : group.memberList
        if (!roster || !this.ready() || this.uid !== r.account || this.imUid !== r.identity ||
            this.contact(r.thread)?.isParticipant !== true) throw Error('Unavailable roster')
        const members = []
        for (const [uid,member] of roster) {
          if (!accountId(uid) || uid === this.uid || uid === this.imUid || (member.uid && member.uid !== uid)) continue
          const name = this.profiles.sender(group,{sender:uid}).name
          members.push({uid,name:name || uid})
        }
        return {members}
      }
      case 'avatar':
      case 'profile': {
        if (r.op === 'avatar' && r.thread === '' && !r.author) {
          const account = this.account
          const profile = account.profile || await account.getProfile()
          if (!this.ready() || account !== this.account || this.uid !== r.account || this.imUid !== r.identity ||
              (profile?.uid && profile.uid !== this.uid)) throw Error('Account changed')
          return {author:this.uid,avatar:profile?.avatarThumb}
        }
        const c = this.contact(r.thread)
        if (r.op === 'avatar' && c?.groupId) {
          const uid = accountId(r.author)
          if (!uid || !eligible(c)) throw Error('Unavailable member')
          const members = c.getMemberList ? await c.getMemberList() : c.memberList
          const member = members?.get(uid)
          if (!member || (member.uid && member.uid !== uid)) throw Error('Unavailable member')
          let avatar = member.avatar
          if (!avatar && member.secUid) {
            const profiles = await this.account.im.resolveUsers([member.secUid])
            avatar = profiles.find(p=>p.uid===uid && p.secUid===member.secUid)?.avatarThumb
          }
          if (!this.ready() || c !== this.contact(r.thread) || !eligible(c)) throw Error('Conversation changed')
          return {author:uid,avatar}
        }
        if (r.op === 'avatar' && r.author) throw Error('Unexpected member')
        if (!c || c.groupId || !accountId(c.uid) || c.blocked || c.uid === this.uid || c.uid === this.imUid)
          throw Error('Unavailable contact')
        const uid = c.uid
        const secUid = c.secUid
        const profile = secUid && c.getProfile ? await c.getProfile() : null
        if (!this.ready() || c !== this.contact(r.thread) || c.uid !== uid || c.blocked ||
            (profile && (profile.uid !== uid || profile.secUid !== secUid || profile.blocked)))
          throw Error('Contact changed')
        if (r.op === 'avatar') return {author:uid,avatar:profile?.avatarThumb || c.avatar}
        // A contact signature comes from the local friend directory, not from getProfile.
        return {author:uid, nickname:profile?.nickname || c.nickname, signature:c.signature,
          coverage:profile ? 'profile name, cached signature' : 'cached friend directory'}
      }
      case 'history':
      case 'messages': {
        const c = this.contact(r.thread)
        const page = r.op==='history' ? await this.history(r) : this.page(c,r.before,r.anchor)
        if (!r.display) return page
        await this.profiles.display(c,page)
        if (!this.ready() || this.contact(r.thread)!==c) throw Error('Contact changed')
        return page
      }
      case 'verify': {
        const restricted=this.web ? this.web.visible || !await this.web.surface(this.uid,this.imUid).catch(()=>{this.web.issue="READ"; return null}) : this.restricted
        return {ok:!restricted && await this.verify(r),restricted,web:Boolean(this.web)}
      }
      case 'send': {
        if (!r.operation || (!r.text && !r.artifact) || !this.revision || this.revision!==r.revision || (!this.web && this.restricted))
          throw Error('Inactive')
        const file=r.artifact
        const message=!file ? r.text : ['png','jpeg'].includes(file.kind)
          ? {type:'image',data:Buffer.from(file.payload,'base64')}
          : {type:'file-upload',name:file.name,data:Buffer.from(file.payload,'base64')}
        return this.journal.submit(r.operation, r.thread, file ? JSON.stringify(file) : r.text, async () => {
          const c = this.contact(r.thread)
          if (!c || !this.ready()) return {state:'FAILED'}
          if ((r.background!==undefined && !!this.web!==r.background) || this.web?.visible)
            return {state:'FAILED',send:r.operation,webBlocked:true,webIssue:'AUTH'}
          if (this.web) {
            if (file) return {state:'FAILED',send:r.operation,webBlocked:true,webIssue:'MEDIA'}
            return this.web.send(this.uid,r.thread,r.text,r.operation,this.imUid,
                async()=>this.revision===r.revision && await this.verify(r) && !!authorize && await authorize(),
                client=>this.journal.pending(r.operation,r.thread,client),
                before=>this.journal.submitting(r.operation,r.thread,before),accountId(c.conversationShortId))
          }
          if (file && (!authorize || !await authorize() || this.revision!==r.revision || !this.ready()))
            return {state:'FAILED',send:r.operation}
          let response
          try { response = await c.sendMsg(message) } catch (error) { response = error.response }
          const result = receipt(response)
          if (result.restricted) this.restricted = true
          return result
        },Boolean(this.web))
      }
      default: throw Error('Unsupported operation')
    }
  }
}
