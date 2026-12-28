import {DatabaseSync} from 'node:sqlite'
import {createHash} from 'node:crypto'
import {AsyncLocalStorage} from 'node:async_hooks'

const operation = new AsyncLocalStorage()

// Called by the pinned SDK after it chooses the ID and before any network I/O.
export function recordRequest(clientId) {
  operation.getStore()?.(clientId)
}

const digestOf = value => createHash('sha256').update(value).digest('hex')
const fingerprint = m => digestOf(JSON.stringify([m.sender,m.text,m.share,...(m.reference===undefined ? [] : [m.reference]),...(m.mediaRevision ? [m.mediaRevision] : [])]))

export class Journal {
  constructor(path) {
    this.db = new DatabaseSync(path)
    this.db.exec(`PRAGMA secure_delete=ON;
      CREATE TABLE IF NOT EXISTS event(seq INTEGER PRIMARY KEY AUTOINCREMENT, revision INTEGER, data TEXT);
      CREATE TABLE IF NOT EXISTS source(thread TEXT, id TEXT, client TEXT, digest TEXT, PRIMARY KEY(thread,id));
      CREATE INDEX IF NOT EXISTS source_client ON source(client);
      CREATE TABLE IF NOT EXISTS operation(id TEXT PRIMARY KEY, thread TEXT, digest TEXT, result TEXT, server TEXT UNIQUE);`)
  }

  append(revision, event) {
    this.db.prepare('INSERT INTO event(revision,data) VALUES (?,?)').run(revision, JSON.stringify(event))
  }

  // An SDK upsert is emitted before a new message, and also for ordinary duplicates.
  // Compare only the material previously admitted to the bridge, never the entire SDK payload.
  remember(message, client) {
    this.db.prepare('INSERT OR IGNORE INTO source VALUES (?,?,?,?)')
      .run(message.thread, message.id, client?.toLowerCase() ?? null, fingerprint(message))
  }

  changed(thread, id, current) {
    const saved = this.db.prepare('SELECT digest FROM source WHERE thread=? AND id=?').get(thread,id)
    return saved && (!current || saved.digest!==fingerprint(current))
  }

  byClient(client) {
    return this.db.prepare('SELECT thread,id FROM source WHERE client=?').all(client.toLowerCase())
  }

  // The parent supplies its committed database offset, never an IM conversation index.
  next(cursor) {
    const row = this.db.prepare('SELECT * FROM event WHERE seq>? ORDER BY seq LIMIT 1').get(cursor)
    return row ? {seq: row.seq, revision: row.revision, ...JSON.parse(row.data)} : null
  }

  ack(cursor) {
    const last = this.db.prepare("SELECT seq FROM sqlite_sequence WHERE name='event'").get()?.seq ?? 0
    if (!Number.isSafeInteger(cursor) || cursor < 0 || cursor > last) throw Error('Missing local history')
    this.db.prepare('DELETE FROM event WHERE seq<=?').run(cursor)
  }

  sdkRestricted() {
    return !!this.db.prepare(`SELECT 1 FROM operation WHERE json_extract(result,'$.statusCode')=3
      AND json_extract(result,'$.checkCode')=10509 LIMIT 1`).get()
  }

  lookup(id, thread) {
    const row = this.db.prepare('SELECT result FROM operation WHERE id=? AND thread=?').get(id, thread)
    return row ? JSON.parse(row.result) : {state:'UNKNOWN'}
  }

  submitting(id,thread,before) {
    // Persist uncertainty before the first possible external effect. Keep only a digest of prior IDs.
    const result={state:'UNKNOWN',send:id,prior:digestOf(JSON.stringify(before))}
    const change=this.db.prepare("UPDATE operation SET result=? WHERE id=? AND thread=? AND json_extract(result,'$.webIssue')='PREPARE'")
      .run(JSON.stringify(result),id,thread)
    if (change.changes!==1) throw Error('Not prepared')
  }

