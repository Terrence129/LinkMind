# 把 Java 的读写要求翻译成 SQL

[回到走读目录](README.md)

本章按文件和声明顺序阅读。点击方法名打开实现；Mapper 的 SQL 另有直达链接。

[ConversationMapper](#conversationmapper) · [ChatHistoryMapper](#chathistorymapper) · [WorkMapper](#workmapper)

## ConversationMapper

MyBatis 按接口全名和方法名找对应 SQL。每行右侧的 SQL 链接可直接对照 WHERE、锁、排序和 RETURNING。这里不少写操作用了 select 标签，因为数据库会把更新后的行交回 Java。

[打开 ConversationMapper.java](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java)

相关类型包括 [SettingsRow](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L105)、[Orphan](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L106)、[SummaryRow](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L107)、[EventRow](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L202)、[ExistingMessage](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L203)、[QueueItem](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L205)、[ClaimedTurn](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L206)、[ToolAccess](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L207)、[ToolRow](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L208)。

### 会话、消息和思考块

| 方法 | 执行过程与结果 |
| --- | --- |
| [`listConversations(owner)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L18) | 按 owner 从可见会话视图取未归档记录，排除内部 WORKER，最近更新的排在前面。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L5) |
| [`insertChat(owner, id)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L20) | 插入 CHAT 行，默认标题“新对话”，用 RETURNING 一次取回新对象。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L11) |
| [`insertMainIfMissing(owner, id)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L22) | 尝试插入 MAIN。每人一个主助手的唯一索引处理并发创建，已有则跳过。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L16) |
| [`findMain(owner)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L24) | 按 owner 和 MAIN 取固定主会话，配合上一个方法实现重复进入。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L21) |
| [`findOwnedConversation(owner, id, lock)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L26) | 同时核对 ID、owner、入口和可见性。lock 为真时给会话行加排他锁，后续修改在同一事务中顺序发生。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L25) |
| [`listMessages(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L28) | 按会话内序号返回历史文字，排除从队列撤回的轮次。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L32) |
| [`listTurns(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L30) | 读取轮次状态、原因、事件游标及思考强度，按最初入队顺序排列，过滤已撤回的排队项。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L44) |
| [`listReplies(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L32) | 只按轮次取助手消息，包含执行到一半已持久化的文字。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L50) |
| [`findOwnedTurn(owner, turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L34) | 将轮次连到所属会话，核对 owner、入口和可见性后返回快照。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L55) |
| [`listReasoning(conversations, turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L36) | 每个会话最多取 120 条可见思考块，可限定到单轮。综合模型调用、块和轮次的结果，计算展示状态。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L67) |
| [`markNativeSteer(turnId, call, through)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L37) | 把待确认的改向序号写到本次模型调用，传 null 清除。程序重启后仍可查证。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L83) |
| [`hasPendingNativeSteer(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L38) | 检查轮次是否还有原生改向未确认，决定故障状态能否安全恢复。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L88) |
| [`needsSteerReceipt(turnId, after, through)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L39) | 在新输入的序号区间里找是否有必须随请求提供的工具回执，影响能否直接走原生改向。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L93) |
| [`appendReasoning(turnId, call, block, text)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L40) | 首次插入思考块，已有相同块就拼接文本并重新打开块的状态。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L98) |
| [`settleReasoning(turnId, call, outcome)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L41) | 给本次调用已有的块写入结束原因，返回实际发生变化的行数。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L105) |
| [`moveQueuedMessage(id, turnId, sequence)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L42) | 把排队消息移到目标轮次、赋予新序号，返回移动后的消息。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L110) |

### 事件、投递和目标轮次

