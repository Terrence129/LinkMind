import {test} from 'node:test'
import assert from 'node:assert/strict'
import {mkdtempSync,rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {EventEmitter} from 'node:events'
import {content,directMedia,receipt} from '../src/content.mjs'
import {Journal} from '../dist/journal.mjs'
import {Bridge} from '../src/bridge.mjs'

test('only typed original media is exposed, never an opaque key or a link in chat',()=>{
  const url='https://test.douyinvod.com/clip.mp4'
  for(const [type,body,kind] of [[17,{resource_url:{url_list:[url]}},'audio'],[6,{name:'notes.txt',uri:url},'file'],[30,{video:{url_list:[url]}},'video']]) {
    const summary=content(type,JSON.stringify(body))
    assert.equal(summary.media,kind)
    assert.equal(directMedia(type,body),url)
    assert.ok(!JSON.stringify(summary).includes(url))
  }
  assert.equal(content(30,'{"video":{"tkey":"private"}}').incomplete,true)
  assert.equal(directMedia(6,{skey:'private',uri:url}),null)
  assert.equal(directMedia(7,{text:url}),null)
})
import {Profiles,label} from '../src/profiles.mjs'
import {createClient} from '../dist/sdk/lib/index.js'
import {MessageEvent} from '../dist/sdk/lib/sdk/events/message.js'
import {inboundFromPush} from '../dist/sdk/lib/base/raw/inbound-message.js'
import {ImInboxApi} from '../dist/sdk/lib/services/im/inbox.js'
import {ImSendApi} from '../dist/sdk/lib/services/im/send.js'
import {cachedGroups,ContactDirectory} from '../src/directory.mjs'
import {createImStateStore} from '../dist/sdk/lib/services/im/state-store.js'
import {ImInboxQueries} from '../dist/sdk/lib/sdk/messaging/inbox-queries.js'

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
  Object.defineProperties(account,{uid:{value:who.account},imUid:{value:who.identity}})
  account.setAccountState('online')
  const client=Object.assign(new EventEmitter(),{createAccount:()=>account,login:async()=>{},logout:async()=>{}})
  const bridge=new Bridge(client,who.account,()=>new Journal(':memory:'))
  client.emit('system.online',{account})
  t.after(()=>bridge.journal.db.close())
  return {account,client,bridge}
}
test('read-only receipt lookup finds a delayed acknowledgement outside recent history',async t=>{
  const {bridge}=connected(t)
  const thread='70001'
  const query={...who,op:'receipt',operation:'op',thread}
  await bridge.journal.submit('op',thread,'hello',async()=>{
    bridge.journal.submitting('op',thread,{})
    bridge.journal.pending('op',thread,'client')
    throw Error('lost acknowledgement')
  },true)
  const row={msgId:'1001',senderUid:who.account,threadId:thread,msgType:7,clientMessageId:'client',
    content:'{"text":"hello"}',createTime:Date.now(),status:1}
  bridge.contact=()=>({threadId:thread,groupId:thread,getCachedMessageByClientId:id=>{
    assert.equal(id,row.clientMessageId)
    return row
  }})
  assert.equal((await bridge.handle(query)).state,'UNKNOWN')
  row.status=0
  assert.deepEqual(await bridge.handle(query),{state:'ACCEPTED',send:'op',server:'1001'})
})

test('QR refresh retains one poll loop and hides the code after a scan',async()=>{
  let polls=0
  const account={continueLogin:async()=>{polls++}}
  const client=Object.assign(new EventEmitter(),{createAccount:()=>account,login:async()=>{}})
  const bridge=new Bridge(client,'',()=>assert.fail('no binding'))
  const status=value=>client.emit('system.login.qrcode.status',{account,status:value})
  const code=value=>client.emit('system.login.qrcode',{account,qrcodeBase64:value})
  code('YWJj')
  status('expired')
  assert.equal(bridge.qr,null)
  code('ZGVm')
  assert.equal(bridge.qr,'ZGVm')
  assert.equal(polls,1)
  status('scanned')
  assert.equal(bridge.state,'SCANNED')
  assert.equal(bridge.qr,null)
  status('refused')
  assert.equal(bridge.state,'QR_REFUSED')
})

