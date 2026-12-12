## overview 版本范围与产品决策

**2026-12-12 · 第一份版本档案**。基线 `c876f94` 到 `2655362`，15 次提交，229 个文件，新增 23,045 行、删除 7,323 行（含文档和测试）。此后并行开发的 Gmail 连接与版本中心分别列在专章，未计入该区间。用 `git diff --stat c876f94 2655362` 复查，历史源码用 `git show 2655362:<仓库相对路径>`，Java 路径从 `backend/src/main/java/com/linkmind/` 起算。

### 为什么让同一个 Agent 跨应用办事

前一版已提出同一个个人 Agent 跟随用户进入不同环境。这次把愿景落实到具体问题。假设我在 Web 交代「群里定好时间后，查日历。有冲突先问我，别替我答应」。群聊是信息来源，日历是查询目标，活动页是请示入口，三者服务于一件委托。若把事项绑定到一个聊天机器人，跨应用时目标、期限和授权就容易散失。当前这仍是验收场景，不能据此声称日历真机联动已经通过。

- **D04** 保留真实普通微信群验收。微信是首个对话渠道。
- **D07** 本人私聊默认使用精简背景，详细主题与经历按需查。知道、使用、提及分别判断。
- **D08** 工作区参考 FreeHand，记忆提示参考 Mem0 的胶囊与浮层。视觉目标与验收状态分开。
- **D09** 一个事项可以使用多个来源，一个来源也能供多个事项关注。接入、关注、披露和操作分别授权。
- **D10** 预置目录、自定义标准连接器、根据授予的资料学习陌生系统。人在授权后应能继续原任务。

个人事务跟进是验证入口。多方代理协商、服务筛选与商业模式仍属假设。决策原文见 `docs/product-decisions.md`。

### 首版补充范围

本次合并复查还覆盖版本中心、Gmail 的一次性审批、微信主体核验与私下转交、模型默认推理力度。它们在上述 Git 截止点之后进入本地工作区。三段版本号以 published.json 为准。仓库里的产品决策修订号、构建产物版本和数据库迁移号另行维护。

### 追溯索引

| 提交 | 主要内容 |
|---|---|
| 98b1174 · 21e182a | 固定资料分主题、私人记忆分页 |
| 830c0f4 · 27e3ae6 | 迁移、个人背景与本机推理 |
| f957478 · 35482b6 | 执行、事项、微信委托、Web 活动与设置 |
| 5731dc6 · 8c8dd8f | 回放和验收文档 |
| ea0ad56 · 040686f | 向量检索、复核预算、拆分执行循环 |
| c564096 · 5585449 | 应用连接、渠道交付、后端包边界 |
| 7364733 · 4bd67bd · 2655362 | 连接与历史界面、验证脚本、架构和走读 |

## architecture 架构前后与数据所有权

### 040686f 之前

`ConversationExecutor` 同时承担定时领取、恢复、流式计时、模型决策和循环推进。调度资源与单轮状态在同一类内，判断一次失败该由队列处理还是由当前模型步骤处理需要跨多个方法。下面两张图只画职责变化。

```mermaid
flowchart LR
  Q[数据库队列] --> X[执行器]
  X --> P[轮询与维护]
  X --> M[单步模型决策]
  X --> L[工具循环]
  X --> E[流事件合并]
```

### 2655362 的职责

```mermaid
flowchart TD
  S[ConversationScheduler] --> Q[TurnQueue]
  S --> X[执行器]
  X --> M[ModelStep]
  M --> C[StepContext]
  M --> P[ModelClient]
  X --> D[ToolDispatcher]
  D --> T[ToolExecution]
  D --> A[业务处理器]
  X --> F[TurnCompletion]
  F --> H[ChannelTurns]
```