| 方法 | 执行过程与结果 |
| --- | --- |
| [`listEvents(turnId, after)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L44) | 按单轮游标升序读下一批事件，严格取 after 之后，最多 100 条。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L115) |
| [`findSubmittedMessage(conversationId, clientId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L46) | 用会话和客户端消息 ID 查既有提交，带回原目标轮次、模型和指纹供去重。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L120) |
| [`findRunning(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L48) | 查询该会话正在执行的轮次，可能没有。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L126) |
| [`findScopedTurn(conversationId, turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L49) | 同时按轮次和会话 ID 获取快照，避免把其他会话的轮次带进当前操作。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L131) |
| [`prioritizeTurn(conversationId, turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L50) | 将指定排队轮次移到当前队首之前，运行中的轮次不受影响。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L136) |
| [`findPendingTail(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L52) | 寻找可承接后续输入的最新轮次，允许正在运行或尚未显式延后的排队轮次。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L143) |
| [`updateTitle(id, title)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L54) | 设置会话标题，用于首条普通消息和分支命名。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L151) |
| [`cancelUnfinishedCalls(turnId, reason)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L56) | 给尚未结束的模型调用填上结束时间和原因，已结束调用保留原有记录。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L155) |

### 领取、恢复和回放期限

| 方法 | 执行过程与结果 |
| --- | --- |
| [`tryLockAdmission()`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L58) | 尝试取得本事务的领取锁，避免多个调度器同时占用剩余名额。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L160) |
| [`lockNextQueuedConversation(owners, workerSlot)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L59) | 找一个当前身份范围内可领取的会话并锁定。跳过别人持锁的行，优先前台，排除被运行轮或有效租约占用的会话。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L164) |
| [`claimNextTurn(conversationId, worker, seconds)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L61) | 在已选会话内重新确认可运行条件，按队列顺序领取一轮，写入 RUNNING、执行者与租期，返回模型配置。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L188) |
| [`renewWorker(turnId, worker, seconds)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L63) | 只有原执行者且当前租约仍有效时才延长租期，返回更新后快照供调用方判断是否继续。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L699) |
| [`releaseWorker(turnId, worker)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L64) | 仅在 worker ID 匹配时释放占用，避免旧进程清掉别人的租约。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L712) |
| [`clearOrphan(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L65) | 清空已锁定失联轮次的 worker 和到期时间，使后续轮次能够被领取。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L717) |
| [`lockOrphan(owners)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L66) | 取一条无有效租约但仍运行、仍有执行者或仍有已派发工具的轮次，同时锁住会话和轮次。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L721) |
| [`truncateReplies(turnId, cursor)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L67) | 用不超过页面游标的 delta 事件逐条拼回已显示正文，覆盖后端提前收到的更多文本。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L734) |
| [`findRecovery(source)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L68) | 根据中断来源轮次找已创建的后继，防止重复恢复产生两份执行。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L769) |
| [`findRecoveryOperation(conversationId, operation)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L69) | 按会话和操作 ID 查此前要恢复的原轮次，供上层拒绝把同一编号用于另一轮。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L773) |
| [`setRecovery(turnId, source)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L70) | 给后继轮次写入 resumed_from，建立恢复链。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L778) |
| [`saveRecoveryOperation(conversationId, operation, source, successor)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L71) | 记录操作 ID、原轮次、后继轮次。相同会话操作键重复时跳过。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L782) |
| [`initializeRetention(seconds)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L72) | 每批最多给 500 个尚缺回放截止时间的旧终态轮次补值。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L788) |
| [`lockExpiredEvents(scope)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L73) | 找一条已过回放期、仍有可清事件且工具都已结算的终态轮次，可限定会话，锁住后清理。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L794) |
| [`pruneEvents(turnId, limit)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L74) | 按给定批量删除旧事件，同时推进已清理游标；读者可以识别缺口并重读快照。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L804) |

### 配置、模型台账与摘要