test('QR acquisition retries a temporary outage once and never retries a platform refusal',async t=>{
  t.mock.timers.enable({apis:['setTimeout']})
  const flush=()=>new Promise(resolve=>setImmediate(resolve))
  for(const [failure,expected,attempts] of [
    [{code:'ECONNRESET'},'QR_NETWORK',2],
    [{name:'PassportRequestError'},'QR_REJECTED',1],
    [{name:'DouyinResponseError',kind:'captcha'},'QR_RESPONSE',1]
  ]) {
    let count=0
    const account={}
    const client=Object.assign(new EventEmitter(),{createAccount:()=>account,login:async()=>{
      count++
      const error=Object.assign(new Error('private-token'),failure)
      client.emit('system.login.error',{account,error})
      throw new AggregateError([error])
    }})
    const bridge=new Bridge(client,'',()=>assert.fail('no binding'))
    await flush()
    if (attempts===2) assert.equal(bridge.state,'QR_RETRY')
    t.mock.timers.tick(2000)
    await flush()
    assert.equal(bridge.state,expected)
    assert.equal(count,attempts)
    assert.ok(!JSON.stringify(await bridge.handle({op:'status'})).includes('private-token'))
  }
})

test('extra verification opens once, hides QR and waits for a verified online identity',async t=>{
  const account={state:'offline',continueLogin:async()=>{}}
  const client=Object.assign(new EventEmitter(),{createAccount:()=>account,login:async()=>{}})
  const bridge=new Bridge(client,'',()=>new Journal(':memory:'))
  client.emit('system.login.qrcode',{account,qrcodeBase64:'qr'})
  let finish, opens=0
  const verification={open:()=>new Promise(resolve=>{finish=resolve;opens++})}
  client.emit('system.login.verification',{account,verification})
  client.emit('system.login.verification',{account,verification})
  assert.equal(opens,0)
  await bridge.handle({op:'verifyLogin'})
  assert.equal(opens,1)
  assert.equal(bridge.state,'VERIFYING')
  assert.equal(bridge.qr,null)
  assert.equal(bridge.ready(),false)
  finish()
  await Promise.resolve()
  assert.equal(bridge.state,'AUTHENTICATING')
  assert.equal(bridge.ready(),false)
  Object.assign(account,{state:'online',uid:who.account,imUid:who.identity})
  client.emit('system.online',{account})
  t.after(()=>bridge.journal.db.close())
  assert.equal(bridge.ready(),true)
})

test('cancelled verification reports failure without passing the challenge to the UI',async t=>{
  const {account,client,bridge}=connected(t)
  client.emit('system.login.verification',{account,verification:{
    async open(){throw Error('private-challenge')}
  }})
  await bridge.handle({op:'verifyLogin'})
  await Promise.resolve()
  client.emit('system.offline',{account})
  assert.equal(bridge.state,'VERIFY_FAILED')
  assert.equal(bridge.ready(),false)
  assert.ok(!JSON.stringify(await bridge.handle({op:'status'})).includes('private-challenge'))
})

function event(account,type,kind,raw=payload,referenceInfo) {
  const push=inboundFromPush({cmd:500,conversationId:kind===1?'0:1:10001:20002':'70001',conversationType:kind,
    conversationShortId:'90001',content:raw,senderUid:'20002',serverMessageId:'1001',clientMessageId:'cc1',
    createTime:'1797120000000',messageType:type,referenceInfo,raw:{}})
  return MessageEvent.fromInbound(push,account)
}
test('group reply carries only a live native reference and detects changes',async t=>{
  const {account,client,bridge}=connected(t)
  await bridge.handle({...who,op:'configure',revision:4,cursor:0})
  const ref={refMessageId:'987',refMessageStatus:0,hint:'untrusted-hint'}
  client.emit('message',event(account,7,2,JSON.stringify({text:'继续'}),ref))
  const m=bridge.journal.next(0)
  assert.equal(m.reference,'987')
  assert.ok(!JSON.stringify(m).includes(ref.hint))
  assert.equal(bridge.journal.changed(m.thread,m.id,m),false)
  assert.equal(bridge.journal.changed(m.thread,m.id,{...m,reference:'988'}),true)
})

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