仍然只启动一个 Java 进程。`conversation.session` 保存会话、分支和消息，`conversation.turn` 管理轮次与回执，`agent` 负责预算和推进。`memory` 按读者解释证据，`model` 适配请求协议。`channel` 认定从哪里来、回复到哪，`connector` 负责账号、工具与外部操作，`conversation.work` 对委托和唤醒负责。

收益是渠道与业务工具可以从注册点扩展。代价是阅读一次请求需要跨类追踪，且共享进程仍共用数据库和执行容量。网络请求期间不持有长事务，发出前后通过输入版本、授权和回执衔接。这里的代价是源码分析，非历史逐字决策记录。

## runtime 调度器与 Agent Loop 的拆分

### 从领取到释放

入口 `agent/ConversationScheduler.java#poll` 每 150 ms 检查一次。没有可用账号、迁移没完成或拿不到信号量时不启动新轮。`queue.claim(owners, worker, slots.availablePermits() > 0)` 保留最后一个执行槽给前台。领取后以 turnId 登记运行态，交给 workers。在 finally 中释放模型、队列与槽位，避免某个异常把整个调度器占住。

```diff
- ConversationExecutor.poll / maintainWorkers / maintainEvents
- ConversationExecutor.run(Work work)
- ConversationExecutor.decideWithFreshSources / decision
+ ConversationScheduler.poll / maintainWorkers / maintainEvents
+ ConversationExecutor.run(Turn turn, Executor workers)
+ ModelStep.decide / decision
```

这是方法归属对照。以下为 `2655362` 中 `agent/ConversationExecutor.java#run` 的连续源码节选。

```java
for (int decision = 1; decision <= turn.settings().maxSteps(); decision++) {
    var attempt = steps.decide(turn, exchanges, uses, purpose, decision, budget);
    if (attempt == null) return;
    Step step = attempt.call();
    decision = step.decision();
    Result result = attempt.result();
    UUID replyId = step.assistant().id();
    purpose = "FOLLOW_UP";
    String finishReason = result.reason();
    boolean tools = "TOOL_CALLS".equals(finishReason);
```

`turn` 持有本轮的模型和设置快照。`maxSteps` 限制决策次数，`ExecutionBudget` 还检查时间和停止条件。`steps.decide` 返回实际入账的 step，所以循环计数要对齐 step.decision()。`exchanges` 用助手消息 ID 保存供应商原生续接输入，`uses` 记录权限版本和所依赖的操作 ID。二者只活在当前 run 中。

`ModelStep.decide` 先调用 `StepContext.prepare`，缺失时退出，遇到 CONTEXT_CHANGED 至多刷新一次。`RequestContext.assemble` 组装资料，`ContextWindow.plan` 选择可见消息和来源。到最后一个决策步骤时过滤掉还需要继续推理的工具。超过限制仍未完成会得到 TURN_STEP_LIMIT。

### 异常与交付

工具提议入账若返回 STEERED，就带新输入再次决定。STOP 表示此处应退出。普通结束交给 `TurnCompletion.finish`，若还有追问则继续，否则完成。流中断可能进入 INTERRUPTED；意外运行异常由调度器尝试记录 EXECUTION_ERROR。不可把结果不明的外部操作当作从未执行而盲目重试。

## tools 工具注册、回执与完整调用示例

`agent/tool/ToolRegistry.snapshot` 按本轮 Scope 收集 Provider。重名立即失败；COMPATIBLE_TEXT 不注册函数调用。`TurnCompletion.saveProposals` 在会话锁下校验调用 ID 和参数指纹。`ToolDispatcher.dispatch` 依照已声明的绑定执行，未声明会得到 TOOL_NOT_DECLARED。独占调用不能与其他操作打包。并行读取的结果仍按提议顺序排列。

### 示例：问「你最近更新了什么？」

下列内容是精简的协议示例，字段值用于解释，非真实云端抓包。客户端向 `POST /api/conversations/{id}/turns` 提交，provider/model 取自用户选择，clientMessageId 用于幂等重试。

