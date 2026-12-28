// Loaded only in the disposable replay bundle. The SDK client and network are simulated.
import {EventEmitter} from 'node:events'
import {appendFileSync, existsSync, readFileSync, unlinkSync, writeFileSync} from 'node:fs'
import {randomUUID} from 'node:crypto'

globalThis.fetch=async url=>{
  if (String(url)==='https://test.byteimg.com/meeting.txt') return new Response('sample meeting minutes')
  if (String(url)==='https://test.douyinvod.com/voice.wav') {
    const wav=Buffer.alloc(32044)
    wav.write('RIFF'); wav.writeUInt32LE(32036,4); wav.write('WAVEfmt ',8)
    wav.writeUInt32LE(16,16); wav.writeUInt16LE(1,20); wav.writeUInt16LE(1,22)
    wav.writeUInt32LE(16000,24); wav.writeUInt32LE(32000,28); wav.writeUInt16LE(2,32)
    wav.writeUInt16LE(16,34); wav.write('data',36); wav.writeUInt32LE(32000,40)
    return new Response(wav)
  }
  if (String(url)!=='https://test.douyinpic.com/pixel.png') throw Error('Unexpected network request')
  return new Response(Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/aZkAAAAASUVORK5CYII=','base64'))
}

export function configureLogger() {}
export function createClient(options) {
  if (options.autoLoad !== false) throw Error('Unexpected session discovery')
  const client = new EventEmitter()
  const log = row => appendFileSync('../observed.jsonl', JSON.stringify(row)+'\n')
  const contact = fields => {
    const rows=[]
    return {...fields, rows, getCachedHistory:n=>fields.groupId && existsSync('../remote-only') ? [] : rows.slice(-n),
      getCachedMessageByClientId:id=>rows.find(row=>row.clientMessageId===id),
      async sendMsg(text) {
        const id=randomUUID()
        if (text.type==='file-upload') {
          if (!text.name.endsWith('.docx') || text.data.slice(0,2).toString()!=='PK') throw Error('Bad file')
          text='[verified file]'
        }
        log({thread:fields.threadId, text, sent:id})
        if (text.includes('timeout-answer')) throw Error('lost response')
        if (existsSync('../send-response.json')) {
          const reply=JSON.parse(readFileSync('../send-response.json','utf8'))
          throw Object.assign(Error('synthetic send response'),{response:{...reply,clientMessageId:id,
            requestClientId:id,echoedClientId:id,statusMsg:'never store raw status text'}})
        }
        const serverMessageId=String(Date.now())
        rows.push({msgId:serverMessageId,threadId:fields.threadId,senderUid:a.imUid,createTime:Date.now(),
          content:JSON.stringify({text}),status:0,msgType:7,clientMessageId:id})
        return {statusCode:0,clientMessageId:id,requestClientId:id,echoedClientId:id,serverMessageId}
      }}
  }
  const friend=contact({threadId:'0:1:10001:20002',uid:'20002',conversationShortId:'213',nickname:'本人',signature:'城市摄影',avatar:'https://image.invalid/friend'})
  const group=contact({memberList:new Map([['30003',{nickname:'小林',avatar:'https://image.invalid/member'}]]),threadId:'70001',groupId:'70001',conversationShortId:'70001',name:'聚餐群',isParticipant:true})
  const roster=async (map,id,contact)=>{
    if (existsSync('../directory-down')) throw Error('temporary directory failure')
    map.set(id,contact)
    return [contact]
  }
  const a={nickname:'回放助手',profile:{avatarThumb:'https://image.invalid/self'},uid:existsSync('../other')?'10002':'10001',imUid:'10009',state:'offline',fl:new Map(),gl:new Map(),
    im:{async getMessages(q) {
      log({history:q.threadId})
      const until=Date.now()+15000
      while (existsSync('../pause-history') && Date.now()<until)
        await new Promise(resolve=>setTimeout(resolve,40))
      if (q.threadId===friend.threadId && q.conversationShortId===friend.conversationShortId && q.conversationType===1)
        return {statusCode:0,messages:friend.rows.slice().reverse(),hasMore:false}
      if (q.threadId!==group.threadId || q.conversationShortId!==group.conversationShortId || q.conversationType!==2)
        throw Error('Unexpected history scope')
      if (existsSync('../history-down')) throw Error('platform unavailable')
      const source=existsSync('../history.json') ? JSON.parse(readFileSync('../history.json','utf8')) : group.rows
      const end=q.cursor ? source.findIndex(m=>m.msgId===q.cursor) : source.length
      const messages=source.slice(Math.max(0,end-q.count),end).reverse()
      return {statusCode:0,messages,hasMore:end>q.count,cursor:messages.at(-1)?.msgId}
    }},
    getGroupList() {return roster(a.gl,group.groupId,group)},
    getFriendList(){return roster(a.fl,friend.uid,friend)},
    async continueLogin() {
      setTimeout(() => client.emit('system.login.verification',{account:a,verification:{
        async open() {
          await new Promise(resolve => setTimeout(resolve,700))
          setTimeout(online,350)
        }
      }}),500)
    }}
  function online(){
    a.state='online'
    client.emit('system.online',{account:a})
    log({online:true})
  }
  let restore=false
  client.createAccount = config => {restore=Boolean(config.accountId); return a}
  client.login=async () => {
    if (restore) online()
    else client.emit('system.login.qrcode',{account:a,qrcodeBase64:'c3ludGhldGlj'})
  }
  client.logout=async ()=>{a.state='offline'}
  setInterval(()=>{
    if (existsSync('../crash')) {
      unlinkSync('../crash')
      process.exit(1)
    }
    if (a.state!=='online' || !existsSync('../input.json')) return
    const item=JSON.parse(readFileSync('../input.json','utf8'))
    if (!item.id || item.id===client.last) return
    client.last=item.id
    const c=item.group ? group : friend
    const senderUid=item.own ? a.imUid : item.sender || '20002'
    const type=item.type ?? 7
    const row={msgId:item.id,threadId:c.threadId,senderUid,content:item.body,referenceInfo:item.referenceInfo,
      createTime:Date.now(),status:0,msgType:type,clientMessageId:randomUUID()}
    if (item.remove) {
      c.rows.forEach(x=>{if (x.msgId===item.remove) x.deleted=true})
      client.emit('notice.message.recall',{conversationId:c.threadId,serverMessageId:item.remove})
    } else {
      c.rows.push(row)
      const e={account:a,friend,group,threadId:c.threadId,chatType:item.group?'group':'private',
        referenceInfo:item.referenceInfo, isMentionMe:!!item.mention,senderUid,rawContent:row.content,messageType:type,
        serverMessageId:item.id,createTime:String(row.createTime),status:0}
      client.emit('message',e)
      if (item.duplicate) client.emit('message',e)
    }
    writeFileSync('../received',item.id)
  },50)
  return client
}