test('original chat gets one binary image or file even after a duplicate',async t=>{
  const {bridge}=connected(t)
  await bridge.handle({...who,op:'configure',revision:4,cursor:0})
  const delivered=[]
  bridge.contact=thread=>({sendMsg:async message=>{
    delivered.push([thread,message])
    return {statusCode:0,clientMessageId:'a',requestClientId:'a',echoedClientId:'a',serverMessageId:'987'}
  }})
  const denied={...who,op:'send',thread:'70001',revision:4,operation:'stale',artifact:{kind:'jpeg',name:'x.jpg',payload:'AQI='}}
  assert.equal((await bridge.handle(denied,async()=>false)).state,'FAILED')
  for (const kind of ['png','docx']) {
    const request={...who,op:'send',thread:'70001',revision:4,operation:kind,artifact:{kind,name:'sample.'+kind,payload:'AQI='}}
    await bridge.handle(request,async()=>true)
    await bridge.handle(request,async()=>true)
  }
  assert.deepEqual(delivered,[['70001',{type:'image',data:Buffer.from([1,2])}],
    ['70001',{type:'file-upload',name:'sample.docx',data:Buffer.from([1,2])}]])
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
    const result=receipt({...r,statusMsg:'sensitive',checkMessage:'sensitive'})
    assert.equal(result.state,expected,variant)
    assert.ok(!JSON.stringify(result).includes('sensitive'))
    if (variant==='rejected') assert.deepEqual(result,{state:'FAILED',send:r.requestClientId,statusCode:3,checkCode:10509,restricted:true})
    if (variant==='conflict') assert.deepEqual(result,{state:'UNKNOWN'})
    if (variant==='moderation') assert.equal(result.checkCode,10502)
  }
})


const settled = () => new Promise(setImmediate)
test('real SDK seed and roster are separate; restore existing addresses and retry incomplete pages',async t=>{
  const {account:a,bridge}=connected(t)
  const base=folder(t)
  const info={lastMessageTime:1000,coreExt:{},settingExt:{},readIndex:'0',readIndexV2:'0',minIndex:'0',minIndexV2:'0',
    conversationType:2,isGroup:true,isParticipant:true,inboxType:0,members:[]}
  const group={...info,conversationId:'70001',conversationShortId:'90001',name:'聚餐群'}
  const left={...group,conversationId:'70002',isParticipant:false}
  const unknown={...group,conversationId:'70003',isParticipant:undefined}
  const dm={...info,conversationId:'0:1:10009:20002',conversationShortId:'88888',conversationType:1,isGroup:false}
  const stranger={...dm,conversationId:'0:1:10009:20003',mode:1,coreExt:{stranger:a.uid},isInStrangerBox:true}
  let failed=true,groups=0,rosters=0
  const im={
    listFriends:async()=>{
      rosters++
      const friendUids=['20002','20003','20004']
      return {statusCode:0,friendUids,userList:friendUids.map(uid=>({uid,nickname:'friend'})),hasMore:false}
    },
    listThreads:async options=>{
      if (!options.cursor) return {statusCode:0,threads:[],conversations:[group,dm,left,unknown,stranger]}
      groups++
      return {statusCode:0,conversations:[group],cursor:options.cursor,hasMore:failed}
    }
  }
  a.setAccountState('logging-in')
  a.sender={imService:im}
  a.stateStore=createImStateStore({accountDir:join(base,'accounts',a.uid),userId:a.uid})
  t.after(()=>a.stateStore.close())
  a.inboxFeature=new ImInboxQueries(im,a.imUid,a.stateStore)
  await a.seedThreadShortIds(a.loginGeneration)
  a.completeLogin()
  await a.getFriendList()
  assert.equal(a.fl.get('20002').conversationShortId,'')
  assert.equal(a.gl.size,0)
  assert.equal(a.stateStore.listGroups(),undefined)
  const d=bridge.directory=new ContactDirectory(a,account=>cachedGroups(account,base))
  const read=()=>bridge.handle({...who,op:'directory'})
  const first=await read()
  assert.equal(first.status,'LOADING')
  assert.deepEqual(first.peers.map(p=>p.thread),[dm.conversationId,group.conversationId])
  await settled()
  assert.equal((await read()).status,'PARTIAL')
  assert.equal(a.fl.get('20002').conversationShortId,dm.conversationShortId)
  assert.equal(bridge.contact(left.conversationId),undefined)
  assert.equal(bridge.contact(unknown.conversationId),undefined)
  assert.equal(bridge.contact(stranger.conversationId),undefined)
  assert.equal(groups,1)
  assert.equal(await bridge.verify({thread:dm.conversationId}),true)
  failed=false
  d.groups.next=0
  await read()
  await settled()
  assert.equal((await read()).status,'READY')
  assert.equal(groups,2)
  assert.equal(rosters,3)
  assert.equal(a.stateStore.listGroups().length,1)
  assert.equal(await bridge.verify({thread:group.conversationId}),true)
})
test('an unavailable directory is not an empty directory; single flight survives retries',async()=>{
  let calls=0, release
  const pending=new Promise(resolve=>{release=resolve})
  const a={fl:new Map(),gl:new Map(),getFriendList:async()=>[],getGroupList:async()=>{
    calls++
    if (calls===1) {await pending;throw Error('temporary')}
    return []
  }}
  const d=new ContactDirectory(a)
  d.refresh(); d.refresh()
  assert.equal(calls,1)
  assert.equal(d.status(0),'LOADING')
  release()
  await settled()
  assert.equal(d.status(0),'UNAVAILABLE')
  d.groups.next=0
  d.refresh()
  await settled()
  assert.equal(d.status(0),'READY')
  assert.equal(calls,2)
})