```json
{"clientMessageId":"fd2847a2-1779-4e87-9ea8-c8f234a59b5c","provider":"DeepSeek","model":"deepseek-flash","text":"你最近更新了什么？"}
```

`SessionService.submit` 核验身份和会话，`deliver` 写消息和轮次，返回 messageId 与 turnId。模型请求中的工具来自服务器，调用意图由模型产生。以下按 Chat 协议节选。

```json
{"messages":[{"role":"user","content":"你最近更新了什么？"}],"tools":[{"type":"function","function":{"name":"get_release_notes","parameters":{"type":"object","properties":{"version":{"type":"string"},"search":{"type":"string"},"offset":{"type":"integer"}},"required":["version","search","offset"],"additionalProperties":false}}}]}
```

```json
{"id":"call_1","type":"function","function":{"name":"get_release_notes","arguments":"{\"version\":\"current\",\"search\":\"\",\"offset\":0}"}}
```

`ToolExecution.executeLocal` 在锁内重新计算 Scope，检查当前工具、输入和权限。`ReleaseTools.Lookup` 查询发布目录。`TurnJournal.settle` 完成操作并追加 tool 事件。`RequestContext.results` 封装证据，`ModelClient.continuation` 让协议适配层把工具内容配回 call_1。次轮请求节选如下。

```json
{"role":"tool","tool_call_id":"call_1","content":"{\"status\":\"SUCCEEDED\",\"receipt\":{\"current\":\"1.1.0\",\"release\":{\"title\":\"把交代过的事接着办\"}}}"}
```

用户看到模型整理的说明。工具成功只表明取到了版本记录。要判断是否能操作 Gmail，仍须查询当前连接与权限。前端可从 SSE 获取工具进展、文本增量和 terminal 事件；断线按事件序号恢复。技术档案的原始回执例外，仅在本轮原生续接中使用。

## memory 资料、个人背景与向量检索

`98b1174` 将自我介绍和维护者的研究资料放进 `agent-profile.md`。`AgentProfile.definition` 根据可见范围枚举主题；`read` 再次检查。current_model 从本轮 Choice 获得。固定资料、用户长期记忆、版本档案有各自的数据来源。

`21e182a` 加入私人记忆清单。本人可以按页核查现有信息，不必猜检索词。`27e3ae6` 引入本机推理和主题排序。`ConversationContext.capture` 仅在 personal 且没有 Worker 时读取 `memory.background`，将仍适用的精简背景带入请求。详细经历按需要再查。`InputGuard.recordReplyDependencies` 记录消息、操作与背景引用，撤回资料后可以复核依赖。

### 从主题字段到独立向量表

`ea0ad56` 对应 V56。旧向量从 memory_topic_member 迁到 memory_embedding，主键为 item_id 与 revision，向量维度 384。主题归属变化无需重建同一修订的向量。`memory_nearest` 先限制 owner_id、未忘记、PUBLISHED 和有效时间交集，再按余弦距离升序取至多 48 条候选。实际 SQL 末段如下。

```sql
WHERE e.owner_id=principal AND NOT i.forgotten AND r.state='PUBLISHED'
  AND a.starts<until_time AND (a.ends IS NULL OR a.ends>since_time)
ORDER BY e.e5_small_v1 OPERATOR(public.<=>) q LIMIT 48;
```

命中候选之后还需要校验原始证据、主体和读者。排查时先检查 `memory/LocalInference.java`、`MemoryRanking.java` 与 `MemoryMapper.java`，再定位 SQL。pgvector 让数据与修订继续共用 PostgreSQL，代价是数据库部署现在必须安装扩展。本机语义模型开关和数据库扩展是两个条件。

V57 的 memory_topic_review 要本人选择启用。daily_limit 约束为 1 到 20，剩余预算与 next_batch 共同控制运行；`memory_schedule_reviews` 使用 SKIP LOCKED 领取计划并生成 topic_only 整理作业。历史数据不会因安装迁移自动送给模型。

## work 持续委托、定时唤醒和请示