| 方法 | 执行过程与结果 |
| --- | --- |
| [`readSettings(owner, provider, model)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L75) | 同时读账号通用预算和指定供应商、模型的上下文配置。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L815) |
| [`writeSettings(owner, provider, model, settings)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L76) | 按 owner、provider、model 唯一键插入或更新 JSON 设置。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L820) |
| [`deleteSettings(owner, provider, model)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L77) | 删除指定范围的覆盖值，下次读取就会使用默认值。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L826) |
| [`recordCallInput(turnId, step, ids, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L78) | 给调用记录补充可见消息、摘要来源、摘要 ID 和输入大小估算，供之后重建证据。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L830) |
| [`recordUsage(turnId, step, usage)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L79) | 写入供应商返回的用量；本次传 null 时保留已有值。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L836) |
| [`finishOpenCall(turnId, step, reason, usage)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L80) | 给尚未关闭的调用记录结果与用量。重复收尾不会覆盖已写终态。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L840) |
| [`searchActivity(owner, conversationId, turnId, cutoff, version, query, offset, limit)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L93) | 在当前可见范围内检索请求和活动，按版本及来源限制结果。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L392) |
| [`recoveryCandidates(turn)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L96) | 按同会话、渠道和授权版本筛选最多五个尚未接续的中断轮次。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L744) |
| [`recoverySources(turn)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L98) | 返回当前轮次已接续的来源，按原始顺序排列。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L384) |
| [`recoverableReads(turn)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L100) | 查找有成功回执的渠道和应用读取，复用前仍需核对授权。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L759) |
| [`recordCost(turnId, step, cost)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L102) | 把代码按用量算出的费用估值写进调用记录。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L845) |
| [`listSummaries(conversationId, cutoff)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L103) | 在当前会话与截止位置内寻找最多 32 份候选摘要，优先覆盖较远且较新的记录。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L850) |
| [`insertSummary(row)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L104) | 保存摘要正文、源消息 ID 与指纹、覆盖范围、授权版本及生成它的模型调用。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L857) |

### 排队与模型输入

| 方法 | 执行过程与结果 |
| --- | --- |
| [`deferredExecutionSequence(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L110) | 返回显式延后轮的实际执行位置，其他情况返回零；编辑分支用它还原先后顺序。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L204) |
| [`setExecutionSequence(turnId, sequence)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L112) | 在领取时冻结该轮的执行位置，让调整过排队顺序的历史仍按实际执行组装。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L209) |
| [`listQueue(conversations)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L114) | 只返回明确延后且仍排队的用户输入，包含位置、版本、文字和模型设置。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L213) |
| [`setDeferred(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L116) | 标记本轮显式延后，后续默认跟进不会合并进这个排队轮。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L222) |
| [`updateQueuePosition(turnId, position)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L118) | 改排队位置并递增版本；旧页面拿旧版本再改会遇到冲突。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L226) |
| [`editQueuedMessage(messageId, text)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L120) | 在上层核对状态和版本后，按消息 ID 改排队文字。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L230) |
| [`recordDelivery(messageId, fingerprint)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L122) | 写原始提交指纹，后续即使编辑排队正文，也可以核对最初的重试。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L238) |
| [`markSteer(turnId, sequence)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L124) | 把最新当轮改向消息序号记在轮次上，旧模型请求可据此发现自己过时。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L242) |
| [`steerThrough(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L126) | 读轮次目前要求采纳到的改向序号。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L246) |
| [`listSteeredReplies(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L128) | 找因改向结束的调用对应的部分答复，组装下次输入时可以给它标明上下文。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L250) |
| [`lastMessageSequence(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L130) | 读取会话迄今分配的最新序号，为当次决策确定截止位置。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L256) |
| [`inputsCurrent(conversationId, turnId, cutoff, versions, prefix)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L132) | 对照模型使用的消息版本，核对当前材料或指定前缀仍然有效。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L514) |
| [`steerMessages(conversationId, turnId, cutoff, after)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L134) | 取本轮指定序号之后仍可见的用户补充。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L508) |
| [`listModelContext(conversationId, turnId, cutoff)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L136) | 从截止线之前构造模型可以读取的历史。递归排除使用过失效回执的答复以及依赖那些答复的后续内容，再按执行位置过滤排队、取消等情况。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L365) |
| [`nextCallSequence(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L138) | 原子增加轮次内的模型调用序号并返回，摘要、重试也各有记录。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L526) |
| [`insertModelCall(turnId, sequence, purpose, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L140) | 建本次请求台账，记用途、输入截止点、消息、答复位置、工具定义和回执来源。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L530) |
| [`markCallAccepted(turnId, step)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L143) | 保存模型请求已被接收的时间，给界面和分支重建提供证据。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L538) |
| [`markUserMessagesConsumed(turnId, step, ids)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L145) | 仅给本轮、本次实际提交且尚未标记的用户消息写入处理步号，返回匹配的 ID。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L542) |
| [`appendMessageText(id, text)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L150) | 把新文字拼在指定消息末尾，形成刷新后可读的完整正文。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L549) |
| [`finishCall(turnId, step, reason, usage)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L152) | 为指定模型调用写结束原因、用量和完成时间。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L553) |
| [`hasFollowUp(turnId, cutoff)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L154) | 查同一轮中有无晚于本次截止点的用户消息，决定是否需要模型再答一次。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L559) |
| [`hasUnseenInput(conversationId, turnId, step)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L156) | 检查活跃输入中是否有本次调用未看到的用户消息，执行有外部效果的工具前用它挡住过时提议。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L564) |
| [`hasQueuedTurn(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L158) | 查询有无尚未显式延后的排队轮次，影响给当前模型提供的写工具集合。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L575) |

