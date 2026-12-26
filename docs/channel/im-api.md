# LinkMind 消息接口

沿用登录会话、Origin 与 X-LinkMind-Owner 校验。以下路径相对 `/api/im`。除附件上传外，写接口使用 JSON。标识符是 UUID 字符串，客户端请求号 clientId 是 1–100 字符的随机串，时间为 ISO 8601 UTC。除明确标出可空、可选的字段外，空文本为 ""，空集合为 []。失败保留 HTTP 状态码，返回 `{message}`。

```ts
type Card = {name:string, bio:string, avatar:string} // 头像是短文字或表情
type Person = {owner:string, username:string, human:Card, agent:Card}
type Contact = {peer:Person, status:'FRIEND'|'INCOMING'|'OUTGOING'|'NONE', note:string, greeting:string, blocked:boolean}
type Role = 'OWNER'|'ADMIN'|'MEMBER'
type Room = {
  id:string, kind:'DIRECT'|'GROUP', peer:Person|null, title:string, announcement:string,
  invitePolicy:'ALL'|'ADMINS', role:Role, memberCount:number, latestSeq:number, readSeq:number,
  unread:number, pinned:boolean, muted:boolean, draft:string, draftVersion:number, draftEpoch:number|null, updatedAt:string,
  last:Message|null, epoch:number, membershipVersion:number, settingsVersion:number, canSend:boolean
}
type Identity = 'HUMAN'|'AGENT'
type Message = {
  id:string, roomId:string, seq:number, owner:string, senderKind:Identity, sender:Card,
  clientId:string, kind:'TEXT'|'IMAGE'|'VIDEO'|'VOICE'|'FILE'|'EMOJI'|'LINK'|'LOCATION'|'CARD'|'BUNDLE'|'SYSTEM',
  text:string, attachment:{id:string,name:string,mime:string,bytes:number,thumbnail:boolean}|null,
  url:string, latitude:number|null, longitude:number|null, card:Person|null, cardKind:Identity|null,
  items:Message[], reply:Message|null, favorite:boolean, createdAt:string, recalledAt:string|null, agentOwner:string|null, forwarded:boolean
}
```

## 联系人与会话

| 方法和路径 | 请求与响应 |
|---|---|
| GET /state | 返回 {me:Person,contacts:Contact[],rooms:Room[]}，房间按置顶和最近活动排序 |
| GET /people?q= | 按完整用户名查询，返回 Person[]，不列出自己和拉黑自己的人 |
| PUT /profile | {kind:Identity,name,bio,avatar} 返回 Person，名字最长 40，简介 200，头像 12 |
| POST /contacts/{peer} | {action:'REQUEST'\|'ACCEPT'\|'REJECT'\|'REMOVE'\|'BLOCK'\|'UNBLOCK'\|'NOTE',greeting?:string,note?:string} 返回 204。附言最多 200，备注最多 60。拉黑同时删除好友关系 |
| POST /direct | {peer:string} 返回 Room，必须是好友 |
| POST /groups | {title:string,members:string[],invitePolicy?:'ALL'\|'ADMINS'} 返回 Room。成员填好友 owner，不含本人。群 2–500 人，名称最多 60，默认 ALL |
| GET /rooms/{id}/members | 返回 {person:Person,role:Role}[] |
| POST /rooms/{id}/group | {epoch:number,settingsVersion?:number,action:'EDIT'\|'INVITE'\|'ROLE'\|'TRANSFER'\|'REMOVE'\|'LEAVE'\|'DISBAND',title?:string,announcement?:string,invitePolicy?:'ALL'\|'ADMINS',members?:string[],peer?:string,role?:'ADMIN'\|'MEMBER'} 返回 204。EDIT 必传 settingsVersion，可部分更新（公告最多 2000）。INVITE 用 members，ROLE 用 peer 和 role，TRANSFER 与 REMOVE 用 peer。群主移交后方可退出，管理员可改名称公告、邀请、移除普通成员。仅群主可改邀请策略 |
| PATCH /rooms/{id} | {membershipVersion:number,pinned?:boolean,muted?:boolean,readSeq?:number,draft?:string,draftVersion?:number,draftEpoch?:number\|null,confirmAudience?:boolean} 返回 {draftVersion:number,draftEpoch:number\|null}。已读序号只增，草稿最多 10000，写草稿必须带版本，冲突返回 409。发出后客户端按原版本主动清空草稿 |