`f957478` 引入事项调度和限定范围的微信指令。`040686f` 将事项逻辑从集中式 ConversationStore 分出，`5585449` 进一步划分 session、turn、work 等包。

```mermaid
sequenceDiagram
    participant U as 本人
    participant M as 主助手
    participant W as Worker
    participant N as 活动与请示
    U->>M: 关注群里的交付日期
    M->>W: 目标与获准来源
    W->>N: 发现改期，等待决定
    N->>U: 展示请示
    U->>M: 只问原因，不承诺日期
    M->>W: 补充指令
    W->>N: 记录执行结果
```

读 `conversation/work/WorkService.java` 看事项创建和状态推进，读 `WorkWakeups.poll` 看闹钟、请示和授权检查，读 `WorkInbox` 看输入如何入队。Worker 有独立会话，沿用相同的执行循环，不直接继承 MAIN 全部聊天。`InputGuard.validGrant` 对照主会话权限版本，`StepContext.prepare` 发现任务失效会取消执行。

`conversation/notice/NoticeService` 维护持久指令和尝试记录。DRAFT 与 ASSESS 是私下结果，EXACT 要与批准文本一致，SEND 可在授权范围内组织措辞。`ChannelTurns.finishNotice` 交付前再次核对输入和长度。请示过期、来源撤销、委托暂停均需要重新检查。内部指令与参与者的真实来信不是同一个授权来源。
## channel 微信、Channel 与本轮披露

`c564096` 将微信协议和通用交付分开。`channel/wechat/WechatMessage.java#eligible` 从平台对象读取 senderId、threadId、direction 与 mentions，排除自己、撤回和身份不匹配的消息。群聊只认 state=known 且 self=true 的真实提及。观察委托可能让未点名消息进入观察路径，但 addressed=false。

```java
if (!"known".equals(field(mentions, "state")) || !mentions.path("self").isBoolean()
        || !mentions.path("self").asBoolean()) {
    if (!observe) return null;
    addressed=false;
}
```

`ChannelInbox.receive` 在同一连接锁内复核账号、版本与游标。本人通过好友私聊挑战码完成配对，发送者必须与挑战目标相同。配对私聊进入 MAIN，群聊保留 EXTERNAL 及原群目标。消息去重依据连接、会话、外部消息 ID。`ChannelTurns.queueChannelReply` 复核接收状态，决定是否可以进入发送队列。服务受理与真实接收分开记录。

### 版本中心新增的群聊边界

设创建者 A 在群 G 点名助手，B 之后发起另一次提问。G 的 conversation.owner_id 在两轮都指向同一个安装账号，单凭它不能区分 A、B。因此 `ReleaseMapper.creatorMention` 以本轮 turn_id 关联 channel_event，并要求同一连接的配对 subject_id 等于事件 sender_id、目标群等于当前会话、真实 owner_addressed、reply_allowed 且尚未决定。`ReleaseAccess` 还要求拥有该安装的账号是配置的创建者。

A 可以要求「把这次 Runtime 变化讲给大家」，也可明确要求回答 B 先前的问题。被引用的文字不自行授权。下一轮 B 只能看到已发在群里的回答。模型工具列表重新构建，不能继承 A 的原始回执。解除配对、停用连接或版本变化会阻止继续使用旧授权。

## identity 并行任务：本人身份、群内委托与私下回送

V62 将连接内的本人主体 subject_id 和本人私聊地址 thread_id 分开。既有微信绑定仅在有原始好友私聊证据时回填。模型收到的昵称、引用、手写 @ 不能证明身份。WechatChannel.verifiedMessage 还会核查联系人和群成员，ChannelInbox.receive 只为已验证本人且确实点名的消息保存 owner_addressed。历史观察不因重新配对获得新权限。

