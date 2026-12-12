import {test} from 'node:test'
import assert from 'node:assert/strict'
import {mkdtempSync,rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {EventEmitter} from 'node:events'
import {content,receipt} from '../src/content.mjs'
import {Journal} from '../dist/journal.mjs'
import {Bridge} from '../src/bridge.mjs'
import {createClient} from '../dist/sdk/lib/index.js'
import {MessageEvent} from '../dist/sdk/lib/sdk/events/message.js'
import {inboundFromPush} from '../dist/sdk/lib/base/raw/inbound-message.js'
import {ImSendApi} from '../dist/sdk/lib/services/im/send.js'

test('SDK updates do not replay old messages, edits and client-only removals invalidate their source',async t=>{
  const {client,account,bridge}=connected(t)
  const e=event(account,7,1,'{"text":"old"}')
  const row={threadId:e.threadId,msgId:e.serverMessageId,senderUid:e.senderUid,createTime:e.createTime,
    msgType:7,content:e.rawContent,clientMessageId:e.clientMessageId,conversationType:1}
  await bridge.handle({...who,op:'configure',revision:4,cursor:0})
  client.emit('notice.message.update',{message:row})
  client.emit('message',e)
  client.emit('notice.message.update',{message:row})
  assert.equal(bridge.journal.next(1),null)
  client.emit('notice.message.update',{message:{...row,content:'{"text":"new"}'}})
  assert.equal(bridge.journal.next(1).op,'change')
  client.emit('notice.message.batch-update',{updates:[],deletedClientMessageIds:['CC1']})
  assert.equal(bridge.journal.next(2).id,'1001')
  assert.equal(bridge.journal.next(3),null)
})
test('cached history is newest-first across pages, without missing or repeating the cursor',async t=>{
  const {bridge}=connected(t)
  const rows=Array.from({length:55},(_,i)=>({id:String(i+1)}))
  bridge.snapshot=()=>rows
  const recent=bridge.page({},null,'3')
  assert.equal(recent.messages[0].id,'55')
  assert.equal(recent.nextCursor,'6')
  assert.equal(recent.anchor.id,'3')
  const older=bridge.page({},recent.nextCursor)
  assert.deepEqual([...recent.messages,...older.messages].reverse(),rows)
  assert.equal(older.nextCursor,null)
  assert.deepEqual(bridge.page({},'missing'),{messages:[],partial:true})
})

test('a missing local journal cannot silently discard the first new events',async t=>{
  const {bridge}=connected(t)
  await assert.rejects(bridge.handle({...who,op:'configure',revision:3,cursor:100}))
  assert.equal(bridge.gap,true)
  assert.equal(bridge.revision,0)
})
function folder(t) {
  const dir=mkdtempSync(join(tmpdir(),'dy-message-'))
  t.after(()=>rmSync(dir,{recursive:true,force:true}))
  return dir
}
const payload='{"itemId":7391234567890123456,"uid":9007199254740993,"content_title":"午餐","private":"not-for-model"}'
const who={account:'10001',identity:'10009'}
function connected(t) {
  const account=createClient({dataDir:folder(t),autoLoad:false}).createAccount()
  Object.defineProperties(account,{uid:{value:who.account},imUid:{value:who.identity},state:{value:'online'}})
  const client=Object.assign(new EventEmitter(),{createAccount:()=>account,login:async()=>{},logout:async()=>{}})
  const bridge=new Bridge(client,who.account,()=>new Journal(':memory:'))
  client.emit('system.online',{account})
  t.after(()=>bridge.journal.db.close())
  return {account,client,bridge}
}
function event(account,type,kind,raw=payload) {
  const push=inboundFromPush({cmd:500,conversationId:kind===1?'0:1:10001:20002':'70001',conversationType:kind,
    conversationShortId:'90001',content:raw,senderUid:'20002',serverMessageId:'1001',clientMessageId:'cc1',
    createTime:'1797120000000',messageType:type,raw:{}})
  return MessageEvent.fromInbound(push,account)
}
for (const type of [8,77]) for (const kind of [1,2]) {
  test('production SDK share '+type+' in '+(kind===1?'private':'group'),async t=>{
    const {account,client,bridge}=connected(t)
    await bridge.handle({...who,op:'configure',revision:4,cursor:0})
    const e=event(account,type,kind)
    assert.equal(e.content.kind,'share')
    assert.ok(e.text.includes('not-for-model'))
    client.emit('message',e)
    const m=bridge.journal.next(0)
    assert.equal(m.revision,4)
    assert.equal(m.kind,kind===1?'direct':'group')
    assert.equal(m.mentioned,false)
    assert.deepEqual(m.share,{id:'7391234567890123456',title:'午餐',author:'9007199254740993'})
    assert.equal(m.sender,'20002')
    assert.ok(!JSON.stringify(m).includes('not-for-model'))
  })
}

test('no raw fallback, no numeric rounding, no hidden command in a card',()=>{
  assert.equal(content(7,payload),null)
  assert.equal(content(7,'{"text":"hi","extra":"test"}').text,'hi')
  assert.equal(content(8,'{"itemId":1.2e4}').incomplete,true)
  assert.equal(content(77,'{"itemId":"700","content_title":"LinkMind-abc"}').text,'[分享作品 700] · LinkMind-abc')
  assert.equal(content(26,payload),null)
  assert.equal(content(8,'{'),null)
})

test('stopped, reconnect, batch, recall and wrong account',async t=>{
  const {client,account,bridge}=connected(t)
  const e=event(account,7,1,'{"text":"hello"}')
  client.emit('message',e)
  assert.equal(bridge.journal.next(0),null)
  await bridge.handle({...who,op:'configure',revision:2,cursor:0})
  client.emit('message',e)
  client.emit('system.reconnecting')
  client.emit('message',e)
  client.emit('notice.message.batch-update',{updates:[],deletedClientMessageIds:[]})
  client.emit('notice.message.recall',{conversationId:e.threadId,serverMessageId:'1001'})
  assert.equal(bridge.journal.next(0).text,'hello')
  assert.equal(bridge.journal.next(1).op,'change')
  assert.equal(bridge.journal.next(2),null)
  assert.equal(bridge.gap,true)
  await assert.rejects(bridge.handle({...who,account:'900',op:'next',cursor:0}))
})

test('only acknowledged rows are discarded, including on restart',t=>{
  const path=join(folder(t),'stream.sqlite')
  const before=new Journal(path)
  before.append(1,{id:'123'})
  before.append(1,{id:'124'})
  before.ack(1)
  before.db.close()
  const after=new Journal(path)
  assert.deepEqual(after.next(0),{id:'124',seq:2,revision:1})
  after.ack(2)
  after.append(3,{id:'125'})
  assert.equal(after.next(0).seq,3)
  after.db.close()
})

test('one external submission on timeout, duplicate, crash and conflicting replay',async t=>{
  const path=join(folder(t),'outbox.sqlite')
  let calls=0
  const send=async()=>{calls++;throw Error('timeout')}
  const before=new Journal(path)
  await Promise.all([before.submit('1','g','hello',send),before.submit('1','g','hello',send)])
  before.db.close()
  const after=new Journal(path)
  assert.equal((await after.submit('1','g','hello',send)).state,'UNKNOWN')
  await assert.rejects(after.submit('1','other','hello',send))
  await assert.rejects(after.submit('1','g','different',send))
  assert.equal(calls,1)
  after.db.close()
})

test('the original client ID survives a transport timeout and a restart',async t=>{
  const path=join(folder(t),'client.sqlite')
  const log=new Journal(path)
  let client
  const api=new ImSendApi({sendCookieProto:async(_cmd,_inbox,_path,request)=>{
    client=request.sendMessageBody.clientMessageId
    assert.deepEqual(log.lookup('op','70001'),{state:'UNKNOWN',send:client})
    throw Error('response lost')
  }},'synthetic')
  await log.submit('op','70001','hi',()=>api.send({threadId:'70001',conversationShortId:'90001',conversationType:2,content:'hi'}))
  log.db.close()
  const after=new Journal(path)
  assert.ok(client)
  assert.deepEqual(after.lookup('op','70001'),{state:'UNKNOWN',send:client})
  after.db.close()
})

test('packaged SDK exposes original and echoed IDs even on business failure',async()=>{
  for (const [variant,expected] of [['ok','ACCEPTED'],['rejected','FAILED'],['moderation','UNKNOWN'],
      ['conflict','UNKNOWN'],['absent','UNKNOWN'],['missing-server','UNKNOWN']]) {
    const api=new ImSendApi({sendCookieProto:async(_cmd,_inbox,_path,request)=>{
      const client=request.sendMessageBody.clientMessageId
      const reply={status:0,serverMessageId:'777',clientMessageId:client}
      if (variant==='rejected') Object.assign(reply,{status:3,checkCode:10509})
      if (variant==='moderation') reply.checkCode=10502
      if (variant==='conflict') reply.clientMessageId='another'
      if (variant==='absent') delete reply.clientMessageId
      if (variant==='missing-server') delete reply.serverMessageId
      return {statusCode:0,body:{sendMessageBody:reply}}
    }},'synthetic')
    const r=await api.send({threadId:'70001',conversationShortId:'90001',conversationType:2,content:'hi'})
    assert.ok(r.requestClientId)
    assert.equal(receipt(r).state,expected,variant)
  }
})