## 消息

| 方法和路径 | 请求与响应 |
|---|---|
| GET /messages/{id} | 返回当前有权查看的 Message，包括已经撤回的占位消息 |
| GET /rooms/{id}/messages | ?before=seq 或 ?after=seq（不含游标），可加 q 和 limit（默认 50，最多 100）。返回 Message[] 升序，默认最近一页，after 为从游标往后第一页面 |
| GET /rooms/{id}/sent/{clientId} | 断线或重启后按请求号查本人 HUMAN 发出的消息，返回 Message[]，尚未发出或已不可见返回 [] |
| POST /rooms/{id}/messages | {clientId,kind,text?,attachmentId?,url?,latitude?,longitude?,cardOwner?,cardKind?,replyId?,agentOwner?,agentGrantVersion?,agentAudienceRevision?,epoch} 返回 Message。TEXT、EMOJI 需要文本，IMAGE、VIDEO、VOICE、FILE 需要本人上传的附件，LINK 需要 http(s) 地址，LOCATION 需要经纬度，CARD 需要 owner 和身份类型。可附正文最多 10000 字和同会话 replyId。明确点名时同时传 agentOwner、选择该助手时的 agentGrantVersion 与 agentAudienceRevision。转发不继承点名。不能伪造发言身份或发送 SYSTEM、BUNDLE。重试复用相同 clientId，其他账号看不到这个请求号 |
| POST /rooms/{id}/forward | {clientId:string,messageIds:string[],merged:boolean,epoch:number} 返回 Message[]。路径为目标房间。选 1–50 条同一来源会话、可见且未撤回的消息，合并发出一条 BUNDLE，逐条按所选顺序发出。禁止套娃合并 |
| POST /messages/{id}/recall | 空请求，返回 204。本人可在 2 分钟内撤回本人发送的人类消息。撤回后正文清空，引用只能显示撤回状态 |
| PUT /messages/{id}/favorite | {favorite:boolean} 返回 204 |
| GET /favorites | ?before=上页末条消息 UUID，可加 q 和 limit，返回 Message[]，按收藏时间倒序 |
| GET /search | ?q=关键词，before 与 limit 同收藏。返回所有可见会话内 Message[]，按消息时间倒序 |

GET /events 只提示失效。重连、回到前台和收到变更后重取状态并刷新可见会话，跨页用 seq 补收，按 id 去重，删除退出的会话缓存。好友关系失效后私聊保留历史且 canSend=false。新成员从加入时可见，离群后不可再读。发送和转发携带目标会话的 epoch。重试沿用原值，成员或权限已变化则返回 409，需要重新核对。转发由服务器标记 forwarded=true，是使用者主动发送的独立副本，按发送当时的内容保存，引用和收藏随原消息撤回失效。

## 如何固定提交时的受众和版本

操作以当前账号的会话快照和明确选择为准。必需字段缺失返回 400，版本冲突返回 409，当前已无权限时返回 403 或 404。网络重试应沿用原请求内容、操作号与版本。收到冲突后刷新并请本人核对，禁止自动换用新版本重放。