```mermaid
flowchart TD
  G[已核验本人群内点名] --> T{本次要求的受众}
  T -->|要求讲解版本技术档案| R[按本次问题读取章节并在原群回答]
  T -->|涉及私人事务| P{该群允许私人转交}
  P -->|允许| M[只将原始请求转入 MAIN]
  P -->|未开启| N[留在群权限范围内]
  M --> D[仅回送已配对本人私聊]
```

`channel_owner_request` 关联事件、连接、本人和群级 owner_requests 开关。`channel_owner_entry` 即使撤权也保留私人来源，防止旧请求被判成 Web。`decide_reply` 选择 PRIVATE 时原群不获得私答，`private_turn_id` 与 `private_reply_id` 指向独立私聊轮次与回复。微信发送前复查来源、配对和可用性。群内转交后的对外操作要交给主人审核。解绑清除按群转交许可。旧客户端更新历史和观察设置时可能省略 ownerRequests。ChannelMapper.Access 使用可空 Boolean，SQL 用 coalesce 保留已有许可，明确提交 false 才关闭。

**受众例外有明确范围。** 本人直接在群内要求讲解工程档案时，允许本轮使用版本工具并在原群回答。该行为不需要开启私人任务转交，也不开放私人记忆、私聊历史、应用账号或额外操作。若明确要求私下答复，优先使用按群授权的私人转交，无法转交时不在群里展开。

并行改动还在 `ModelCatalog` 增加配置槽 default-effort。设置值非空时对照当前模型支持的 reasoningEfforts 校验，非法配置在启动期报错。验证时分别检查默认值与逐轮选择。

## connector 应用发现、连接与续办

`c564096` 的 Connector 是应用能力适配层。提供工具的应用不必成为聊天渠道。目录中一个候选，经过账号授权和工具选择，才会成为当前任务可用的连接。

1. `connector/catalog/AppCatalog.java` 加载内置应用与扩展目录。联网搜索返回候选，不能据此断言已验证厂商或登录状态。
2. `connector/execution/ConnectorCapabilities.java` 在 2655362 只向 Web 本人与 Worker 提供相应能力。并行身份改动将条件从 webOwner() 改为 personal()，已配对的本人私聊和获准转入 MAIN 的本人请求也可使用。普通群会话仍然拿不到应用工具。使用 connector_search / connector_describe 查工具与参数。
3. 缺少连接时，connector_request 记录请求，Web 负责让本人选择账号、完成 OAuth 和选择工具。模型不接收原始令牌。
4. `conversation/connector/ConnectorRuntime.java` 在运行时校验操作，`ConnectorActions` 管理确认与外部执行，`ConnectorTransport` 处理 MCP 或 OpenAPI。`ConnectorInbox` 将回执送回原事项或会话。
5. `connector_operation` 记录 revision、状态与是否续办。`connector_stale_read` 帮助旧读结果失效。未知结果先核实，不能看到网络超时就重复写入。

工具调用和授权分开，连接变动会影响已准备的请求。定时关注依赖本机轮询，不能承诺收到厂商推送。验收应逐一核对目标账号、参数、本人审批、实际请求和结果证据。

## gmail 并行任务：Gmail 与一次性确认

`2655362` 的内置目录为 17 项。随后并行改动在 `connectors/applications.json` 和前端图标中增加 Gmail，目录达到 18 项。这个数字只代表预置入口。Gmail 需要另行配置 OAuth 客户端、回调与作用域。

### 从发现到执行

- `ConnectorOAuthDiscovery` 为精确配置的提供方增加 OIDC 发现，核对 issuer 与 PKCE。Gmail 使用预配置的 Web OAuth 客户端。重新认证后须重新检查工具授权。
- `McpSession` 针对配置的无状态端点走单独协议路径，`ConnectorHttp` 支持 MCP 方法和名称请求头，其他服务继续协商会话。
- `McpApproval.parse` 只接受一个 elicitation/create 的 form 请求。它检查 approval_choice 是唯一必填字段、选项包含 ALLOW_ONCE，并限制问题、消息和 requestState 长度。无法识别的请求停止，不能代用户选择。
- `ConnectorActions` 和 `ConnectorMapper` 负责挂起操作、保存续办状态和重新检查。`Connectors.tsx` 展示预览、收件人与参数。用户可以仅允许本次，也可以取消。后台关注不拥有批准权。

