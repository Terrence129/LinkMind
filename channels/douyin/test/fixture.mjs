// Loaded only in the disposable replay bundle. The real SDK is not present there.
import {EventEmitter} from 'node:events'
import {appendFileSync, existsSync, readFileSync, unlinkSync, writeFileSync} from 'node:fs'
import {randomUUID} from 'node:crypto'

export function configureLogger() {}
export function createClient(options) {
  if (options.autoLoad !== false) throw Error('Unexpected session discovery')
  const client = new EventEmitter()
  const log = row => appendFileSync('../observed.jsonl', JSON.stringify(row)+'\n')
  const contact = fields => {
    const rows=[]
    return {...fields, rows, getCachedHistory:n=>rows.slice(-n),
      async sendMsg(text) {
        const id=randomUUID()
        log({thread:fields.threadId, text, sent:id})
        if (text.includes('timeout-answer')) throw Error('lost response')
        const serverMessageId=String(Date.now())
        rows.push({msgId:serverMessageId,threadId:fields.threadId,senderUid:a.imUid,createTime:Date.now(),
          content:JSON.stringify({text}),status:0,msgType:7,clientMessageId:id})
        return {statusCode:0,clientMessageId:id,requestClientId:id,echoedClientId:id,serverMessageId}
      }}
  }
  const friend=contact({threadId:'0:1:10001:20002',uid:'20002',conversationShortId:'213',nickname:'本人'})
  const group=contact({threadId:'70001',groupId:'70001',conversationShortId:'70001',name:'聚餐群',isParticipant:true})
  const a={uid:'10001',imUid:'10009',state:'offline',fl:new Map([[friend.uid,friend]]),gl:new Map([[group.groupId,group]]),
    async getGroupList() {return [group]},async getFriendList(){return [friend]},
    async continueLogin() { setTimeout(online,750) }}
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
    const senderUid=item.own ? a.imUid : '20002'
    const type=item.type ?? 7
    const row={msgId:item.id,threadId:c.threadId,senderUid,content:item.body,
      createTime:Date.now(),status:0,msgType:type,clientMessageId:randomUUID()}
    if (item.remove) {
      c.rows.forEach(x=>{if (x.msgId===item.remove) x.deleted=true})
      client.emit('notice.message.recall',{conversationId:c.threadId,serverMessageId:item.remove})
    } else {
      c.rows.push(row)
      const e={account:a,friend,group,threadId:c.threadId,chatType:item.group?'group':'private',
        isMentionMe:!!item.mention,senderUid,rawContent:row.content,messageType:type,
        serverMessageId:item.id,createTime:String(row.createTime),status:0}
      client.emit('message',e)
      if (item.duplicate) client.emit('message',e)
    }
    writeFileSync('../received',item.id)
  },50)
  return client
}