### 授权与工具记录

| 方法 | 执行过程与结果 |
| --- | --- |
| [`toolAccess(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L160) | 读会话的工具开关与授权版本，声明和派发前都要对照。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L579) |
| [`findTool(turnId, callId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L162) | 按轮次与供应商 call ID 找工具操作，定位同一提议的状态与回执。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L589) |
| [`listTools(conversations)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L164) | 按会话中轮次、步骤和批内位置列出工具记录。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L593) |
| [`listTurnTools(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L166) | 仅列一轮中的工具操作，保留执行顺序。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L598) |
| [`hasPriorEffect(conversationId, row)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L168) | 按工具与参数指纹查可能重复的外部操作。对已派发、结果未知的记录以及恢复链或祖先分支的成功记录分别设限。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L602) |
| [`listInterruptedTurns(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L170) | 获取失败、取消或中断的轮次 ID，供执行器给历史片段加说明。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L616) |
| [`ownsToolResult(conversationId, operationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L172) | 验证指定工具操作确实属于这段会话，才允许用户把它列作必要材料。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L621) |
| [`requireToolResult(messageId, operationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L174) | 把必要回执的操作 ID 记到用户消息上。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L628) |
| [`listRequiredToolResults(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L176) | 沿本轮及其恢复来源向上查找，返回所有去重后的必要回执 ID。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L632) |
| [`insertTool(row)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L178) | 将模型提议建为 PROPOSED，保存调用 ID、批内次序、定义与权限版本、参数指纹。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L639) |
| [`dispatchTool(operationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L180) | 只把仍为 PROPOSED 的操作标为 DISPATCHED 并记时间，供网络调用前留痕。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L647) |
| [`settleTool(operationId, state, reason, receipt)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L182) | 给 PROPOSED 或 DISPATCHED 行写入结算状态、原因、回执和时间，已结束的操作保留原结果。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L652) |

### 基础写入与序号