```diff
- 目录只列原 17 个入口
+ 增加 Gmail，声明需要预配置 OAuth
- 工具执行只等待普通结果
+ 对受支持的单次确认保留待办，等本人决定后续办
```

对照 `ConnectorOAuthTest`、`ConnectorTransportTest` 和 `scripts/replay-connectors.py`、`scripts/replay-connectors.mjs`。本机受控服务可检查协议与确认界面；未据此认定真实 Google 账号已授权、邮件已送达。配置参考 `docs/demo/04-connector.md`。档案不保存实际凭证、授权码或审批状态令牌。

## web 工作区与前后端协议

`35482b6`、`7364733` 将任务、记忆、模型控制和外部连接带入同一个工作区。入口为 `frontend/src/main.tsx`。`navigate` 选择对话并清除活动视图参数；`openActivity` 用 URL 保存活动位置，浏览器前进后退能回到原视图。`Activity.tsx` 的 pending、watching、log 对应待我处理、正在关注和记录。`SettingsDialog.tsx` 负责设置分区，`Connectors.tsx`、`Channel.tsx`、`Wechat.tsx` 处理应用与会话配置。

`Chat.tsx` 以 turnId 合并轮次与工具状态，提交使用 clientMessageId 防止重试时重复创建。`usePolling` 通过 AbortController 取消旧请求，用 changes 排除过期响应。显示错误、重连、未知状态和成功状态要分开。

模型层的 `model/chat/ChatProtocol` 与 `model/responses/ResponsesProtocol` 适配各自的消息、原生工具结果与流事件。Responses 声明 strict=true，工具参数需完整列出 required 和 additionalProperties=false。上层 `ModelClient` 保留统一 Definition、Input、Result；不同模型切换仍使用同一套本地历史和记忆权限。

## database 数据模型与迁移

```mermaid
erDiagram
    CONVERSATION ||--o{ CONVERSATION_TURN : contains
    CONVERSATION_TURN ||--o{ CONVERSATION_TOOL_CALL : proposes
    CONVERSATION_TURN o|--o| CHANNEL_EVENT : handles
    CHANNEL_CONNECTION ||--o{ CHANNEL_EVENT : receives
    CHANNEL_CONNECTION ||--o| CHANNEL_OWNER_LINK : pairs
    MEMORY_REVISION ||--o| MEMORY_EMBEDDING : represents
    APP_CONNECTION ||--o{ CONNECTOR_OPERATION : references
```

图中是逻辑关联。以下按 Flyway 实际顺序阅读 `backend/src/main/resources/db/migration`。

| 版本 | 变化及排查点 |
|---|---|
| V50 | 记忆清单查询回执，核对读取时的修订 |
| V51 | delegated_work_wechat_source 与活动索引，按 owner、work 和时间找待办 |
| V52 | memory_topic_member、conversation_background 记录主题与本轮背景 |
| V53 | 主题回填，历史数据仍需验证适用性 |
| V54 | conversation_notice、notice_attempt、work_alarm 持久化指令、尝试与闹钟 |
| V55 | 主题稳定标识、memory_topic_move 与成员索引 |
| V56 | 迁移到 memory_embedding，删除原数组字段，创建 memory_nearest |
| V57 | memory_topic_review 记录每个账号的复核计划与剩余预算 |
| V58 | 通用 channel_connection、channel_resource、channel_event，视图筛选当前连接，多事项可共享来源 |
| V59 | 渠道内容与回复所需的权限和存储 |
| V60.1 | connector_oauth 的授权过程与过期索引 |
| V60.2 | app_connection、connector_operation、connector_read，区分连接、操作与读取证据 |
| V61 | 版本阅读状态和最初的 addressed 标记，默认 false，不能单独证明本人身份 |
| V62 | 渠道主体、本人点名、按群转交许可和私人回复路由 |