test('membership must be confirmed, cache revocation overrides a stale roster',()=>{
  const group={threadId:'12',groupId:'12',conversationShortId:'45'}
  const a={fl:new Map(),gl:new Map([[group.groupId,group]])}
  const d=new ContactDirectory(a)
  assert.equal(d.contacts().length,0)
  group.isParticipant=true
  assert.equal(d.contacts().length,1)
  a.cachedConversation=()=>({isParticipant:false})
  assert.equal(d.contacts().length,0)
})

function historyGroup(t,imService) {
  const {bridge,account}=connected(t)
  account.sender={imService}
  const group=account.bindGroup('701','9007199254740993',{isParticipant:true,inboxType:3})
  account.gl.set(group.groupId,group)
  return {bridge,group,request:{...who,op:'history',thread:group.threadId}}
}

test('directory lists group members without history, excludes self and rejects a departed group',async t=>{
  const {bridge,group,request}=historyGroup(t,{})
  const lookup={...request,op:'members'}
  group.getMemberList=async()=>new Map([[who.account,{}],[who.identity,{}],['3001',{}],['3002',{uid:'3003'}]])
  assert.deepEqual(await bridge.handle(lookup),{members:[{uid:'3001',name:'3001'}]})
  group.getMemberList=async()=>{group.updateMetadata({isParticipant:false});return new Map([['3001',{}]])}
  await assert.rejects(bridge.handle(lookup))
})

test('account, direct and group faces respect local remarks, room aliases and missing data',async()=>{
  const friend={uid:'2',remark:'小王',nickname:'王先生',avatar:'friend'}
  const profiles=new Profiles({uid:'1',profile:{nickname:'本人',avatarThumb:'self'},fl:new Map([['2',friend]])})
  const group={groupId:'8',name:'8',memberList:new Map([['2',{alias:'同事',avatar:'member'}]])}
  const rows=[{sender:'1',outgoing:true},{sender:'2'}]
  assert.equal(label(group),'群聊')
  assert.deepEqual(profiles.directory(group,rows),[{name:'小王',avatar:'member'},{name:'本人',avatar:'self'}])
  assert.equal(rows[1].displayName,'小王')
  friend.remark=''
  assert.equal(profiles.sender(group,rows[1]).name,'同事')
  assert.deepEqual(profiles.sender(friend,rows[1]),{name:'王先生',avatar:'friend'})
  const contact={uid:'3',nickname:'3',secUid:'sec',getProfile:async()=>{throw Error('offline')}}
  const page=await profiles.display(contact,{messages:[{sender:'3',text:'保留原文'}]})
  assert.equal(page.messages[0].displayName,'好友')
  assert.equal(page.messages[0].text,'保留原文')
})