| 方法 | 执行过程与结果 |
| --- | --- |
| [`insertTurn(id, conversationId, entry, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L184) | 新建 QUEUED 轮次，同时保存供应商、模型和不可变的本轮配置快照。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L658) |
| [`lockConversation(id)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L187) | 锁会话这一行，序列化同一会话内会互相影响的操作。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L664) |
| [`nextMessageSequence(conversationId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L189) | 增加会话序号并更新会话时间，返回新序号供消息或执行位置使用。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L668) |
| [`insertMessage(id, conversationId, turnId, …)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L191) | 写入一条用户或助手消息，立即取回数据库中的字段，方便构造回执与事件。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L673) |
| [`isRunning(turnId)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L194) | 轮次状态为 RUNNING 且租约尚未过期才返回真，防止失联执行者继续记录输出。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L679) |
| [`endTurn(turnId, state, reason, seconds)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L196) | 更新轮次终态、原因和事件可回放期限；上层在同一事务追加 terminal 事件。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L683) |
| [`nextEventSequence(turnId, seconds)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L198) | 原子领取下一条事件序号，必要时延长终态轮的回放期限。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L688) |
| [`insertEvent(turnId, sequence, kind, payload)`](../../backend/src/main/java/com/linkmind/conversation/ConversationMapper.java#L200) | 落库轮次、序号、事件种类和 JSON 正文。订阅者稍后按序号拉取。 [SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L695) |

## ChatHistoryMapper

保存一段聊天比存文字多一步：用户对哪一版原文选了哪些字，分支继承了什么证据，删除后哪些入口还能找到这条记录？这些查询把答案记录下来。SQL 就写在接口方法的注解上。

[打开 ChatHistoryMapper.java](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java)

相关类型包括 [Decision](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L158)、[Fork](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L159)、[Hit](../../backend/src/main/java/com/linkmind/conversation/session/Session.java#L58)、[Quoted](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L160)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`stableMessage(conversation, message)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L27) | 限定会话和消息 ID，只允许非空、轮次已结束且未从队列撤回的原文作为选区或分支锚点。 |
| [`decision(message)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L34) | 通过答复消息找最近一次已被模型接收的调用，取回它实际用过的输入截止点、消息、摘要来源和工具回执。 |
| [`forkByOperation(parent, operation)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L40) | 以父会话和客户端操作 ID 找旧分支，供重试时比较指纹。 |
| [`parent(child)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L46) | 从子会话查回分支源头和截取位置，页面才知道它是从哪里分出来的。 |
| [`saveFork(child, parent, source, …)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L52) | 保存父子关系、锚点、截止位置、操作 ID 和指纹。 |
| [`inheritGuards(child, parent)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L59) | 把父分支已有的祖先授权版本和父会话当前版本一起给子分支留档，之后可以识别来源权限变化。 |
| [`saveFact(child, operation)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L64) | 给分支登记一个可继承的工具操作 ID。唯一约束让同一条重复插入无害。 |
| [`inheritedFacts(child)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L73) | 读取继承回执前再对照来源会话的工具开关和版本，筛掉已失效的证据。 |
| [`inheritToolAccess(child, parent)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L80) | 从父会话复制工具开关和授权版本，给新分支确立初始边界。 |
| [`quote(message, quote, text)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L94) | 保存引用的原消息 ID、原文版本、选择的左右边界和当时的选区文字。 |
| [`quoted(id)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L109) | 查一条消息随附的引用，供模型输入或复制分支时使用。 |
| [`search(owner, query, before, …)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L144) | 在用户名下可见的普通聊天标题和正文里做大小写无关的字面匹配，每个会话取一个命中，按时间和 ID 翻页。 |
| [`archived(id)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L147) | 读归档标记，供会话历史视图显示。 |
| [`archive(id, archived)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L150) | 更新归档标记。传 false 可以把会话移回列表。 |
| [`delete(id)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L153) | 填写 deleted_at，后续经可见性视图读取时该聊天会被过滤。 |
| [`available(id)`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L156) | 查询 conversation_available 视图，确认会话没有被删除且来源版本仍符合分支约束。 |
| [`Quoted.reference()`](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java#L161) | 将存储行中的来源、版本、起止位置转换为应用层 Quote，用于比对引用是否相同。 |

## WorkMapper

一个事项有自己的目标、版本和执行会话，主会话用事项 ID 看进展。事项等待用户时仍可暂存事件，因此收件表要区分“消息到了”和“交给哪一轮处理了”。WORK 这个公共查询把事项与当前轮次拼成卡片的基础数据。

[打开 WorkMapper.java](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java)

相关类型包括 [Item](../../backend/src/main/java/com/linkmind/conversation/work/WorkAccess.java#L15)、[Activity](../../backend/src/main/java/com/linkmind/conversation/work/WorkView.java#L27)、[InputStatus](../../backend/src/main/java/com/linkmind/conversation/work/WorkView.java#L26)、[Inbox](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L324)、[Delivery](../../backend/src/main/java/com/linkmind/conversation/work/WorkView.java#L25)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`entry(id)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L42) | 读取会话入口类型，让执行器区分 MAIN、CHAT 和 WORKER 的职责。 |
| [`find(id)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L45) | 用事项 ID 取状态、版本、目标和最近轮次等组合结果；活跃处理轮优先用于页面展示。 |
| [`worker(id)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L48) | 从独立的执行会话 ID 反查它服务的事项。 |
| [`list(id)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L56) | 取一个主会话最近更新的至多 100 个事项，交由上层复核委托版本。 |
| [`createWorker(id, main, title)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L80) | 复制主会话的身份与工具授权字段，新建 WORKER 类型的会话并返回它。 |
| [`create(id, main, worker, …)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L87) | 把执行会话、接受委托的工具操作和原始用户消息绑到新事项，初始状态 ACTIVE。 |
| [`transition(id, state, question, …)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L95) | 更新状态、问题、事件键、最近轮次，清除暂停前状态，同时推进版本。 |
| [`pause(id, turn)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L101) | 保存暂停前状态和轮次，状态改为 PAUSED 并推进版本，以便恢复时知道先前在等什么。 |
| [`touch(id)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L104) | 仅推进版本和更新时间，让过期卡片上的操作被识别出来。 |
| [`command(id, operation)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L107) | 按事项和操作 ID 查询历史指纹。重试能据此区分同一意图与冲突。 |
| [`record(id, operation, fingerprint)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L110) | 记住这次操作对应的指纹，和事项变更共用上层事务。 |
| [`register(id, source, sourceId, …)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L116) | 按事项、来源、来源 ID 插入收件记录，返回受影响行数，重复到件不会重复插入。 |
| [`input(id, source, sourceId)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L122) | 按完整来源键查一条收件，用来核对重复输入的文本。 |
| [`pending(id)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L136) | 按到达次序读取还没有分配执行轮次的收件。 |
| [`delivered(id, source, sourceId, …)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L142) | 将输入绑定到实际目标轮次和消息，后续查询能看见投递进度。 |
| [`setReasoningEffort(id, effort)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L145) | 更新事项级思考强度并推进版本。 |
| [`retargetInput(id, message, turn, text)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L148) | 队列消息转入其他轮次时，同步修正收件记录的轮次与正文。 |
| [`publish(id, work, version, …)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L151) | 登记用户可见的问题、结果、转交或回复，保留对应的事项版本。 |
| [`deliveries(items)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L166) | 按版本顺序返回事项交付记录，供卡片展示。 |
| [`origin(turn, step)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L174) | 从本次模型调用实际列出的消息 ID 中找到最新用户消息，把工具操作绑定到具体输入。 |
| [`returnedBy(origin, work)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L182) | 判断这条主会话消息是否刚由同一事项退回，防止再次交给同一个事项形成循环。 |
| [`latestHuman(id, turn)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L189) | 查本事项本轮最近一条人类指令，供执行者把超出范围的问题交回主助手。 |
| [`liveTurns(id)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L195) | 找该会话还在排队或执行的轮次，撤回、暂停和报告结果时用来判断剩余工作。 |
| [`activity(items)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L204) | 每项最多取四条最近非空助手输出，每条截到 4000 字符，用于卡片活动摘要。 |
| [`inputStatuses(items)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java#L223) | 将人类指令与命令、消息和轮次关联，推算已收到、排队、已应用或未应用；排除已撤回的队列项。 |
| [`Item.closed()`](../../backend/src/main/java/com/linkmind/conversation/work/WorkAccess.java#L24) | WITHDRAWN 或 COMPLETED 返回真，调用方用它阻止向已结束事项继续写入。 |

## 合上源码想一想

WHERE 条件究竟挡住了什么？打开 listModelContext，从一个授权版本已改变的工具回执往下跟。第一层找到依赖该回执的答复，递归层继续找使用那些答复的调用。只过滤最初那条工具记录，会让后来的模型从旧回答里间接读回相同内容。
