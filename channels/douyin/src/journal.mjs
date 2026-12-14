import {DatabaseSync} from 'node:sqlite'
import {createHash} from 'node:crypto'
import {AsyncLocalStorage} from 'node:async_hooks'

const operation = new AsyncLocalStorage()

// Called by the pinned SDK after it chooses the ID and before any network I/O.
export function recordRequest(clientId) {
  operation.getStore()?.(clientId)
}

const digestOf = value => createHash('sha256').update(value).digest('hex')
const fingerprint = m => digestOf(JSON.stringify([m.sender,m.text,m.share,...(m.reference===undefined ? [] : [m.reference])]))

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

  lookup(id, thread) {
    const row = this.db.prepare('SELECT result FROM operation WHERE id=? AND thread=?').get(id, thread)
    return row ? JSON.parse(row.result) : {state:'UNKNOWN'}
  }

  async submit(id, thread, text, send) {
    const digest = digestOf(text)
    const inserted = this.db.prepare('INSERT OR IGNORE INTO operation VALUES (?,?,?,?,NULL)')
      .run(id, thread, digest, JSON.stringify({state:'UNKNOWN'}))
    if (!inserted.changes) {
      const old = this.db.prepare('SELECT digest,thread FROM operation WHERE id=?').get(id)
      if (old.thread !== thread || old.digest !== digest) throw Error('Conflicting operation')
      return this.lookup(id, thread)
    }
    // Crashes, timeouts and conflicting platform IDs all preserve the original UNKNOWN.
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
      this.db.prepare('UPDATE operation SET result=?,server=? WHERE id=?')
        .run(JSON.stringify(result), result.server ?? null, id)
    } catch {}
    return this.lookup(id, thread)
  }
}
