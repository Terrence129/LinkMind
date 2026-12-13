import {DatabaseSync} from 'node:sqlite'
import {join} from 'node:path'
import {accountId,threadId} from './content.mjs'

// Login seeds conversation rows even when the complete group snapshot was never committed.
// Read only keys from the current account's store. Use the SDK for deletion and membership state.
export function cachedGroups(account,base=process.cwd()) {
  if (!accountId(account.uid) || account.localStateBackend !== 'sqlite') return []
  const db = new DatabaseSync(join(base,'accounts',account.uid,'im-state.sqlite'),{readOnly:true})
  try {
    return db.prepare('SELECT conversation_id FROM conversations WHERE conversation_type=2').all()
      .map(row=>row.conversation_id)
  } finally { db.close() }
}

export function eligible(c) {
  return threadId(c.threadId) && accountId(c.conversationShortId) &&
    (c.groupId ? c.isParticipant !== false : accountId(c.uid) && !c.blocked)
}

// A roster entry can exist before its chat. Never create a chat to complete an address.
export function restoreFriend(account,friend,event) {
  if (!accountId(friend.uid) || friend.blocked || !threadId(friend.threadId)) return
  const saved = account.cachedConversation?.(friend.threadId)
  if (saved && (saved.conversationId !== friend.threadId || saved.conversationType !== 1 ||
        saved.isInStrangerBox || saved.deleted || saved.isParticipant === false)) return
  const inbound = event?.threadId === friend.threadId && event.senderUid === friend.uid ? event.conversationShortId : null
  const short = accountId(saved?.conversationShortId) || accountId(inbound)
  if (short && !friend.conversationShortId) friend.bindConversation(friend.threadId,short)
  return eligible(friend) ? friend : undefined
}

class Refresh {
  next = 0
  failures = 0
  complete = false
  pending = false

  async start(load) {
    if (this.pending || Date.now() < this.next) return
    this.pending = true
    try {
      await load()
      this.complete = true
      this.failures = 0
      this.next = Date.now()+300_000
    } catch {
      this.complete = false
      this.next = Date.now()+Math.min(120_000,5000 * 2 ** this.failures++)
    } finally { this.pending=false }
  }
}

export class ContactDirectory {
  friends = new Refresh()
  groups = new Refresh()
  restored = new Map()

  constructor(account, keys=cachedGroups) {
    this.account = account
    this.keys = keys
  }

  refresh() {
    const a = this.account
    // Remote paging must not block local history, incoming events or receipt lookups.
    void this.friends.start(()=>a.getFriendList())
    void this.groups.start(()=>a.getGroupList(true))
    if (!this.groups.complete) {
      const restored = new Map()
      for (const id of this.keys(a)) {
        if (!threadId(id)) continue
        const g = a.cachedConversation(id)
        if (g?.conversationType !== 2 || g.conversationId !== id || !g.isGroup ||
            g.isParticipant !== true || g.deleted || g.isInStrangerBox || !accountId(g.conversationShortId)) continue
        restored.set(id,a.bindGroup(id,g.conversationShortId,g))
      }
      this.restored = restored
    } else this.restored.clear()
  }

  contacts() {
    const a = this.account
    const friends = Array.from(a.fl.values(),f=>restoreFriend(a,f)).filter(Boolean)
    const groups = new Map(this.restored)
    for (const [id,g] of a.gl) groups.set(id,g)
    return [...friends,...Array.from(groups.values()).filter(g=>{
      if (!eligible(g)) return false
      const saved = a.cachedConversation?.(g.threadId)
      if (saved?.deleted || saved?.isInStrangerBox || saved?.isParticipant === false) return false
      return saved?.isParticipant === true || (a.gl.has(g.groupId) && g.isParticipant === true)
    })]
  }

  status(count) {
    if (this.groups.complete && this.friends.complete) return 'READY'
    if (!this.groups.failures && !this.friends.failures) return 'LOADING'
    return count ? 'PARTIAL' : 'UNAVAILABLE'
  }
}
