## overview 1.5.0 的范围与迁移顺序

### 从查到一份报告到发出一条消息

基线为 LinkMind 1.3.9（e019d6e）。本版沿用同一套对话循环。应用连接提供获准的工具，记忆说明账号与人物的关系，发起轮次决定要公开的正文，Channel 核对收件人并保存派发证据。Telegram 加入这套流程。每一步都可能独立失败，例如行情查到了，通知仍可能在等待本人审核。

```mermaid
flowchart TD
    A[本人请求或获准事项] --> B[发起轮次]
    B -->|按需检索| C[获准的工具与档案]
    C -->|可见证据| B
    B -->|完整正文| D{派发前核验}
    D -->|缺少授权| E[等待审核或停止]
    D -->|已获授权| F[渠道提交]
    F -->|接受| G[更新活动和目标历史]
    F -->|回执不明| H[保留原操作]
```

### 迁移与回退

按 Flyway 版本顺序应用，不修改旧脚本。

- V120 建立账号档案投影和身份回执有效性检查，检索排序与证据使用同一查询。V121 由渠道描述账号标识，旧回执里的账号结构不再一致时重新取证。
- V121.1 为尚处于 DISPATCHED 的工具调用建立按 turn_id 查询的部分索引。它不改变任何操作的执行状态。
- V122 增加 connector_credential。应用连接用所有者和凭据 ID 联合引用密文，同一凭据下不能重复连接同一服务。
- V123 建立 telegram_bot 与 telegram_message，记录授权边界、消费位置和可用消息。连接、线程和派发继续使用公共 Channel 数据。
- V124 为 memory_entity 增加可选的 conversation_id。在同一所有者下，一个来源群最多关联一份群档案。历史回填只处理有直接来源且能消除歧义的记录。

核对版本时可执行以下只读查询。升级前保留数据库备份和原加密配置。回退时先停止相关消费者，核对未决操作与外部回执。旧程序不理解共享凭据和新版正文契约，不能靠修改迁移历史或重放消息恢复。

```sql
SELECT version, description, success
FROM flyway_schema_history
WHERE version IN ('120', '121', '121.1', '122', '123', '124')
ORDER BY installed_rank;
```

### 验证范围

用临时 schema 验证版本迁移、连接、身份、派发与回执，模拟浏览器验证抖音草稿和移动端审核。真实账号观察、模型评测和受控回放分别记录在各章，不能用其中一项推断全链路送达。

## channel 为什么报告没有按原意发出

### 回执证明了哪一段

1.3.9 的 SEND 把发起方提供的材料交给目标会话再次成稿。目标模型可能顺着之前的聊天回答另一个问题。平台接受了那段回复，详情页又把原始委托放在前面，容易让人误以为整份报告已经发出。另一个独立问题出现在抖音网页，编辑器折叠空行后，草稿与预期值不一致，提交前的保护会停下。

### 主动发送与私人拟稿分开

NoticeTools 将 propose_message 升到版本 3。发起方需要当地语境时，先在授权范围内调用 read_channel。下面是合成的工具参数，目标 ID 仅用于说明。

```json
{
  "target": "00000000-0000-4000-8000-000000000001",
  "mode": "SEND",
  "material": "周六下午三点集合。\n\n请到西门。",
  "replyTo": null,
  "mentions": [],
  "review": true
}
```

NoticeService.review 核准 SEND 或 EXACT 后直接进入 READY。DRAFT 和 ASSESS 才进入目标队列，可私下请示或随新来信重新评估。目标会话的普通入站回复沿用原流程。NoticeMapper.current 拒绝把旧版 SEND 或旧的目标成稿轮次直接当作待发正文。

渠道只对 SEND 做显示转换。抖音网页使用 ChannelText.COMPACT_PLAIN_TEXT，微信核对原生引用与提及位置，Telegram 保留话题地址。EXACT 不改写，微信提及格式需要更换字符时会停发。NoticeMapper.Notice.text 的正文选择为

```java
return "SEND".equals(mode) ? format.render(material,2000) : material;
```

### 什么能进入下一轮

NoticeService.claim 在核对派发顺序、连接、来源和授权后领取指令。派发快照 dispatch_payload 保存渠道请求，活动详情优先展示其中的 text。仅在内容不同的时候，页面另行折叠原始委托。

NoticeService.receipt 在事务内先更新未决记录。首次确认接受时，NoticeMapper.recordOutbound 为目标会话追加一条助手消息并关联 reply_id，不生成用户输入或模型调用。迟到的确认沿用同一入口，重复确认不再追加。失败与 UNKNOWN 不写入已发送历史。平台支持回查时只查原操作，不能看到相同文字就认定是这次发送。

受控回放用带多段、数字、百分号和空行的报告核对浏览器草稿、活动记录与目标历史，同时检查目标模型调用为零。微信覆盖等待审核、撤权、私下问答、Worker 回传和回执丢失。对端是否收到或读过仍需独立证据。

## telegram 一台 Bot 如何接入多个话题

### 身份、地址与授权

TelegramSession.bind 使用 getMe 核对 Bot，已有 Webhook 时停止绑定。密文由后端保管，本机凭据入口只对指定的 LinkMind 账号开放。绑定后需显式开启收发，私聊配对还要在原会话验证本人。群内指令和自然接话单独授权。消息作者取自平台身份，转发署名或正文里的名字不能取得本人权限。

TelegramChannel.accept 区分平台 update_id 和本地连续游标。TelegramStore.acquire 领取轮询租约，progress 与入站处理在同一事务内推进。过期授权边界之前的更新不能借新权限唤醒助手。chat.id 和 message_thread_id 共同定位话题，编辑会使旧消息证据失效。仅能查到 Bot 实际接收并有权保留的记录。

