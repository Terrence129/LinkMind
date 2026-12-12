# LinkMind 后端源码走读

[文档首页](../README.md) · [后端架构](../backend-architecture.md) · [跨模块验收](../acceptance.md)

**从这里开始。** 先想象你在普通聊天里发出“帮我把这段话改短”。浏览器点了发送，数据库保存了消息，模型接收了输入，页面开始出现文字。这是四个不同的时刻。关掉浏览器、重复点击、模型断线，各自可能发生在两个时刻之间。这些时间差解释了后端为什么需要消息 ID、轮次、工具回执和可重放的事件。

先看[后端目录与职责](../backend-architecture.md#目录与配置)。追一条消息时，从 [session](../../backend/src/main/java/com/linkmind/conversation/session/) 进入 [turn](../../backend/src/main/java/com/linkmind/conversation/turn/)，再跟进 [agent](../../backend/src/main/java/com/linkmind/agent/) 的执行循环。需要确认材料来源时看 [conversation/context](../../backend/src/main/java/com/linkmind/conversation/context/)，要看最终交给模型的输入则读 [agent/context](../../backend/src/main/java/com/linkmind/agent/context/)。

| 想弄懂什么 | 去哪一章 |
| --- | --- |
| 程序如何启动，两个标签页为何能认出同一个人，SQL 连接从哪里来？ | [一 · 启动、登录与数据库连接](01-entry.md) |
| 点击发送后，后端保存了什么？取消、改向、恢复和委托各影响哪条记录？ | [二 · 从网页请求到事务提交](02-conversation.md) |
| “只能看自己的会话”“同一时刻只能运行一轮”具体由哪条 SQL 保证？ | [三 · Java 方法与 SQL 逐项对照](03-database.md) |
| 哪个线程调用模型，怎样压缩历史、执行工具、合并输出？ | [四 · 后台执行与工具调用](04-execution.md) |
| 模型实际收到什么？正文、函数参数、改向确认分别怎样读回来？ | [五 · 模型选择与流式协议](05-model.md) |
| 哪个配置真正生效？数据库为什么演变成现在这些表？ | [六 · 构建、配置与数据库迁移](06-resources.md) |

## 第一次读，先走通一次发送

以下报文与序号是根据代码构造的教学例子。假设已经登录、数据库可用，页面选中了当前后端允许的模型。可把四个名词记在手边：**会话**像一本持续写的对话本，**消息**是里面的一段发言，**轮次**是后端处理输入的一次工作，**模型调用**是这次工作中某一次真正请求供应商。回复一条用户消息有可能前后调用两三次模型。

### 1. 浏览器交出消息，Java 从登录会话取身份

浏览器向 `POST /api/conversations/{会话ID}/turns` 发送一份正文，例如：

```json
{
  "clientMessageId": "10000000-0000-4000-8000-000000000001",
  "text": "把这句话改短：我们计划于明天上午十点召开会议。",
  "provider": "OpenAI",
  "model": "gpt-6.2-sol",
  "delivery": "QUEUE"
}
```

这里选用显式排队来跟读最清楚的一条路径。浏览器提前生成 clientMessageId，网络故障时能凭同一编号重试。模型名来自页面选项，具体 URL 和密钥由后端提供。登录身份由 Cookie 对应的服务端登录会话给出。控制器先取 owner，然后把这份数据交给存储层。[登录检查](01-entry.md#accountaccess) · [HTTP 入口](02-conversation.md#conversationcontroller)

### 2. 数据库先承诺“收到了”，浏览器拿到两个 ID

`SessionService.submit` 锁定这段会话，查询这个 clientMessageId 是否出现过。第一次发送会分配消息序号，创建 QUEUED 轮次、冻结本轮配置，写用户消息及 message 事件。事务意味着这组写入一起成功或一起回滚。假设数据库已提交而浏览器没收到响应，原样重发得到原来的两个 ID；内容变了却沿用同一发送标识，会得到 409。

```json
{
  "messageId": "20000000-0000-4000-8000-000000000002",
  "turnId": "30000000-0000-4000-8000-000000000003"
}
```

HTTP 202 表示后端接受了提交。用 messageId 定位那段文字，用 turnId 查询处理状态或订阅输出。到这个时刻，数据库已经能回答“收到了什么”；模型可能还没有接到任务。[提交、取消与排队](02-conversation.md#提交取消与排队) · [写入和取号的 SQL](03-database.md#conversationmapper)

### 3. 后台领到工作，模型才第一次看见这句话

`ConversationScheduler.poll → TurnQueue.claim` 领取一轮，写执行者和租约。租约好比一份有到期时间的占用记录，进程退出后不会永远占着会话。事务提交后才开始后面的网络工作；模型慢慢生成时，页面可以继续提交请求。

`run → ModelStep.decide → prepare → decision → ContextWindow.plan → startRequest → ModelClient.generate` 是首次模型调用的主线。prepare 取有权读取的历史和本次允许用的工具；plan 决定要不要压缩较早的完整轮次；startRequest 留下实际发送材料的记录；generate 才发起网络调用。该次请求获得接收确认后，后端标出哪些用户消息已经被模型接收。[执行器](04-execution.md#conversationexecutor) · [上下文规划器](04-execution.md#contextwindow) · [模型客户端](05-model.md#modelclient)

### 4. 文字一段段到，浏览器关页也能接着读

供应商例如先返回“明早”，再返回“十点开会。”。协议解析器取出文字交给正文缓冲，第一段尽快写，后面的短段可以合并。`ModelRequests.delta` 在同一事务里更新助手消息并追加 delta 事件。更新消息是为了刷新时一次读回整段；另存事件是为了告诉正在看的页面“刚增加了哪几个字”。

浏览器订阅 `GET /api/turns/{轮次ID}/events` 时，读的是后端已经保存的事件。假设最后读到序号 7，重新连上可以从 7 之后继续；超过已清理范围会收到 409，需要重读快照。模型正常结束且没有后续输入时，finish 将轮次改为 COMPLETED 并保存 terminal 事件。已追平终态游标再订阅，接口返回 204。[增量缓冲](04-execution.md#streambuffer) · [订阅方法和错误处理](02-conversation.md#设置订阅和错误响应)

## 第二次读，给同一条路径加一道难题

**你发完话又改了主意。** QUEUE 给新输入排独立轮；STEER 面向指定的运行轮，普通流可停止旧调用、带新要求再次决策，受支持的原生连接还可在同一连接里改向；INTERRUPT_AND_SEND 同时处理旧轮已显示的前缀与新输入。端点接受了改向请求，和后继响应确认接管新输入，是两个时间点。若这时进程掉线，V11 留下的待确认字段会影响能否恢复。[投递与事务](02-conversation.md#会话事务) · [网络改向](05-model.md#modelclient) · [迁移 V11](../../backend/src/main/resources/db/migration/V11__native_steer_receipt.sql)

**模型决定先查房间。** 只在启用房间验收工具、身份与授权均符合条件的场景读这条分支。下面用 Responses 的字段名展示最小片段，省略外层事件与其他请求字段。工具定义的 description 和 parameters 来自后端；call_id 和参数字符串来自模型；操作 ID、权限检查与实际回执由后端掌握。

```json
{"type":"function_call","call_id":"call_demo_1","name":"lookup_rooms","arguments":"{\"hour\":10,\"capacity\":4}"}
```

模型提议“查十点、四个座位的房间”。只有完整提议才会进入 `parse → saveProposals → authorizeTool → RoomTools.invoke → settleTool`。查询结果必须含 rooms 数组，核对通过后才成为 SUCCEEDED。把这份结果交还模型时，代码保留原调用，并在它后面附带对应 call_id 的结果。例如模拟服务确实交回空房间列表时，可以得到：

```json
{"type":"function_call_output","call_id":"call_demo_1","output":"{\"status\":\"SUCCEEDED\",\"receipt\":{\"rooms\":[],\"query\":{\"hour\":10,\"capacity\":4}}}"}
```

外层 output 是字符串，里面才是 JSON 编码的业务内容。此时可以说“这次查询成功，返回列表为空”。如果用户改成下午三点，原结果只证明上午十点的情况。预订的情况更严格：发出写请求后丢失回执，服务端可能已产生效果，记录会进入 UNKNOWN，恢复时要检查已有操作。[工具执行](04-execution.md#roomtools) · [工具派发与回执](02-conversation.md#工具提议派发与回执) · [两种协议如何回传结果](05-model.md#modelclient)

**用户交代一件要持续跟进的事。** 主助手可以提议 accept_work，后端把接受操作与实际来源消息绑定，另建 WORKER 会话和事项。执行者缺决定时可以发布问题、进入 WAITING；用户在卡片回复后，输入先登记，再交给相应轮次。事项可能等待几天，而每一次模型调用都有自己的开始与结束。要解释卡片上的“已接收”和“已应用”，依次看 workView、WorkMapper.inputStatuses、markUserMessagesConsumed。[事项生命周期](02-conversation.md#主助手委托与执行者报告) · [卡片与收件 SQL](03-database.md#workmapper)

## 遇到下面这些词，可以换一句人话读

| 代码里的词 | 用这个项目里的例子理解 |
| --- | --- |
| 事务、锁 | “消息和对应事件要一起存好”需要事务。“同一段聊天有两个请求同时改队列，谁先改完”需要锁。一个管一组变更能否一起生效，一个管同时修改的次序。 |
| 幂等、指纹 | 网络超时后再按一次发送，应该取回第一次的结果。客户端编号用来找第一次，指纹用来核对两次究竟是不是同一份请求。 |
| 截止点、游标 | 模型输入截止到第几条消息，决定“这次回答看了什么”。浏览器收到第几个事件，决定“重连要从哪里继续”。两个数字各有自己的计数范围。 |
| 快照、版本 | 打开聊天时取一份彼此一致的消息和状态，是读快照。修改卡片时带上页面所见版本，是让后端判断“你编辑期间它有没有又变过”。 |
| 租约、回执 | 短时间内由某个执行者负责一轮，是执行租约。工具提供方回传足以核对操作内容与结果的信息，是工具回执。执行者仍在线，也可能拿不到外部操作的回执。 |
| SSE、WebSocket | SSE 让服务器通过一条 HTTP 响应陆续送来事件。WebSocket 上双方都能发送消息，项目里一条符合条件的模型连接可以在生成期间收到追加的改向。 |

## 自测

1. 浏览器超时后重发，在哪一层查 clientMessageId？如果最初的排队文字已经被编辑，靠什么认出原始提交？
2. 页面显示了半句话时关页，再打开怎样得到此前文字？用户主动点停止时，为什么还要传已显示的事件位置？
3. 历史摘要带有 S12，谁决定模型能不能回读？权限版本或原文已变化时会在哪几个方法被发现？
4. 事项暂停期间到了一个外部事件，又收到了人的新指令，恢复时谁先交给执行者？哪个字段能说明某条输入已实际进入模型请求？

找答案可分别从 `submit`、`subscribe / cancelLocked`、`cached / startRequest / readSource`、`resumePaused / markUserMessagesConsumed` 开始。阅读中若想查看已有回放入口，仓库首页列出了 Chromium、模型与工具、在途改向和中断恢复的运行方法。[项目 README](../../README.md)