  pending(id,thread,client) {
    if (typeof client!=='string' || !client || client.length>256) throw Error('Invalid web ID')
    const result={state:'UNKNOWN',send:id,client}
    if (this.db.prepare("UPDATE operation SET result=? WHERE id=? AND thread=? AND server IS NULL AND json_extract(result,'$.state')='UNKNOWN'")
        .run(JSON.stringify(result),id,thread).changes!==1) throw Error('Missing web operation')
  }

  // A legacy send can have no client key. Surface independent evidence without
  // attributing a manual or parallel send to this operation.
  reconcile(id,thread,since,rows) {
    const old=this.lookup(id,thread)
    if (old.state!=='UNKNOWN' || old.send!==id) return old
    const {digest}=this.db.prepare('SELECT digest FROM operation WHERE id=? AND thread=?').get(id,thread)
    const matches=rows.filter(m=>m.outgoing && !m.incomplete && m.thread===thread && m.client &&
      typeof m.text==='string' && digestOf(m.text)===digest)
    if (old.client) {
      const correlated=matches.filter(m=>m.client===old.client)
      return correlated.length===1 ? this.confirm(id,thread,old.client,correlated[0].id) : old
    }
    if (!Number.isSafeInteger(since) || since<=0) return old
    const observed=matches.filter(m=>Date.parse(m.createdAt)>=since && Date.parse(m.createdAt)<=since+60000)
    if (observed.length!==1 || !/^[1-9]\d{0,39}$/.test(observed[0].id)) return old
    const other=this.db.prepare('SELECT 1 FROM operation WHERE id<>? AND (server=? OR (thread=? AND digest=?)) LIMIT 1')
      .get(id,observed[0].id,thread,digest)
    return other ? old : {...old,matchingOutgoing:true}
  }

  // A delayed SDK echo may arrive after the browser has switched conversations.
  confirmEcho(message,client) {
    if (!client || !message.outgoing || typeof message.text!=='string') return
    const hits=this.db.prepare("SELECT id FROM operation WHERE thread=? AND digest=? AND server IS NULL AND json_extract(result,'$.client')=? LIMIT 2")
      .all(message.thread,digestOf(message.text),client)
    if (hits.length===1) this.confirm(hits[0].id,message.thread,client,message.id)
  }

  confirm(id,thread,client,server) {
    if (typeof server==='string' && /^[1-9]\d{0,39}$/.test(server)) {
      const result={state:'ACCEPTED',send:id,server}
      this.db.prepare("UPDATE OR IGNORE operation SET result=?,server=? WHERE id=? AND thread=? AND server IS NULL AND json_extract(result,'$.client')=?")
        .run(JSON.stringify(result),server,id,thread,client)
    }
    return this.lookup(id,thread)
  }

  async submit(id, thread, text, send, web=false) {
    const digest = digestOf(text)
    const inserted = this.db.prepare('INSERT OR IGNORE INTO operation VALUES (?,?,?,?,NULL)')
      .run(id, thread, digest, JSON.stringify(web
        ? {state:'FAILED',send:id,webBlocked:true,webIssue:'PREPARE'} : {state:'UNKNOWN'}))
    if (!inserted.changes) {
      const old = this.db.prepare('SELECT digest,thread FROM operation WHERE id=?').get(id)
      if (old.thread !== thread || old.digest !== digest) throw Error('Conflicting operation')
      return this.lookup(id, thread)
    }
    // Failure after submission preserves the durable submission boundary.
    try {
      let client
      const result = await operation.run(value => {
        if (client || !value) throw Error('Invalid second request')
        client = value
        const persisted = this.db.prepare('UPDATE operation SET result=? WHERE id=?')
          .run(JSON.stringify({state:'UNKNOWN',send:client}),id)
        if (persisted.changes!==1) throw Error('Missing operation')
      },send)
      if (client && result.send!==client) return this.lookup(id, thread)
      this.db.prepare('UPDATE operation SET result=?,server=? WHERE id=? AND server IS NULL')
        .run(JSON.stringify(result), result.server ?? null, id)
    } catch {}
    return this.lookup(id, thread)
  }
}