### 发送和恢复

TelegramDelivery.send 核对平台响应。Bot API 无法按本地操作 ID 找回提交结果，重启后无法确认的提交保留 UNKNOWN，避免重复发信。手动接管与抖音复用 ChannelTextActions。媒体读取增加 Ogg 格式，仍受媒体授权和解码限制。

TelegramDatabaseTest 使用模拟 Bot、模型、真实 Spring Boot 和临时数据库，覆盖话题地址、重复更新、原文换行、重复接受和旧版委托。此前开发记录有真实 Bot 普通私聊入站及平台接受回执，未验证该轮使用本人配对。真实本人配对、群话题回复、跨渠道对端收件和真实附件仍需分别验收。

## connector 一份密钥如何服务六个数据目录

### 连接和授权的粒度

原来每个地址独立接入。现在 bundles.json 将同花顺的证券搜索、A 股、指数与板块、公募基金、期货和期权列在同一应用下。Connections.connectServices 对照预置服务 ID 与准确地址，逐项建立连接，同一账号的 Key 只保存一份密文。Credential.headers 只向核准的目标提供认证信息。自定义地址不能加入已有凭据组。

McpSession 分页发现工具。服务分别核对工具版本和权限，个别服务失败可单独重查。换 Key 时清除兄弟服务的旧授权，停止相关关注和待确认操作。单项断开不影响仍在使用的服务，最后一项断开时清理本地密文。既有单服务和 OAuth 连接保留各自流程。

### 怎样从大目录里选工具

ToolSearch.index 把操作名和说明拆成中英文词项。ToolSearch.rank 使用 BM25、名称精确匹配和字段权重排序。ConnectorDirectory 返回候选，由 ConnectorCapabilities 按需提供定义。账号不明确时保留选择空间。搜索相关度不授予权限，ConnectorActions.automatic 仍需核对风险和本人指令。明确只读且无破坏性标记的工具才可取得持续自动读取权。同一批次的重复自动读取按操作和参数去重。

传输成功之后还要核对业务响应。同花顺预置服务要求 code 为零且有非空值的 data 字段。以下合成响应通过该结构检查，但没有可用的行情记录。

```json
{"code":0,"data":[]}
```

### 验收边界

受控 MCP 服务验证六项连接、部分失败、清单变化、轮换和删除。此前本机核对过证券检索与行情快照回执，延迟和费用仍取决于服务。仓库内出版与金融混合盲测记录中，首批工具、账号及关键参数正确 48/54，整轮 53/60。额外读取和错误选项仍会发生。不能把模拟目录中的工具数当成实际授权数量。

## memory 没有聊天记录的人也能被找到

### 关联身份与长期记忆

此前查询依赖可检索的正文。现在 memory_linked_profiles 从有效账号关联取得已确认的身份，MemoryService.attachProfiles 将命中档案附到获准的私人查询。MemoryService.describePlatforms 读取适配器提供的标识类型，不为一次检索启动连接。称呼相同的不同账号分别保留。

「记忆」「档案」「身份」「设置」按需加载。连续阅读只整理当前页的可见资料。更正或解除关联后，memory_identity_receipt_current 比对实际返回的账号集合，旧回执不能代替新的身份核验。相关身份发生变化才使依赖它的查询失效。

### 改名与同名的群如何区分

旧的整理结果可能为同一个来源群反复创建档案。V124 的 memory_group_source 从可见的群消息及其证据取得会话标识。MemoryOrganizerMapper.sourceGroup 提供当前群及其名称，EntityMention.resolve 在识别到本群时复用来源身份。会话标识来自数据库，模型不能凭一个群名指定其他账号的会话。

历史回填只在旧引用能唯一指向该群时复用原标识。重名、明确拆分及资料撤回都需要单独检查。回归用两个同名群、同群改名和撤回一部分来源验证身份与剩余可见记录，不能只数档案总量。

### 写入与整理的边界

MemoryOperations 对保存和修订使用事务保存点。MemoryService.published 检查修订当前是否可用，未生效时回滚本次写入，返回 NOT_AVAILABLE。有效修订才排入整理。MemoryOrganizer.processNext 处理后续任务。身份关联本身无需额外生成一条模型笔记，也不授予跨群披露权。

排查时先检查账号所属连接和身份关联，再查可见修订及来源。用无聊天记录的已确认账号、重名账号和解除关联后的追问分别验证。私人查询能命中某人，不能推断群友可以读取同一份资料。

## runtime 等待、打断与工具回执

### 调度和流式输出

ConversationScheduler 在有空位和待处理轮次时领取任务。TurnQueue 通过数据库约束共享并发，同一轮结束时释放领取状态。StreamBuffer.Settings 复用定时器并检查合并间隔与字节上限。ModelClient 在取消或收到更新输入时唤醒等待中的执行，减少用户改口后仍等待旧请求的情况。

### 顺序与失败恢复

ToolDispatcher.dispatch 按提议顺序预留预算，只有允许并发的独立读取可以重叠。AgentTool.Group.ordered 保持回执顺序，数量不符时停止。InputGuard 在模型请求和工具执行前检查输入、材料和授权。ModelStep.summarize 与常规生成沿用相同的输入核验，摘要不能重新引入已被限制的工具。

旧材料失效时保留 MATERIAL_UNAVAILABLE 作为失败依据。派发后未取得回执时，先查原操作状态。不能把模型重试等同于重新执行外部操作。回归应分别覆盖取消、追加输入、撤权、重复请求、上下文压缩和重启后的未决操作。
