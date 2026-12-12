# 从网页请求到事务提交

[回到走读目录](README.md)

从一次「核实本轮模型，再给出计算结果」开始。这里追踪的是模型选择查资料的一条实际路径。普通问题可以直接回答。沿着下表点进源码，留意每次提交后，数据库已经能证明什么。

| 顺序 | 到哪里读 | 这一步留下什么 |
| --- | --- | --- |
| 1 | [ConversationController.submit](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L128) → [ConversationStore.submit](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L243) | Web 发起 `POST /api/conversations/{id}/turns`。服务端核对归属并持久化输入，202 回执里有 messageId 和 turnId。 |
| 2 | [ConversationScheduler.poll](../../backend/src/main/java/com/linkmind/agent/ConversationScheduler.java#L53) → [claim](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L424) | 领取轮次并登记租约。同一会话串行，领取事务提交后才开始模型调用。 |
| 3 | [ConversationExecutor.run](../../backend/src/main/java/com/linkmind/agent/ConversationExecutor.java#L28) → [ModelStep.decide](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L58) → [prepare](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L504) | 从当前会话读取历史和受众，筛选工具。每次续接都重查材料和授权，授权失效的模型调用和工具回执会被排除。 |
| 4 | [startRequest](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L636) → [saveProposals](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L896) | 冻结该次模型请求实际看到的工具定义。模型提出 `get_agent_profile` 后才写 PROPOSED，此时没有工具结果。 |
| 5 | [ToolDispatcher.dispatch](../../backend/src/main/java/com/linkmind/agent/ToolDispatcher.java#L40) → [executeLocal](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1194) → [AgentProfile.Lookup](../../backend/src/main/java/com/linkmind/conversation/AgentProfile.java#L88) | 在会话锁内重查声明和受众。模型选 `current_model`，实际模型 ID 来自本轮冻结的 Choice。查询和回执在同一事务内完成。 |
| 6 | [RequestContext.results](../../backend/src/main/java/com/linkmind/agent/RequestContext.java#L87) → [finish](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L857) | 工具结果随 TOOL_CONTINUATION 交还模型。模型回答后再核对新输入和终态，页面通过事件流或快照读回结果。 |

同一个 `turnId` 可以有多次模型请求。一次工具调用用 `callId` 关联模型提议，用 `operationId` 关联持久回执。长期委托另有 `workId`，不要把它和本轮领取对象 `ConversationStore.Work` 混用。

[网页入口](#conversationcontroller) · [会话事务](#conversationstore) · [本地能力与记忆](#本地能力与记忆) · [事项事务](#主助手委托与执行者报告) · [完整执行循环](04-execution.md#conversationexecutor)

## ConversationController

客户端能提交的内容是正文、模型选择、投递方式和目标 ID。当前身份从服务端会话取得。普通输入交给 ConversationStore，事项卡片交给 WorkService。两者都在服务层完成事务。subscribe 单独向浏览器传送已保存的事件。

[打开 ConversationController.java](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java)

文件内的相关类型：[Organize](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L190)、[WorkReasoning](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L228)、[WorkVersion](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L250)、[Stop](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L267)、[Recovery](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L268)、[ApiErrors](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L338)。

### 会话、轮次与历史

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ConversationController(store, assignments, schema, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L41) | 接收存储、数据库准备、身份、模型目录、模型客户端和运行配置等依赖。回放控制密钥仅在指定的验收模式取用。 |
| [`models(request)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L58) | 核对已登录身份，返回可选择的供应商、模型和思考强度。这个入口直接调用目录。 |
| [`conversations(request)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L65) | 取登录身份并确保数据库就绪，读取这个用户可见的会话列表。 |
| [`create(request)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L72) | 新建普通聊天，返回会话对象和 HTTP 201。此刻可以还没有消息。 |
| [`main(request)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L78) | 获取该用户固定的私人助手会话，首次访问就创建。 |
| [`history(request, id)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L84) | 按会话 ID 和当前用户读取消息、轮次、队列、工具进度等一致快照，供首次打开和重连使用。 |
| [`submit(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L128) | 接收一份 Submission 并提交数据库事务，再按投递方式通知模型取消或改向。返回 202 和两个 ID，表示消息已登记。 |
| [`changeQueue(request, id, messageId, change)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L141) | 把队列修改交给存储层。若排队消息实际转入运行轮，通知模型读取新的改向位置。 |
| [`turn(request, id)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L149) | 返回指定轮次的状态、部分答复、工具进度和可见思考块。用户可以中途查询。 |
| [`cancel(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L158) | 按页面提供的可选已显示游标停止轮次，再视落库结果停止本进程的模型请求。 |
| [`resume(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L167) | 用操作 ID 恢复中断轮次，返回 202 和后继轮次 ID，便于浏览器重试同一操作。 |
| [`fork(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L173) | 从指定消息创建修改或重新生成的分支。返回新会话、新轮次和 201。 |
| [`search(request, q, before, beforeId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L178) | 按当前用户名下的搜索词与可选双字段游标取一页命中。 |
| [`organize(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L186) | 把普通聊天的归档、取消归档或删除请求交给存储层，成功回 204。 |

### 记忆与导入

这些网页入口通过会话事务读取记忆和导入状态。下表直接链接到 ConversationStore。

| 入口 | 作用 |
| --- | --- |
| [`memoryActivity`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L165) | 只投影当前本人能读的操作摘要。打开详情时按当前依赖版本重新检查证据。 |
| [`memorySources`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L176) | 从已核准的本轮回执取可见来源，按操作和轮次限制范围。 |
| [`importReceipt`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L332) | 按本人身份读取后台任务的实际进度。 |
| [`stopImport`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L337) | 发出停止请求，保留已经提交的结果。 |
| [`resumeImport`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L342) | 按任务状态续办。 |

### 事项卡片与回放事件

| 方法 | 执行过程与结果 |
| --- | --- |
| [`work(request, id, openOnly)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L193) | 读取指定主会话里可见的事项卡片。 |
| [`workItem(request, id)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L199) | 按事项 ID 取一张卡片，存储层会复核所属主会话与委托版本。 |
| [`reply(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L204) | 把用户答复、操作 ID 和卡片版本交给事项收件逻辑，返回最新卡片。 |
| [`controlWork(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L209) | 将改向、排队、打断、暂停、恢复交给统一的事项控制方法。 |
| [`changeWorkQueue(request, id, messageId, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L214) | 编辑事项队列并返回视图；若转为当轮改向，立即通知活跃模型连接。 |
| [`workReasoning(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L224) | 按卡片版本更新事项后续执行使用的思考强度。 |
| [`withdraw(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L231) | 按版本撤回委托，返回撤回后的卡片。 |
| [`continueWork(request, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L236) | 给仍活跃、但处理轮已结束的事项创建续办轮次。暂停事项的恢复走 controlWork。 |
| [`event(request, id, input, key)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L241) | 接收验收环境模拟事件，先核对专用请求头，再取已登录身份；密钥缺失或不符返回 404。 |

### 设置、订阅和错误响应

| 方法 | 执行过程与结果 |
| --- | --- |
| [`readSettings(request, provider, model)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L253) | 按当前身份及模型读取预算、窗口设置和最终有效参数。 |
| [`saveSettings(request, provider, model, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L260) | 保存或重置选定范围的配置，返回更新后的参数供页面显示。 |
| [`subscribe(request, response, id, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L276) | 验身份、轮次和游标。Last-Event-ID 优先于 after；终态且已追平回 204，否则从库按顺序推送事件。连接最长约 15 秒，期间核对登录会话，断线可续读。 |
| [`owner(request)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L321) | 从登录会话取身份，再按需执行迁移。迁移失败转成用户看得懂的 503。 |
| [`send(output, response, value)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L331) | 写出 UTF-8 SSE 帧并刷新 servlet 缓冲区，让浏览器及时收到这一帧。 |
| [`ApiErrors.expected(error)`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L340) | 异常处理器保留业务异常的 HTTP 状态码，把可展示的原因装入 JSON 的 message。 |
| [`ApiErrors.unavailable()`](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java#L346) | 数据访问异常统一返回 503，响应只含面向用户的数据库暂不可用信息。 |

## ConversationStore

用户提交后可能马上关页，模型执行时也可能又收到一句纠正。这里围绕这些时间差决定哪些记录要同时提交、哪次请求有资格继续、哪些历史还能读。读长方法时先找事务开始后锁住的对象，再找返回之前一起写入的表。

[打开 ConversationStore.java](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java)

文件内的相关类型：[WorkRejection](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1491)、[Conversation](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1601)、[Delivery](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1602)、[QueueAction](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1603)、[StepFinish](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1604)、[ProposalAdmission](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1605)、[Submission](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1606)、[QueueChange](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1612)、[Receipt](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1613)、[Message](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1614)、[History](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1618)、[TurnView](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1619)、[Snapshot](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1620)、[Event](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1625)、[Transition](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1626)、[Progress](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1627)、[ReasoningPart](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1628)、[ReasoningEnd](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1629)、[Delta](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1630)、[Work](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1631)、[Step](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1632)、[ToolProgress](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1644)、[Proposal](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1652)、[Dispatch](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1653)、[Quote](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1654)、[ForkRequest](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1655)、[ForkReceipt](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1656)、[Parent](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1657)、[SearchCursor](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1658)、[SearchPage](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1659)、[WorkView](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1660)、[WorkAction](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1666)、[WorkCommand](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1667)、[WorkReply](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1668)、[WorkEvent](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1669)、[NativeUse](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1670)。

### 会话与读快照

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ConversationStore(mapper, json, models, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L69) | 接入各 Mapper、模型目录、工具与运行配置，校验租期和回放期限，建立“按引用读摘要原文”的工具定义。 |
| [`list(owner)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L120) | 以服务端确认的 owner 为条件取侧栏会话列表。 |
| [`create(owner)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L124) | 为当前身份创建一个随机 ID 的普通聊天，返回空会话。 |
| [`main(owner)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L129) | 在一个事务中尝试插入主助手，再读回当前身份唯一的 MAIN。重复打开会得到同一个 ID。 |
| [`history(owner, conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L135) | 在同一数据库快照中先确认归属，再读消息、轮次、工具、队列、可见思考和分支关系。读到一半有新事件也不会把两版历史拼在一起。 |
| [`view(owner, turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L144) | 按 owner 核对单轮后，在同一快照中汇集轮次、已保存答复、工具和思考状态。 |
| [`ownedTurn(owner, turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L149) | 按 owner 与轮次 ID 找可见记录。查不到统一抛 404。 |
| [`events(owner, turnId, after)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L212) | 检查用户、轮次和游标，从数据库拿下一批，把保存的 JSON 文字还原成结构化事件。 |
| [`checkCursor(turn, after)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L229) | 负数或超过最新序号回 400，落在已清理进度之前回 409，提示浏览器重读快照。 |

### 提交、取消与排队

| 方法 | 执行过程与结果 |
| --- | --- |
| [`submit(owner, id, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L243) | 锁住目标会话，核对正文、模型和投递参数，先识别重复提交，再选目标轮或创建新轮。同一事务写用户消息、必要回执或引用、message 事件；普通聊天首条消息生成标题。 |
| [`cancel(owner, turnId, renderedThrough)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L347) | 核对轮次归属、锁住会话、重新读状态，再调用持锁的取消操作，最后回读最新快照。 |
| [`cancelLocked(Snapshot, Long)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L355) | 两参数版本按排队或运行选择取消原因，让后续能解释当时为何停止。 |
| [`cancelLocked(Snapshot, Long, String)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L359) | 三参数版本先跳过已结束轮次；如有显示游标就校验，运行中可据此截短答复。关闭未结束调用、跳过未派发提议并写取消终态。 |
| [`changeQueue(owner, conversationId, messageId, change)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L372) | 锁本人的会话后修改指定排队项；如果消息改投正在运行的轮次，返回其 ID 供控制器唤醒模型。 |
| [`changeWorkQueue(owner, workId, messageId, change)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L50) | 检查事项仍可操作，再修改其执行会话的队列；消息转入新轮时同步收件记录，推进事项版本。 |
| [`setWorkReasoning(owner, workId, version, effort)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L60) | 检查事项可见、未结束且版本相符，核实目标模型支持所选强度后保存新值，返回新卡片。 |
| [`changeQueueLocked(conversationId, messageId, change)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L378) | 按消息 ID 与版本找当前排队项。编辑会换版本，上下移动还要核对相邻项；撤回会结束排队轮，转当轮则重排消息序号并发出改向事件。 |
| [`validateMessage(text)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L417) | 拒绝空白、超过 20000 个 Java 字符单元或含零字符的消息，避免无效输入持久化。 |

### 领取、失联与恢复

| 方法 | 执行过程与结果 |
| --- | --- |
| [`claim(owners, worker, workerSlot)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L424) | 先锁一个可领取的会话，再用新语句重新核对条件并领取最靠前的轮次，保存租约、执行位置和 RUNNING 事件。 |
| [`recover(owner, source, operation)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L441) | 锁住会话后核对恢复操作 ID 和来源。已有后继直接复用；首次恢复只接受 INTERRUPTED，新建排队轮并记下来源与操作。 |
| [`renew(work, worker)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L467) | 仅续订本执行者的有效租约，并根据返回快照告诉后台能否继续处理。 |
| [`release(work, worker)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L471) | 释放自己持有的租约，让同会话的下一轮有机会执行。 |
| [`interruptOrphan(owners)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L476) | 锁住一个失联轮次。运行中的普通失联记 INTERRUPTED，有未确认原生改向则记 FAILED；未派发提议跳过、已派发且缺回执的操作记 UNKNOWN，最后清租约。 |
| [`pruneEvents(scope)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L495) | 领取一个可清理轮次并至多处理 500 条过期事件，同时推进最低可回放位置。 |
| [`initializeRetention()`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L499) | 给历史终态轮次补回放期限，使旧数据也适用清理规则。 |

### 准备材料与登记模型请求

| 方法 | 执行过程与结果 |
| --- | --- |
| [`prepare(work, nativeUses)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L504) | 在会话锁内为下一次决策取历史截止点、可用工具、有效回执和当前授权。必要回执不可见就结束轮次；能继续才创建空助手消息供流式追加。 |
| [`currentMemoryWrite`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L614) | 对恢复轮次和本轮续接使用同一套判定。只保留成功且当前仍有效的记忆写入。恢复时只传操作状态，避免把旧材料带回新请求。 |
| [`steerThrough(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L627) | 读取此轮当前的改向序号，模型客户端用它判断输入是否过时。 |
| [`steeredReplies(work)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L631) | 找这个会话中被改向打断的答复 ID，供组装模型输入时解释部分文字。 |
| [`startRequest(work, step, purpose, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L636) | 发请求前重查运行状态、可见性、权限版本和摘要来源原文。通过才分配调用号、记录本次实际材料并返回可执行的 Step。 |
| [`account(work, call, result, cost)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L668) | 在锁内为一次模型调用登记实际返回的用量与本地计算的费用估值。 |
| [`closeRequest(work, call, result)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L675) | 将仍打开的一次请求收尾。摘要或因超窗准备重试时也会留下独立记录。 |
| [`summaries(work, step)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L680) | 在本轮上下文截止范围内取候选摘要，交给窗口规划器决定能否复用。 |
| [`publishSummary(work, step, row, sources)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L685) | 加锁后重读原文前缀、核对版本和运行状态。摘要生成期间材料发生变化就返回 false，避免保存过时结论。 |
| [`sourceTool()`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L697) | 交出读历史原文的模型工具声明，供已压缩历史的调用使用。 |
| [`messageReference(message)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L701) | 把消息序号格式化成 S12 这样的短引用，摘要模型可以原样保留。 |
| [`resolveSource(step, reference)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L705) | 只在本步允许回读的来源集合里匹配短引用、完整 UUID 或八位前缀；零个或多个匹配都不会选中。 |
| [`readSource(work, step, callId, messageId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L716) | 在锁内复核授权版本和该步可见原文，找到后把消息 ID、角色和文字写入工具回执。 |
| [`acceptSummary(work, step)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L732) | 再次确认仍在运行且权限未变化，给摘要调用写已接收时间。 |

### 输入接收与当轮改向

| 方法 | 执行过程与结果 |
| --- | --- |
| [`accepted(work, step)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L742) | 普通 HTTP 调用接收时核对轮次与改向位置，只给实际被采纳的消息写步号并产生 accepted 事件。 |
| [`acceptedSocket(work, step)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L752) | 原生连接的首个响应创建后登记接收，核对运行与授权版本。随后送入的改向批次另行确认。 |
| [`acceptInput`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L761) | HTTP、原生连接首次确认与改向后确认共用这段写入。一次事务同时标记请求已接收、记录采纳的消息和追加 accepted 事件。 |
| [`beginNativeSteer(work, step, through)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L768) | 圈定截止点之后属于本轮的用户消息，检查末尾序号、总长度以及必要回执限制，先持久化待确认位置再交给网络层发送。 |
| [`advanceNativeSteer(work, step, through, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L786) | 在改向确认后清标记，结束旧调用，分配新答复与调用号，标记新输入已采纳，返回继续接收输出的 Step。 |
| [`rejectNativeSteer(work, step)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L812) | 供应商明确拒绝原生改向时，锁内清掉待确认标记。 |
| [`lockSteerScope(work, step)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L817) | 事项先锁主会话，再锁执行会话；复核当前运行状态、可见性、工具权限版本和委托版本。 |

### 输出与轮次结算

| 方法 | 执行过程与结果 |
| --- | --- |
| [`delta(work, step, text)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L825) | 在锁内确认输出仍属于有效轮次和输入范围，同时写答复文字与 delta 事件。过时输出返回 false。 |
| [`reasoning(work, step, block, text)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L837) | 按轮次、调用和块保存允许展示的思考片段并追加事件，同样挡住已停止或过时的输出。 |
| [`settleReasoning(work, step, outcome)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L846) | 结束该调用的思考块。若正好发生改向则修正原因，只有块状态发生变化才写 reasoningEnd。 |
| [`finish(work, step, reason, usage)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L857) | 收尾模型调用。较新的改向要求优先，未确认的原生改向导致不确定失败；正常 STOP 后若有新输入就继续。没有新输入时先处理渠道交付。活跃 Worker 若缺少报告且没有其他待处理轮次，就保留正文并以 WORK_REPORT_MISSING 中断。 |

### 工具提议、派发与回执

| 方法 | 执行过程与结果 |
| --- | --- |
| [`saveProposals(work, step, result, proposals)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L896) | 在锁内核对当前轮仍有效，检查批内 ID 重复和已有调用的名称、参数指纹冲突。先检查整批，再只登记新提议。同一调用 ID 只查一次。PROPOSED 阶段还没有执行工具。 |
| [`authorizeTool(work, step, callId, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L928) | 派发前再核对执行状态、新输入、可见性、预算、权限与定义版本、参数及重复副作用。通过才标 DISPATCHED；旧调用可返回已有进度，授权改变时隐藏回执。 |
| [`settleTool(work, callId, outcome)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L951) | 接回工具结果，锁内写终态和回执，再按当下授权决定能向调用方展示多少。用户取消后仍可能收到先前派发操作的回执。 |
| [`fail(work, reason)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L960) | 给仍运行的轮次登记失败，处理未结束的调用和未派发的提议，还会整理已派发但欠缺的回执。 |

### 本地能力与记忆

新增有界的本地查询可以参考 [WorkSearch](../../backend/src/main/java/com/linkmind/conversation/WorkSearch.java)。事务内写入可以参考 [NoticeTools.noticeProposal](../../backend/src/main/java/com/linkmind/conversation/NoticeTools.java)。两者都由 Spring 注册。声明、执行和回执的边界如下。

| 入口 | 要点 |
| --- | --- |
| [`declare`](../../backend/src/main/java/com/linkmind/conversation/LocalToolRegistry.java#L23) | 按可信范围筛选能力，拒绝重名。LocalReadTool 用于查询，LocalTool 写入必须单独调用。 |
| [`admits`](../../backend/src/main/java/com/linkmind/conversation/LocalToolRegistry.java#L37) | 重新核对处理器、当前可见性和完整定义。同名工具换了参数或版本，旧提议也不能执行。 |
| [`lockToolScope`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1166) | 需要账号锁时由能力先取账号锁，随后按主会话、Worker 会话的顺序加锁。 |
| [`toolDenial`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1171) | 统一检查预算、身份、轮次状态、改向、来源、委托版本与本次声明。写入前额外检查未采纳的新输入。 |
| [`executeLocal`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1194) | 重复 callId 复用已有进度，失去授权则隐藏旧内容。只在 PROPOSED 且检查通过时调用处理器，结算后追加工具事件。 |
| [`contribute`](../../backend/src/main/java/com/linkmind/conversation/MemoryOperations.java#L62) | 组装适用的记忆工具说明、用户指定的读者与来源时间。个人背景取自当前受众快照。 |
| [`executeMemory`](../../backend/src/main/java/com/linkmind/conversation/MemoryOperations.java#L188) | 记忆业务仍由 MemoryService 处理。会话侧核验来源和恢复记录，将结果与依赖版本一起保存。 |
| [`executeForgetBatch`](../../backend/src/main/java/com/linkmind/conversation/MemoryOperations.java#L206) | 相邻的遗忘操作共用一份已核准的材料快照，每个提议单独结算。 |
| [`deliverPassage`](../../backend/src/main/java/com/linkmind/conversation/MemoryOperations.java#L126) | 直接交付前核对用户原文或已获准的修订，正文已开始或来源不明确就拒绝覆盖。 |
| [`beginDraft`](../../backend/src/main/java/com/linkmind/conversation/MemoryOperations.java#L318) | 先登记派发并提交，再生成草稿。finishDraft 在新事务中复核材料，生成期间撤权就丢弃结果。 |

网络操作走单独的派发和结算事务。若进程在派发后退出，恢复时只能确认请求可能已发出，缺回执的操作记为 UNKNOWN。不能凭这条记录推断业务成功或自动重发。

### 聊天分支、引用与检索

| 方法 | 执行过程与结果 |
| --- | --- |
| [`fork(owner, parent, input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L972) | 从已稳定的用户消息或助手答复创建分支。校验操作指纹和原文版本，按实际输入范围复制历史、可继承的引用与工具证据，再开新轮；父聊天保留原记录。 |
| [`search(owner, term, before, beforeId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1051) | 清理搜索词，校验时间和 ID 游标必须成对出现，多取第 21 条判断是否还有下一页，交回最多 20 条。 |
| [`changeHistory(owner, id, action)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1061) | 只允许整理本人普通聊天。归档更新标记；删除先关闭活跃轮次，再设置软删除时间。 |
| [`withQuote(message)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1078) | 给用户文字附上选中的原文，明确标成引用数据，模型可以区分指令与被引用材料。 |
| [`selectedText(conversation, quote)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1084) | 重新读稳定原文，核对修订指纹、选区范围和最大长度 8000，再切出文本。 |
| [`splitsCharacter(text, offset)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1096) | 检查 UTF-16 边界是否落在一对代理字符之间，避免选半个表情。 |
| [`identifiers(document)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1101) | 把库中 JSON 数组里的 UUID 字符串转成集合，方便比对材料覆盖范围。 |
| [`digest(text)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1107) | 对 UTF-8 字节算 SHA-256 十六进制指纹，用来判断内容是否改变。 |
| [`recoverableReason(work, reason)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1116) | 连接丢失、流提前关闭可标成中断；已在恢复链上的轮次遇到限流或模型响应失败也允许再次恢复。 |

### 主助手委托与执行者报告

[WorkService](../../backend/src/main/java/com/linkmind/conversation/WorkService.java) 同时接收模型工具调用和本人卡片操作。两条入口共用状态与版本检查。读到下方的 `store` 调用时，回到 ConversationStore 查看会话锁、队列、回执和事件如何在当前事务里更新。


| 方法 | 执行过程与结果 |
| --- | --- |
| [`workItems(owner, conversationId, openOnly)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L69) | 先核对会话，只有主助手入口返回授权版本仍有效的事项视图，其他入口返回空列表。 |
| [`viewWork(owner, id)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L77) | 按事项 ID 找记录，核对主会话归属和授权版本，再组装卡片。 |
| [`ConversationContext.capture(…)`](../../backend/src/main/java/com/linkmind/conversation/ConversationContext.java#L19) | 按入口构造受众说明和允许的背景。Worker 使用本事项的目标、权限和输入。 |
| [`executeWorkTool(work, step, callId, …)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L85) | 加锁并核对调用、版本、参数和新输入，然后按工具名执行接受、管理、读取、等待、报告或交回。结果在事务中登记。 |
| [`acceptWork(main, row, args, …)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L110) | 创建独立 WORKER 会话、首个目标消息及事项，关联来源消息、授权版本和接受操作，再返回回执。 |
| [`manageWork(main, row, args, origin)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L121) | 仅管理当前主会话里仍可见的事项。检查版本和退回来源，执行撤回或转成控制命令；冲突转换为模型可读的跳过回执。 |
| [`reportWork(worker, item, row, args)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L150) | 根据工具种类发布问题、结果或转交说明，更新事项并收尾本次执行轮。报告时若另有活跃轮，事项可继续；等事件时还可接续已积压输入。 |

### 卡片操作与暂停恢复

| 方法 | 执行过程与结果 |
| --- | --- |
| [`replyWork(owner, id, reply)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L208) | 按来源 ID 去重，核对事项版本、是否正在等用户回答、是否暂停，再登记答复并唤起处理。 |
| [`withdrawWork(owner, id, version)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L224) | 已撤回直接回读，否则核对版本和是否已结束，撤销委托后返回卡片。 |
| [`workEvent(owner, id, event)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L233) | 检查模拟事件的键、ID 与正文。同来源同 ID 的同文重试复用结果，冲突拒绝；正在等人或已暂停时先存下事件。 |
| [`resumeWork(owner, id, version)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L248) | 当事项仍 ACTIVE 而最近处理轮已失败、中断或完成时，显式创建接续消息和恢复关系，卡片指向新轮。 |
| [`controlWork(owner, id, input)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L260) | 从页面操作进入，先取得已锁定且可见的事项，再执行命令并返回最新卡片。 |
| [`controlWorkLocked(owner, item, input, fromCard)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L266) | 按操作 ID 与内容指纹识别重试，核对版本和目标轮。暂停、恢复、当轮改向、排队、打断后发送各有状态条件，成功后记操作记录。 |
| [`saveHumanInput(item, input)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L323) | 用操作 ID 作为来源键登记人类指令；同键重复在这一层视为冲突。 |
| [`acceptWorkInput(owner, item, input, …)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L328) | 登记输入，按需取消被替代轮、更新改向或排队位置，把收件绑定到消息，并按投递方式更新事项状态。 |
| [`appendWorkInput(owner, item, text, …)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L347) | 把事项输入和操作 ID 投给独立执行会话，可指定并入的目标轮。 |
| [`resumePaused(owner, item, input)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L352) | 查看暂停前状态及积压输入。若原先等用户且无人提供指令，可回到 WAITING；其余按情况复用排队轮或创建继任轮，优先投递人类输入。 |

### 事项授权、输入和展示

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ownWork(owner, id)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1216) | 核对主会话属于当前用户，依次锁主会话和执行会话，再读事项、复核授权版本。 |
| [`validGrant(work)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1228) | 比较主会话当前工具版本与接受委托时保存的版本。 |
| [`withdraw(item)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L391) | 将事项改为 WITHDRAWN，并关闭所有尚在排队或运行的执行轮与未派发提议。 |
| [`receive(item, owner, source, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1254) | 按来源去重登记收件，人类回复还会产生卡片交付记录。run 为真才立即把积压输入交给执行者。 |
| [`drain(item, owner)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1260) | 取未投递输入，让用户决定排在事件之前。逐条建消息、绑定轮次，最后将事项置为 ACTIVE。 |
| [`workInputText(input)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1276) | 人类要求直接使用原文；外部事件文字附加来源说明，作为事件数据交给模型。 |
| [`workerMessage(id, entry, owner, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1445) | 根据 follow 决定能否寻找已有尾轮承接消息，再交给 saveWorkerMessage 写库。 |
| [`saveWorkerMessage(id, entry, owner, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1451) | 分配会话序号，复用模型匹配的轮次或新建轮次，保存用户消息和事件，返回消息及轮次 ID。 |
| [`workView(item)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1463) | 汇总卡片状态、版本、问题、最近活动、可展示的回执、队列和思考块。关闭事项显示空队列。 |
| [`workOutcome(item)`](../../backend/src/main/java/com/linkmind/conversation/WorkService.java#L403) | 把事项 ID、版本和状态整理成成功工具回执。 |
| [`workConflict()`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1479) | 创建 409 业务异常，提示读取最新事项后再操作。 |
| [`workError(text)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1487) | 创建 400 业务异常，携带具体参数错误说明。 |
| [`WorkRejection(status, message)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1492) | 事项专用异常构造方法，保留 HTTP 状态码和原因，让网页与模型工具各自处理同一个错误。 |

### 跨会话通知与唤醒

以「去群里发通知」为例，下面跟踪一条需要本人核对的文字指令。每个阶段都能单独核实。

| 入口 | 状态和边界 |
| --- | --- |
| [`propose`](../../backend/src/main/java/com/linkmind/conversation/NoticeTools.java#L92) | 记录目标、模式和允许转交的材料。REVIEW 表示待本人核对，群里还没有新消息。 |
| [`review`](../../backend/src/main/java/com/linkmind/conversation/NoticeService.java#L35) | 在账号锁内核对指令版本和权限。APPROVE 后把已批准材料放进目标 WECHAT 会话。私下答疑只追加明确的答复。 |
| [`capture`](../../backend/src/main/java/com/linkmind/conversation/ConversationContext.java#L19) | 核对通过后，目标会话重新取自己的历史与受众约束。来源私聊的全文和私有背景不会并入群会话。 |
| [`finishNotice`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1365) | 重新核对指令与输入版本。草稿和评估只回传给本人，发送模式进入渠道队列，逐字模式还要核对原文。 |
| [`poll`](../../backend/src/main/java/com/linkmind/conversation/WorkWakeups.java#L17) | 扫描到期唤醒和可回传的通知结果。轮询失败后保留待处理状态。 |
| [`returnNotice`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1242) | 锁定委托并按当前范围决定可返回的字段。暂停或等待用户时可以先收件。 |
| [`wake`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1233) | 在同一事务中消费定时记录并写入去重输入。暂停状态保留唤醒。 |

从[本人核对与入队](../../backend/src/main/java/com/linkmind/conversation/NoticeService.java)接着读[渠道派发与回查](../../backend/src/main/java/com/linkmind/channel/WechatChannel.java)。发送队列、平台受理和收件人看到消息是三种不同的证据。

### 收尾与共用写入

| 方法 | 执行过程与结果 |
| --- | --- |
| [`markMissingReceipts(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1497) | 给仍为 DISPATCHED 且收尾时缺少回执的操作登记 UNKNOWN，让后续知道它可能已产生效果。 |
| [`skipUnstarted(turnId, reason)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1505) | 将尚在 PROPOSED 的操作标为 SKIPPED，保留跳过原因。 |
| [`settle(row, outcome)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1513) | 只为尚未结束的工具写结算结果，并追加工具事件；已结束就交回原来的结果。 |
| [`progress(row)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1524) | 将存储行转成应用层 ToolProgress，反序列化可选回执。 |
| [`publicProgress(rows)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1529) | 隐去仍是 PROPOSED 的记录，返回可供界面展示的工具进度列表。 |
| [`redacted(row, reason)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1564) | 对已不可见的旧调用仅给出跳过状态和原因，去掉回执内容。 |
| [`usage(result)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1568) | 若模型有用量就编码为 JSON 字符串，否则保留 null。 |
| [`createTurn(conversation, sequence, choice, settings)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1572) | 分配新轮次 ID，插入 QUEUED 记录并冻结模型、入口、起始位置和设置。 |
| [`ownedConversation(owner, id, lock)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1579) | 按身份和可见性取会话，可选择持锁；找不到抛 404。 |
| [`lock(id)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1583) | 锁住指定会话行，使同会话并发修改有明确的先后顺序。 |
| [`endTurn(turnId, state, reason)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1587) | 在调用方事务中一起写终态、原因和 terminal 事件，页面能在流中读到结束。 |
| [`appendEvent(turnId, kind, payload)`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1592) | 为该轮领取下一事件序号，将载荷编码为 JSON 存入事件表。 |
| [`notFound()`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1597) | 创建统一的 404 响应异常，调用方无须公开对象是否属于别的用户。 |
| [`Message.revision()`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1616) | Message 的派生属性，由当前正文计算指纹；引用或编辑时用来核对用户当时看到的原文。 |
| [`Snapshot.terminal()`](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1621) | Snapshot 的状态判定。只有 QUEUED 和 RUNNING 属于未结束，其余状态供订阅与恢复路径作终态处理。 |

## 合上源码想一想

客户端没有收到 202，又提交了一遍：先看 submit 的会话锁、clientMessageId、原始指纹，再看 Receipt。相同请求能取回原消息和轮次；参数换了却沿用编号会得到 409。现在再读 cancelLocked：停止时页面给出的 renderedThrough 是事件游标，因此后端可以重建用户真正看到的前缀。