test('assistant avatar comes only from the verified login',async t=>{
  const {bridge,account}=connected(t)
  account.getProfile=async()=>({uid:who.account,avatarThumb:'own'})
  const request={...who,op:'avatar',thread:'',author:''}
  assert.deepEqual(await bridge.handle(request),{author:who.account,avatar:'own'})
  await assert.rejects(bridge.handle({...request,identity:'2002'}))
  account.getProfile=async()=>({uid:'2002',avatarThumb:'other'})
  await assert.rejects(bridge.handle(request))
})

test('direct avatar uses the selected friend without exposing the profile',async t=>{
  const {bridge,account}=connected(t)
  const friend={threadId:'0:1:10001:3001',uid:'3001',conversationShortId:'802',avatar:'face',signature:'private'}
  account.fl.set(friend.uid,friend)
  const lookup={...who,op:'avatar',thread:friend.threadId,author:''}
  assert.deepEqual(await bridge.handle(lookup),{author:'3001',avatar:'face'})
  await assert.rejects(bridge.handle({...lookup,author:'3002'}))
  friend.blocked=true
  await assert.rejects(bridge.handle(lookup))
})

test('avatar is bound to the signed-in account and exact group member',async t=>{
  const {bridge,group,request}=historyGroup(t,{})
  group.getMemberList=async()=>new Map([['3001',{avatar:'portrait'}]])
  const lookup={...request,op:'avatar',author:'3001'}
  assert.deepEqual(await bridge.handle(lookup),{author:'3001',avatar:'portrait'})
  await assert.rejects(bridge.handle({...lookup,author:'3002'}))
  await assert.rejects(bridge.handle({...lookup,identity:'2002'}))
})

test('only display history resolves sparse member snapshots and rejects mismatched profiles',async t=>{
  const calls=[]
  const {bridge,group,request}=historyGroup(t,{
    getMessages:async()=>({statusCode:0,messages:['3001','3002'].map((senderUid,i)=>({
      msgId:String(901+i),threadId:'701',senderUid,msgType:7,content:'{"text":"hello"}',createTime:1700000000+i
    }))}),
    resolveUsers:async ids=>{
      calls.push(ids.sort())
      return [{uid:'3001',secUid:'one',nickname:'小林',avatarThumb:'https://image.invalid/a'},
        {uid:'9999',secUid:'two',nickname:'错误用户'}]
    }
  })
  group.getMemberList=async()=>new Map([['3001',{secUid:'one'}],['3002',{secUid:'two'}]])
  const ordinary=await bridge.handle(request)
  assert.equal(calls.length,0)
  assert.ok(ordinary.messages.every(m=>!('displayName' in m) && !('avatar' in m)))
  for (let i=0;i<2;i++) {
    const page=await bridge.handle({...request,display:true})
    const byId=new Map(page.messages.map(m=>[m.sender,m]))
    assert.equal(byId.get('3001').displayName,'小林')
    assert.equal(byId.get('3001').avatar,'https://image.invalid/a')
    assert.equal(byId.get('3002').displayName,'')
  }
  assert.deepEqual(calls,[['one','two']])
})

