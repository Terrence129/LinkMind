import {accountId, envelope, receipt, threadId} from './content.mjs'

const label = contact => (contact.name || contact.remark || contact.nickname ||
  (contact.groupId ? '群聊 ' + contact.groupId : '好友 ' + contact.uid)).replaceAll('\0','').slice(0,160)
const eligible = c => threadId(c.threadId) && accountId(c.conversationShortId) &&
  (c.groupId ? c.isParticipant !== false : accountId(c.uid) && !c.blocked)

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
    const fail = () => {
      if (this.state!=='ACCOUNT_MISMATCH') this.state = 'LOGIN_REQUIRED'
      this.qr = null
    }
    client.on('system.login.qrcode', ({account, qrcodeBase64}) => {
      if (account !== a || restore) return fail()
      this.state = 'SCAN'
      this.qr = qrcodeBase64
      account.continueLogin().catch(fail)
    })
    client.on('system.login.verification', () => { this.state = 'VERIFY'; this.qr = null })
    client.on('system.offline', fail)
    client.on('system.reconnecting', () => { this.gap = true; this.state = 'RECONNECTING' })
    client.on('system.online', ({account}) => {
      this.qr = null
      if (account !== a || !accountId(a.uid) || !accountId(a.imUid) ||
          (expected && a.uid !== expected) || (this.uid && (a.uid !== this.uid || a.imUid !== this.imUid))) {
        this.state = 'ACCOUNT_MISMATCH'
        void client.logout().catch(fail)
        return
      }
      this.uid = a.uid
      this.imUid = a.imUid
      this.journal ??= openJournal(this.uid)
      this.state = 'ONLINE'
    })
    client.on('message', event => {
      if (!this.ready() || event.account !== a || !this.revision || !['private','group'].includes(event.chatType)) return
      const c = event.chatType === 'group' ? event.group : event.friend
      if (!c || !eligible(c) || (event.chatType === 'group') !== Boolean(c.groupId)) return
      const m = envelope(a, c, {msgId:event.serverMessageId, threadId:event.threadId,
        senderUid:event.senderUid, content:event.rawContent, status:event.status,
        createTime:event.createTime, msgType:event.messageType})
      if (!m || m.incomplete) { this.gap = true; return }
      if (m.outgoing) return
      this.lastReceived = new Date().toISOString()
      this.journal.remember(m,event.clientMessageId)
      this.journal.append(this.revision, {op:'message', ...m, title:label(c),
        mentioned:!m.share && event.isMentionMe === true})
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

  ready() {
    const a = this.account
    return this.state === 'ONLINE' && a.state === 'online' && this.uid === a.uid && this.imUid === a.imUid
  }

  contacts() {
    return [...this.account.fl.values(), ...this.account.gl.values()].filter(eligible)
  }

  contact(thread) {
    return this.contacts().find(c => c.threadId === thread)
  }

  snapshot(c, count=500) {
    return c.getCachedHistory(count).map(row => envelope(this.account,c,row)).filter(Boolean)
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

  async verify(request) {
    const c = this.contact(request.thread)
    if (!c || !this.ready()) return false
    const list = c.groupId ? await this.account.getGroupList(true) : await this.account.getFriendList()
    const verified = list.find(t => t.threadId===c.threadId && eligible(t))
    if (!verified || !this.ready() || (c.groupId ? verified.groupId!==c.groupId || verified.isParticipant!==true : verified.uid!==c.uid)) return false
    const s = request.source
    if (!s) return true
    const original = this.contact(s.thread)
    if (!original) return false
    return this.snapshot(original).some(m => !m.outgoing && !m.incomplete && m.id===s.id &&
      m.sender===s.sender && m.text===s.text)
  }

  async handle(r) {
    if (r.op === 'status') return {state:this.state, uid:this.uid, imUid:this.imUid, qr:this.qr,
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
      case 'directory': return {peers:this.contacts().map(c => ({thread:c.threadId,
        title:label(c),kind:c.groupId?'group':'direct',latest:this.snapshot(c,1).at(-1)}))}
      case 'messages': return this.page(this.contact(r.thread),r.before,r.anchor)
      case 'verify': return {ok:!this.restricted && await this.verify(r)}
      case 'send': {
        if (!r.operation || !r.text || !this.revision || this.revision!==r.revision || this.restricted)
          throw Error('Inactive')
        return this.journal.submit(r.operation, r.thread, r.text, async () => {
          const c = this.contact(r.thread)
          if (!c || !this.ready()) return {state:'FAILED'}
          let response
          try { response = await c.sendMsg(r.text) } catch (error) { response = error.response }
          const result = receipt(response)
          if (result.state==='FAILED' && response?.statusCode===3) this.restricted = true
          return result
        })
      }
      default: throw Error('Unsupported operation')
    }
  }
}
