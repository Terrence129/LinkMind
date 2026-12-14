import {ContactDirectory,eligible,restoreFriend} from './directory.mjs'
import {accountId, envelope, receipt, threadId} from './content.mjs'
import {Profiles,label} from './profiles.mjs'

// Same wire format as ChannelInbox.linkCode. Exclude codes from both preview and unread IDs.
const pairingCode = m => /^LinkMind-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(m.text.trim())

export class Bridge {
  state = 'STARTING'
  revision = 0
  gap = false
  qr = null
  lastReceived = null
  restricted = false

  constructor(client, expected, openJournal, restore = false) {
    this.gap = restore
    this.client = client
    this.account = client.createAccount(restore ? {accountId: expected} : {login:{method:'qr'}})
    const a = this.account
    let challenge
    const fail = () => {
      challenge = null
      if (this.state==='VERIFY') this.state = 'VERIFY_FAILED'
      else if (!['ACCOUNT_MISMATCH','VERIFY_FAILED'].includes(this.state)) this.state = 'LOGIN_REQUIRED'
      this.qr = null
    }
    client.on('system.login.qrcode', ({account, qrcodeBase64}) => {
      if (account !== a || restore) return fail()
      this.state = 'SCAN'
      this.qr = qrcodeBase64
      account.continueLogin().catch(fail)
    })
    client.on('system.login.verification', async ({verification}) => {
      if (challenge === verification) return
      challenge = verification
      this.state = 'VERIFY'
      this.qr = null
      try {
        // The SDK owns the loopback page and its short-lived challenge token.
        await verification.open()
        if (challenge !== verification || this.state !== 'VERIFY') return
        challenge = null
        this.state = this.readyAccount() ? 'ONLINE' : 'AUTHENTICATING'
      } catch {
        if (challenge === verification && this.state === 'VERIFY') fail()
      }
    })
    client.on('system.offline', fail)
    client.on('system.reconnecting', () => { this.gap = true; this.state = 'RECONNECTING' })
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
      this.state = 'ONLINE'
    })
    client.on('message', event => {
      if (!this.ready() || event.account !== a || !this.revision || !['private','group'].includes(event.chatType)) return
      const c = event.chatType === 'group' ? event.group : event.friend && restoreFriend(a,event.friend,event)
      if (!c || !eligible(c) || (event.chatType === 'group') !== Boolean(c.groupId)) return
      const m = envelope(a, c, {msgId:event.serverMessageId, threadId:event.threadId,
        senderUid:event.senderUid, content:event.rawContent, status:event.status,
        createTime:event.createTime, msgType:event.messageType, referenceInfo:event.referenceInfo})
      if (!m || m.incomplete) { this.gap = true; return }
      if (m.outgoing) return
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
      this.gap = true
      if (!this.journal) return
      for (const update of event.updates) for (const row of update.messages) this.updated(row)
      for (const key of event.deletedClientMessageIds) {
        for (const saved of this.journal.byClient(key)) this.invalidate(saved.thread,saved.id)
      }
    })
    client.login().catch(fail)
  }

  updated(row) {
    if (!this.journal || !threadId(row.threadId) || !accountId(row.msgId)) return
    const current = envelope(this.account,{threadId:row.threadId,groupId:row.conversationType===2,
      uid:row.senderUid},row)
    if (this.journal.changed(row.threadId,row.msgId,current)) this.invalidate(row.threadId,row.msgId)
  }

  invalidate(thread, id) {
    if (!this.journal || !threadId(thread)) return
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
    return this.normalize(c,c.getCachedHistory(count))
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

  // Only the owner archive operation calls this. Use the inbox query directly:
  // opening a conversation or importing its history would change local state.
  async history({thread,before,anchor}) {
    const c = this.contact(thread)
    if (!c?.groupId || c.groupId !== thread || c.isParticipant !== true) throw Error('Unavailable group')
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
      result = await im.getMessages({threadId:thread,conversationShortId:short,conversationType:2,
        inboxType:c.inboxType ?? 0,count:50,direction:'older',cursor:cursor || undefined})
    } catch { /* Network failures can only fall back on the initial page. */ }
    const current = this.contact(thread)
    if (!this.ready() || pages !== this.historyPages || this.account.im !== im ||
        current?.groupId !== thread || current.isParticipant !== true || current.conversationShortId !== short)
      throw Error('Group changed')
    if (result?.statusCode !== 0 || !Array.isArray(result.messages)) {
      if (cursor) throw Error('Platform page unavailable')
      return local()
    }
    const messages = this.normalize(current,result.messages.filter(row => {
      if (row.threadId !== thread || (row.conversationType != null && row.conversationType !== 2) ||
          (row.conversationShortId && row.conversationShortId !== short) || !accountId(row.msgId)) return false
      const cached = current.getCachedMessage?.(row.msgId)
      return !cached?.deleted && cached?.status !== 1
    })).filter(m => !m.incomplete && !pairingCode(m)).sort((a,b)=>b.createdAt.localeCompare(a.createdAt))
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
    return this.snapshot(original).some(m => !m.outgoing && !m.incomplete && m.id===s.id &&
      m.sender===s.sender && m.text===s.text && !this.journal.changed(m.thread,m.id,m))
  }

  async handle(r) {
    if (r.op === 'status') return {state:this.state, uid:this.uid, imUid:this.imUid, qr:this.qr,
      nickname:this.account.nickname?.slice(0,80),
      gap:this.gap, restricted:this.restricted, lastReceived:this.lastReceived}
    if (!this.uid || this.uid!==r.account || this.imUid!==r.identity) throw Error('Wrong account')
    if (r.op === 'receipt') return this.journal.lookup(r.operation, r.thread)
    if (r.op === 'configure') {
      this.revision = 0
      try { this.journal.ack(r.cursor) }
      catch (error) { this.gap = true; throw error }
      this.revision = r.revision
      return {}
    }
    if (!this.ready()) throw Error('Offline')
    switch (r.op) {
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
          if (!this.ready() || c !== this.contact(r.thread) || !eligible(c)) throw Error('Group changed')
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
      case 'verify': return {ok:!this.restricted && await this.verify(r), restricted:this.restricted}
      case 'send': {
        if (!r.operation || !r.text || !this.revision || this.revision!==r.revision || this.restricted)
          throw Error('Inactive')
        return this.journal.submit(r.operation, r.thread, r.text, async () => {
          const c = this.contact(r.thread)
          if (!c || !this.ready()) return {state:'FAILED'}
          let response
          try { response = await c.sendMsg(r.text) } catch (error) { response = error.response }
          const result = receipt(response)
          if (result.restricted) this.restricted = true
          return result
        })
      }
      default: throw Error('Unsupported operation')
    }
  }
}