test('owner history reads a single existing group via the SDK inbox transport without opening or caching it',async t=>{
  const commands=[]
  const cursor='9007199254740995'
  const api=new ImInboxApi({async sendCookieProto(cmd,inbox,path,body){
    const q=body.messagesInConversationBody
    const older=String(q.anchorIndex)===cursor
    commands.push([cmd,inbox,path,q.conversationId,String(q.conversationShortId),q.conversationType,q.direction,q.limit,String(q.anchorIndex)])
    const message={conversationId:q.conversationId,conversationShortId:q.conversationShortId,conversationType:2,
      serverMessageId:older?'901':'902',sender:'3001',messageType:7,content:'{"text":"from history"}',createTime:1700000000}
    return {body:{messagesInConversationBody:{messages:[message,{...message,conversationId:'702'},
      {...message,conversationType:1},{...message,conversationShortId:'702'},{...message,status:1}],
      hasMore:!older,nextCursor:older?'0':cursor}}}
  }})
  const {bridge,request}=historyGroup(t,api)
  await assert.rejects(bridge.handle({...request,identity:'999'}))
  await assert.rejects(bridge.handle({...request,thread:'702'}))
  await assert.rejects(bridge.handle({...request,before:'platform:invalid'}))
  assert.deepEqual((await bridge.handle({...request,op:'messages'})).messages,[])
  assert.equal(commands.length,0)
  const page=await bridge.handle(request)
  assert.equal(page.source,'platform')
  assert.deepEqual(page.messages.map(m=>m.id),['902'])
  assert.equal(page.nextCursor,'platform:'+cursor)
  const older=await bridge.handle({...request,before:page.nextCursor})
  assert.equal(older.nextCursor,null)
  assert.equal(older.messages[0].id,'901')
  const detail=await bridge.handle({...request,anchor:'901'})
  assert.equal(detail.anchor.text,'from history')
  assert.deepEqual((await bridge.handle({...request,op:'messages'})).messages,[])
  assert.deepEqual(commands,['0',cursor,cursor].map(anchor=>[301,3,'/v1/message/get_by_conversation',
    '701','9007199254740993',2,1,50,anchor]))
})

test('history reports partial cache on failure, never mixes cursors or returns data after leaving a group',async t=>{
  const im={getMessages:async()=>{throw Error('network')}}
  const {bridge,group,request}=historyGroup(t,im)
  bridge.snapshot=()=>[{id:'1'}]
  const result=await bridge.handle(request)
  assert.equal(result.source,'fallback')
  assert.equal(result.partial,true)
  assert.equal(result.messages[0].id,'1')
  await assert.rejects(bridge.handle({...request,before:'platform:123'}))
  im.getMessages=async()=>({statusCode:0,messages:[]})
  assert.deepEqual((await bridge.handle(request)).messages,[])
  im.getMessages=async()=>{group.updateMetadata({isParticipant:false});return {statusCode:0,messages:[]}}
  await assert.rejects(bridge.handle(request),/Conversation changed/)
  await assert.rejects(bridge.handle(request),/Unavailable conversation/)
})

test('history isolates a direct chat and omits recalled rows, pairing codes and raw card fields',async t=>{
  const row={threadId:'701',senderUid:'3001',msgType:7,content:'{"text":"old"}',createTime:1700000000}
  const calls=[]
  const {bridge,request}=historyGroup(t,{async getMessages(q){
    calls.push(q.threadId)
    return {statusCode:0,messages:[
      {...row,msgId:'41'}, {...row,msgId:'42',content:'{"text":"LinkMind-00000000-0000-0000-0000-000000000000"}'},
      {...row,msgId:'43',msgType:8,content:payload}, {...row,msgId:'44',deleted:true}
    ]}
  }})
  const friend={threadId:'0:1:10001:3001',uid:'3001',conversationShortId:'802'}
  bridge.account.fl.set(friend.uid,friend)
  assert.ok(bridge.contact(friend.threadId))
  assert.deepEqual((await bridge.handle({...request,thread:friend.threadId})).messages,[])
  bridge.account.cachedMessage=(_,id)=>id==='41' ? {status:1} : undefined
  const page=await bridge.handle(request)
  assert.deepEqual(calls,[friend.threadId,'701'])
  assert.deepEqual(page.messages.map(m=>m.id),['43'])
  assert.equal(page.messages[0].share.id,'7391234567890123456')
  assert.ok(!JSON.stringify(page).includes('not-for-model'))
})