前 12 个迁移属于 15 次提交，V61 为版本中心新增，V62 是并行的微信身份任务。先备份并确认 pgvector 可用，再执行迁移。V56 删除了旧字段，V58 改名并调整了连接键，仅回退应用 JAR 不能还原旧模式。恢复需要匹配的备份或经过演练的前向修复。数据库迁移号独立于产品版本。

## releases 版本中心自身的实现

`release/ReleaseCatalog` 只加载 published.json 列出的资源。版本号按三个整数比较，不能用字符串排序。首项同时是当前运行包版本；归档时间与 Git 提交时间分开。未列入清单的草稿不通过 API 或模型工具暴露。

`ReleaseController` 先验证登录。`GET /api/releases` 返回标题、用户状态和可见范围，产品正文和工程章节分别取用。权限检查在服务端进行。阅读与关闭分别写入 read_at、dismissed_at，按 owner_id 和 version 幂等合并，避免旧标签页把已读状态回退。

`ReleaseTools` 通过已有 LocalReadTool 提供 get_release_notes 和 get_engineering_notes。MAIN 和 CHAT 也可能收到连接器自动续办回执或 Worker 交还的事项。ReleaseMapper.hasOwnerInput 核对消息来源，排除这些内部输入；出站前微信还会复核点名者的核验状态。技术查询先取章节目录，再按 id 获取对应正文。历史搜索可使用 history 或 since:版本号，结果按十条分页。通过 `ToolExecution` 复核权限后，私有工具原文只进入当前模型的 continuation。操作记录和 SSE 保留状态而不写入技术正文。本轮续接只能继续读技术章节或直接回答，不再提供其他工具。本轮不入自动记忆整理。允许的最终回答会保存在该对话中，群内已经发布的内容无法靠取消权限收回。

```json
{"version":"1.1.0","section":"runtime","search":"","offset":0}
```

该示例返回单章。将 section 留空可列出目录，用 search 找文件或章节。读档案无法自动读取仓库里的其他文件。前端通过 Markdown 节点渲染，图与代码只在打开时加载，内部链接限定到已登记的功能入口。

## verification 验收证据、已知限制与后续核查

- 归档依据是提交范围、实际源码、迁移和项目内的验收记录。`5731dc6` 和 `4bd67bd` 提供回放入口，测试脚本存在本身不能证明某次执行通过。
- 微信重点核查真实点名、私聊配对、跨群隔离、撤销权限、发送结果未知与重复事件。合成服务可以验证执行链路。真实普通微信群验收仍需本人完成。
- 外部应用重点核查目录、OAuth、工具选择、审批与续办。不能从目录规模推断真实服务可用数量，真实 Gmail 账号与发信效果也未在此档案中确认。
- 记忆重点核查过时信息、撤回、跨模型接续和过度个性化。暂不据单次回放认定长期演化质量。
- 根据并行任务的《Channel》验收记录，DeepSeek Flash 和 GPT-6.1 Terra high 曾在合成渠道完成本人转交至私聊，也观察过忽略或请示。该项不等于真实模型已通过技术档案披露测试。
- 版本中心在共享库验证了 V61、V62 和合成身份。本次 Maven verify 共 109 项，61 项通过，48 项按环境跳过；前端生产构建通过，按需加载的图表分块仍有体积提示。受控模型回放覆盖公开查询、本人 Web、本人微信、原群真实点名标记、其他成员追问、纯文本假点名和解绑。Chromium 验证普通账号无技术入口、桌面章节和图、390 像素下的代码搜索、跳转与已读状态。原群发送端为模拟服务。
- 历史版本上下文仅来自已归档材料。首版之前没有可查询的正式版本，不要推断存在 1.0.0 发布记录。
