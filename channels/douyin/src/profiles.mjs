// Display data belongs to one signed-in SDK account. Do not put remarks or image URLs in model input.
function name(ids, ...values) {
  for (const raw of values) {
    const value = typeof raw === 'string' && raw.trim()
    if (value && !value.includes('\0') && !ids.includes(value)) return value.slice(0,160)
  }
  return ''
}

export function label(contact) {
  return name([contact.groupId,contact.threadId,contact.uid],contact.remark,contact.name,contact.nickname)
    || (contact.groupId ? '群聊' : '好友')
}

// Let messages through even when profile lookup is slow or unavailable.
function bounded(request) {
  return Promise.race([request.catch(()=>{}),new Promise(resolve=>setTimeout(resolve,2000).unref())])
}

export class Profiles {
  constructor(account) {
    this.account = account
    this.groups = new WeakMap()
    this.friends = new WeakMap()
    this.nextSelf = 0
  }

  self() {
    const a = this.account
    const p = a.profile
    if (!p && a.getProfile && Date.now() >= this.nextSelf) {
      this.nextSelf = Date.now()+60_000
      void a.getProfile().catch(()=>{})
    }
    return {name:name([a.uid,a.imUid],p?.nickname,a.nickname),avatar:p?.avatarThumb}
  }

  sender(c,m) {
    if (m.outgoing) return this.self()
    if (!c.groupId) return {name:label(c),avatar:c.avatar}
    const uid = m.sender
    const friend = this.account.fl.get(uid)
    const member = c.memberList?.get(uid)
    const profile = this.groups.get(c)?.profiles.get(uid)
    return {name:name([uid],friend?.remark,member?.alias,profile?.nickname,member?.nickname,friend?.nickname),
      avatar:profile?.avatarThumb || member?.avatar || friend?.avatar}
  }

  directory(c,rows) {
    const latest = rows.at(-1)
    if (latest) latest.displayName = this.sender(c,latest).name
    if (c.avatar || !c.groupId) return [{name:label(c),avatar:c.avatar}]
    const faces = new Map()
    for (let i=rows.length-1;i>=0 && faces.size<4;i--) {
      const m=rows[i]
      const face=this.sender(c,m)
      if (face.avatar) faces.set(m.sender,face)
    }
    return [...faces.values()]
  }

  async display(c,page) {
    const rows = page.anchor ? [...page.messages,page.anchor] : page.messages
    if (!c.groupId && c.secUid && c.getProfile && (!c.avatar || !c.nickname)
        && Date.now() >= (this.friends.get(c) ?? 0)) {
      this.friends.set(c,Date.now()+300_000)
      await bounded(c.getProfile())
    }
    if (c.groupId && rows.length) {
      // Only the open conversation needs member data. SDK snapshots may have IDs alone.
      let cache = this.groups.get(c)
      if (!cache || cache.expires < Date.now()) {
        cache = {expires:Date.now()+300_000,profiles:new Map(),attempted:new Set()}
        this.groups.set(c,cache)
      }
      const ids = [...new Set(rows.filter(m=>!m.outgoing).map(m=>m.sender))]
      const missing = ids.filter(id=>!cache.attempted.has(id))
      if (missing.length) {
        missing.forEach(id=>cache.attempted.add(id))
        const load = async () => {
          const members = c.getMemberList ? await (cache.members ??= c.getMemberList()) : c.memberList
          const lookup = new Map()
          for (const uid of missing) {
            const member = members?.get(uid)
            if (member?.secUid && (!member.nickname || !member.avatar)) lookup.set(member.secUid,uid)
          }
          if (!lookup.size) return
          for (const p of await this.account.im.resolveUsers([...lookup.keys()])) {
            if (p.uid && lookup.get(p.secUid) === p.uid) cache.profiles.set(p.uid,p)
          }
          // The SDK returns partial results on transient network errors.
          if ([...lookup.values()].some(uid=>!cache.profiles.has(uid))) cache.expires = Date.now()+15_000
        }
        await bounded(load().catch(()=>{
          cache.expires = Date.now()+15_000
        }))
      }
    }
    for (const row of rows) {
      const face=this.sender(c,row)
      row.displayName=face.name
      row.avatar=face.avatar
    }
    return page
  }
}