| 版本 | 作用 |
|---|---|
| Room.epoch | 发送、转发和群管理都要提供。在锁定目标会话后核对当前权限和版本。成员、角色、实际邀请策略变化或私聊解除好友关系会推进版本 |
| Room.settingsVersion | 修改群名称、公告或邀请策略还须提供打开编辑表单时的群资料版本。每次保存后递增，单独修改群名和公告不会重置助手授权 |
| Room.membershipVersion | 对本人和该会话生效。每次写入草稿、已读位置、置顶或免打扰都要提供本次加入时的版本。它等于本次可见的首条消息序号，离群或被移除后重入会严格增加。其他成员加入后保留正文，要求重新核对收件人 |
| Room.draftVersion | 同一次成员资格内，每次写草稿都要提供读取时的草稿版本，与 membershipVersion 在同一条更新语句中比对。相同版本不能重复修改 |
| Room.draftEpoch | 跟随正文保存的房间版本。空草稿与收件人未知的旧稿为 null。恢复、自动保存和离线合并不能把旧正文升级到新收件人。成员名单相同但权限有变化仍需确认 |
| agentGrantVersion | 使用选中助手的 grants[].version。任一方拉黑、解除拉黑或对方重授、调整媒体权限都会淘汰旧点名。本人授权仍使用本人的原始版本 |
| agentAudienceRevision | 使用同一条 grants[].audienceRevision。仅 grants[].canAddress 为 true 的助手能面向全体答复。缺一项证据返回 400，过时返回 409，当前已被禁止则返回 403。只带 replyId 是普通引用，不唤醒助手 |

草稿的确认与发送是两次独立操作。首次输入记录当时的 Room.epoch，后续编辑保留这份 draftEpoch。用户核对名单后，以 confirmAudience=true、当前收件人的 epoch、原成员版本及草稿版本写入同一份正文。任一版本不符都返回 409 并保留云端原稿。只有收到成功回执后才允许再次手动发送。未确认的旧云稿也会阻止旧客户端直接使用最新 epoch 发送。清空正文会移除收件人记录。

## 目录、通知和附件

Channel 标签通过 `GET /api/channel/apps` 取得外部应用目录。前端独立加入 LinkMind 标签并以 `app=im` 选择原生会话。原生聊天不申请外部应用控制权。以下路径仍相对 `/api/im`。

| 方法和路径 | 请求与响应 |
|---|---|
| GET /events | 同源 SSE。事件名 sync、固定数据 1，不带消息或成员。连接超时 30 分钟，客户端自动重连。每账号每节点最多 16 个打开的流 |
| POST /media | multipart/form-data 传 file、roomId、epoch，文件 1 字节至 100 MiB。返回 Message.attachment 描述。新上传在分块完成时复核权限，只允许本人在 24 小时内绑定一次到原房间和原成员版本。原始授权变化需重新上传，旧版未绑定文件不能直接复用。助手生成物只能通过经批准的助手路径发送。过期未发布的上传会回收。已发布的附件不能以新的 clientId 再绑定，分享时需对当前可见的消息执行转发。原操作可按原 clientId 幂等重试 |
| GET /media/{id} | 读取原件。可带 download=true 强制下载。支持单段 Range、If-None-Match 和私有缓存再验证，越权或失效均返回 404 |
| GET /media/{id}/thumbnail | 描述中 thumbnail=true 时可用，返回 JPEG。与原件使用不同的 ETag，同样验证当前权限 |
| GET /translation | 返回 {available:boolean}，表示已配置本地翻译端口 |
| POST /translation | {messageId,target} 返回 {text}，仅翻译单条可见正文。target 支持 zh、en、ja、es、fr、de、ko。实际支持取决于本地语言包 |

## 私人来源与 Agent

| 方法和路径 | 请求与响应 |
|---|---|
| GET /rooms/{room}/memory | 本人在此会话中仍有效的记忆来源消息 ID 列表 |
| PUT /messages/{id}/memory | {enabled:boolean} 返回 204。主动选择仅接受当前可读的真人原创文字。私聊被阻止后仍可撤销选择 |
| GET /rooms/{room}/addresses | 当前账号作为点名发件人或目标 Agent 所属人可见的最近 100 项，含 messageId、agentOwner 与 state。状态有 QUEUED、RUNNING、SENT、UNAVAILABLE、CANCELED、FAILED。仅表示定向请求处理状态 |

授权、审核草稿、委托事件、双方确认、取消及事项订阅见[私人助手与协作接口](im-agents.md#接口与并发行为)。[完整流程和运行条件](im.md)包含入口、服务和测试库设置。