test('a profile follows the bound direct contact and keeps private display metadata local',async t=>{
  const {bridge,account}=connected(t)
  const friend={threadId:'0:1:10001:3001',uid:'3001',conversationShortId:'802',secUid:'bound',
    signature:'photography',nickname:'old',remark:'private',avatar:'private-url'}
  account.fl.set(friend.uid,friend)
  const request={...who,op:'profile',thread:friend.threadId}
  assert.equal((await bridge.handle(request)).coverage,'cached friend directory')
  friend.getProfile=async()=>({uid:'3001',secUid:'bound',nickname:'Alex',avatarThumb:'private-url'})
  const profile=await bridge.handle(request)
  assert.equal(profile.nickname,'Alex')
  assert.equal(profile.signature,'photography')
  assert.ok(!JSON.stringify(profile).includes('private'))
  friend.getProfile=async()=>({uid:'3002',secUid:'bound',nickname:'mismatch'})
  await assert.rejects(bridge.handle(request),/Contact changed/)
  friend.blocked=true
  await assert.rejects(bridge.handle(request),/Unavailable/)
})

test('verified web route can replace a restricted SDK without fallback or duplicate submission',async t=>{
  const {bridge}=connected(t)
  await bridge.handle({...who,op:'configure',revision:4,cursor:0})
  bridge.restricted=true
  let count=0
  bridge.contact=()=>({sendMsg:()=>{count+=100}})
  bridge.web={surface:async()=>true,send:async(uid,thread,text,send)=>{
    count++
    assert.deepEqual([uid,thread,text],[who.account,'70001','hello'])
    return {state:'UNKNOWN',send}
  }}
  const request={...who,op:'send',thread:'70001',revision:4,operation:'web-id',text:'hello'}
  assert.equal((await bridge.handle({op:'status'})).web,'READY')
  for (const op of ['send','send','receipt'])
    assert.equal((await bridge.handle({...request,op})).state,'UNKNOWN')
  assert.equal(count,1)
  bridge.web=undefined
  await assert.rejects(bridge.handle({...request,operation:'new'}),/Inactive/)
  assert.equal(count,1)
})

test('recovery keeps unproven gaps and discards pages after revocation',async t=>{
  let release
  const im={getMessages:()=>new Promise(resolve=>{release=resolve})}
  const {bridge,group}=historyGroup(t,im)
  const configure=revision=>bridge.handle({...who,op:'configure',revision,cursor:0})
  const row={threadId:'701',msgId:'99',senderUid:'3001',msgType:7,content:'{"text":"offline"}',createTime:1700000000}
  bridge.interrupted()
  assert.ok((await configure(1)).needsScope)
  const scope=[{thread:'701',anchor:'80'}]
  await bridge.handle({...who,op:'recover',revision:1,scope})
  await configure(0)
  release({statusCode:0,messages:[row]})
  await new Promise(resolve=>setImmediate(resolve))
  assert.equal(bridge.snapshot(group).length,0)
  assert.equal(bridge.gap,true)
  await configure(2)
  await bridge.handle({...who,op:'recover',revision:2,scope})
  release({statusCode:0,messages:[row],hasMore:false})
  await new Promise(resolve=>setImmediate(resolve))
  assert.equal(bridge.gap,true)
  assert.equal(bridge.snapshot(group)[0].id,'99')
  assert.equal(bridge.journal.next(0),null)
  bridge.invalidate('701','99')
  assert.equal(bridge.snapshot(group).length,0)
})

test('without a prior message recovery checks one page and leaves coverage unknown',async t=>{
  let calls=0
  const {bridge}=historyGroup(t,{getMessages:async()=>{
    calls++
    return {statusCode:0,messages:[],hasMore:true,nextCursor:'100'}
  }})
  bridge.interrupted()
  await bridge.handle({...who,op:'configure',revision:1,cursor:0})
  await bridge.handle({...who,op:'recover',revision:1,scope:[{thread:'701'}]})
  await new Promise(resolve=>setImmediate(resolve))
  const status=await bridge.handle({op:'status'})
  assert.equal(status.recovery.unanchored,1)
  assert.equal(status.recovery.checked,0)
  assert.equal(status.recovery.pending,0)
  assert.equal(status.gap,true)
  assert.equal(calls,1)
})
