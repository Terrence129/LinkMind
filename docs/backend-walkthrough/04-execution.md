# 后台执行一轮对话与工具调用

[回到走读目录](README.md)

点击方法名可直接打开源码。带类名前缀的是内部类或回调接口的方法。

[ConversationExecutor](#conversationexecutor) · [ContextWindow](#contextwindow) · [StreamBuffer](#streambuffer) · [WorkTools](#worktools) · [RoomTools](#roomtools) · [RuntimeSettings](#runtimesettings)

## ConversationExecutor

提交事务完成后，调度器就能领取工作。先读 [ConversationExecutor.run](../../backend/src/main/java/com/linkmind/agent/ConversationExecutor.java)，再按需要进入 [ConversationScheduler](../../backend/src/main/java/com/linkmind/agent/ConversationScheduler.java) 查看领取与租约，或进入 [ModelStep](../../backend/src/main/java/com/linkmind/agent/ModelStep.java) 查看单步模型请求。数据库侧的对应方法见[会话事务](02-conversation.md#会话事务)。

执行链中的相关类型：[CallOutput](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L211)、[ReasoningPreview](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L287)、[ExecutionBudget](../../backend/src/main/java/com/linkmind/agent/ExecutionBudget.java#L9)、[Attempt](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L338)、[ParsedCall](../../backend/src/main/java/com/linkmind/agent/tool/ToolCallParser.java#L50)。

### 调度和主循环

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ConversationScheduler(schema, journal, queue, …)`](../../backend/src/main/java/com/linkmind/agent/ConversationScheduler.java#L41) | 保存可服务身份和事件清理范围，维护执行槽位、活跃轮次和线程池。 |
| [`poll()`](../../backend/src/main/java/com/linkmind/agent/ConversationScheduler.java#L56) | 上次检查返回后约 150 毫秒再检查。库就绪才领取，最多占八个执行槽且最后一个留给前台；工作交给虚拟线程，结束或异常都会释放槽位。 |
| [`maintainWorkers()`](../../backend/src/main/java/com/linkmind/agent/ConversationScheduler.java#L101) | 为活跃轮续租并同步改向序号；失去租约就通知模型取消。每轮检查还分批整理失联执行者。 |
| [`maintainEvents()`](../../backend/src/main/java/com/linkmind/agent/ConversationScheduler.java#L113) | 给旧终态轮补回放期限，开启清理时分批删过期事件，每批用独立的存储事务。 |
| [`run(turn, workers)`](../../backend/src/main/java/com/linkmind/agent/ConversationExecutor.java#L27) | 推进一个用户轮次。每步检查预算、准备材料、调用模型；若模型提出工具，先登记再执行，带回回执继续；普通答复交给 finish 判断结束或跟进。 |
| [`decide(turn, exchanges, uses, …)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L71) | 遇到 CONTEXT_CHANGED 时重新准备一份当前允许的材料，再试一次决策。其他模型错误照常传播。 |

### 构造输入并请求模型

| 方法 | 执行过程与结果 |
| --- | --- |
| [`decision(turn, step, exchanges, …)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L85) | 组装角色说明、历史、可用证据和工具；让窗口规划器控制长度，记录实际请求后流式调用模型。有可见正文后不会因超窗从头重发同一段回答。 |
| [`summarize(turn, step, inputs, …)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L179) | 为压缩单独登记 SUMMARY 调用，不声明工具，限制汇集的文字长度。记账并收尾，仅正常 STOP 的文字可作为候选摘要。 |
| [`generate(turn, call, inputs, …)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L196) | 选本轮或摘要参数，传入剩余时间、接收确认及正文回调。设费用限制时关闭原生改向；ModelFailure 转为有原因的 Result。 |

### 一条流里的文字与思考块

| 方法 | 执行过程与结果 |
| --- | --- |
| [`CallOutput(turn, call, showReasoning, budget)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L219) | 为当前模型调用保存输出目标、预览条件与预算，并初始化一组缓冲区。 |
| [`CallOutput.reset(next)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L226) | 切换到指定 Step，为它单独创建正文合并器和思考块收集器，避免新旧答复写到一起。 |
| [`CallOutput.reply(chunk)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L233) | 正文到来先结束正在显示的思考段，再把正文送给文字缓冲。 |
| [`CallOutput.thought(block, chunk)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L238) | 将供应商给出的预览片段按块送入当前调用的 ReasoningPreview。 |
| [`CallOutput.flush()`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L242) | 刷出思考块和待写正文，返回正文缓冲是否曾收到非空文字，供判断重试使用。 |
| [`CallOutput.initialAccepted()`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L248) | 原生连接创建初始响应时，请存储层登记已接受的输入。 |
| [`CallOutput.inputs(through)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L255) | 收到新的改向位置时检查预算与最大步数，领取允许补交的消息，把 ID 和含引用的原文组成一个批次。 |
| [`CallOutput.advance(batch, prior)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L270) | 先结束旧片段，在库中推进至已确认的后继调用，必要时结算旧调用用量，再切换输出缓冲。 |
| [`CallOutput.rejected()`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L282) | 告知存储层本次原生改向已被明确拒绝，清除悬而未决的标记。 |
| [`ReasoningPreview(turn, call, showText)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L297) | 记住本轮和本次调用，以及是否允许展示供应商给出的预览文字。 |
| [`ReasoningPreview.accept(block, text)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L303) | 按段与块区分预览，最多登记 16 个块、合计最多 12000 个字符单元。允许时才写文字，截断时避免切开代理字符。 |
| [`ReasoningPreview.beforeReply()`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L320) | 正文开始时刷出并收束当前思考段，推进段号，后续块可以与前一段区分。 |
| [`ReasoningPreview.flush()`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L328) | 将每个思考块的缓冲刷完，再清掉内存中的缓冲引用。 |
| [`ReasoningPreview.settle(outcome)`](../../backend/src/main/java/com/linkmind/agent/ModelStep.java#L333) | 有登记过块才通知存储层给这次调用的思考预览填结束原因。 |

### 工具执行与预算

从 [AgentTool](../../backend/src/main/java/com/linkmind/agent/tool/AgentTool.java) 看一个能力怎样接入。Spring 收集 `AgentTool.Provider`，每项同时绑定模型可见定义、执行策略、调用函数和可选批处理。[ChannelCapabilities](../../backend/src/main/java/com/linkmind/conversation/channel/ChannelCapabilities.java) 和 [ConnectorCapabilities](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorCapabilities.java) 提供各自的能力。[RoomTools](../../backend/src/main/java/com/linkmind/replay/RoomTools.java) 仅由 replay 和 model-integration 加载。最后一轮只保留能直接交付或原子结束的工具。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`dispatch(turn, step, calls, …)`](../../backend/src/main/java/com/linkmind/agent/tool/ToolDispatcher.java#L26) | 仅声明可并行的连续读取能在配置宽度内并发，写操作或其他工具按顺序走。等整批完成，再按模型提出的次序收集回执。 |
| [`ExecutionBudget(turn)`](../../backend/src/main/java/com/linkmind/agent/ExecutionBudget.java#L17) | 从本轮冻结的执行时长计算单调时钟上的截止点，建立独立的累计费用账。 |
| [`ExecutionBudget.stopped()`](../../backend/src/main/java/com/linkmind/agent/ExecutionBudget.java#L22) | 检查超时、已达费用上限和启用费用限制时的用量缺失；返回停止原因，仍有预算就返回 null。 |
| [`ExecutionBudget.require()`](../../backend/src/main/java/com/linkmind/agent/ExecutionBudget.java#L30) | 把 stopped 的结果转换成 ModelFailure，让即将开始的下一步立即停止。 |
| [`ExecutionBudget.account(result)`](../../backend/src/main/java/com/linkmind/agent/ExecutionBudget.java#L35) | 用本轮容量与价格表估算一次调用的费用并累计；缺数据就记下，供下一次预算检查处理。 |
| [`parse(call)`](../../backend/src/main/java/com/linkmind/agent/tool/ToolCallParser.java#L20) | 严格解析完整的工具参数，拒绝重复 JSON 键或多余尾随内容。整理调用 ID、工具名、可比较的参数指纹。 |
| [`declared`](../../backend/src/main/java/com/linkmind/agent/tool/ToolRegistry.java#L42) | 按本步实际发出的工具定义取回原处理器。未声明的名字以 TOOL_NOT_DECLARED 留痕。 |
| [`evidence(result, historical)`](../../backend/src/main/java/com/linkmind/agent/context/RequestContext.java#L92) | 把真实结算状态、可选原因和回执整理给模型；历史证据还附工具名和操作 ID 方便辨认来源。 |
| [`remaining()`](../../backend/src/main/java/com/linkmind/agent/ExecutionBudget.java#L43) | 将单调时钟截止点与当前时间的差值换算为毫秒，用于约束下一次网络操作。 |
| [`sha256(text)`](../../backend/src/main/java/com/linkmind/agent/tool/ToolCallParser.java#L42) | 给规范化参数计算十六进制指纹，判断同一个工具调用 ID 是否换过内容。 |
| [`stop()`](../../backend/src/main/java/com/linkmind/agent/ConversationScheduler.java#L124) | 调度器关闭工作线程池，ModelStep 单独关闭流定时器。 |

## ContextWindow

模型一次能读的内容有限。用户眼中的聊天可以一直增长，后端必须决定哪几轮保留原文、哪几轮压成摘要，以及什么时候值得重新压缩。原文仍在库里，引用可以按授权回读。

[打开 ContextWindow.java](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java)

文件内的相关类型：[Entry](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L212)、[Plan](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L213)、[Cached](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L215)、[SummaryResult](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L216)、[Summarize](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L217)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ContextWindow(model, requestsLog, json)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L38) | 保存模型客户端、存储层和 JSON 编码器，用实际请求结构估算容量，并能查找已保存摘要。 |
| [`plan(turn, step, base, …)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L44) | 先试完整历史或旧摘要加尾部消息，超过阈值才尝试压缩较早的整轮。新方案须能缩小请求且来源仍有效；重试后仍超过硬上限则报 CONTEXT_FULL。 |
| [`payload(turn, step, base, …)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L92) | 把系统说明、可选旧摘要和保留的近期消息组装到一起，必要时加读原文工具，同时列出直接可见 ID 与被摘要覆盖的 ID，估算请求大小。 |
| [`cached(row, entries, step)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L129) | 核对候选摘要的权限版本、来源数量、轮次切分点和原文指纹。任何一项变化就放弃复用。 |
| [`retain(entries, work, target, overflow)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L138) | 从尾部向前估算需要保留的近期文字，并保护当前轮及恢复来源轮；返回最远可压缩到的位置。 |
| [`safeCut(turn, entries, cached, …)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L156) | 先粗估可装入摘要请求的前缀，再用真实请求结构重新估算，必要时退回上一个完整轮次的边界。 |
| [`safeBoundary(entries, cut)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L175) | 检查切点两侧属于不同轮次，同时至少留下一条近期输入。 |
| [`summaryInput(cached, old)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L180) | 把旧摘要和带短引用、角色、序号的原文装成两条模型输入，明确这些历史材料的用途。 |
| [`roughTokens(entry)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L192) | 粗估单条消息大小用于寻找切点，区分 ASCII 和其他字符，保留固定开销。 |
| [`fingerprint(sources)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L203) | 对序列化后的源消息列表计算 SHA-256；原文、顺序或参与计算的字段有变，摘要就不能直接复用。 |
| [`Summarize.run(inputs, sourceIds, output)`](../../backend/src/main/java/com/linkmind/agent/context/ContextWindow.java#L218) | Summarize 回调接口。窗口规划器传入材料、来源 ID 和输出上限，执行器负责真正调用模型并交回摘要。 |

## StreamBuffer

模型一次可能只吐一两个字。每个字都写数据库会产生很多事务，攒太久页面又迟迟看不到回答。这里先立即送第一段，随后按时间或字节数合并小片段。

[打开 StreamBuffer.java](../../backend/src/main/java/com/linkmind/agent/StreamBuffer.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`StreamBuffer(timer, millis, bytes, …)`](../../backend/src/main/java/com/linkmind/agent/StreamBuffer.java#L23) | 接收调度器、时间与字节阈值、持久化函数和异常中止回调。每个实例只负责一条输出流。 |
| [`accept(text)`](../../backend/src/main/java/com/linkmind/agent/StreamBuffer.java#L31) | 第一段立即写，之后的小段按时间或 UTF-8 字节数合并。达到阈值先刷积压文字，保证交付顺序。 |
| [`timedFlush(ticket)`](../../backend/src/main/java/com/linkmind/agent/StreamBuffer.java#L50) | 定时器持锁核对批次号，过期回调直接走开；刷写异常则记录错误并通知中止。 |
| [`finish()`](../../backend/src/main/java/com/linkmind/agent/StreamBuffer.java#L62) | 结束前写完积压文字，将后台刷写异常带回调用线程；返回此前是否接收过非空文字。 |
| [`write(text)`](../../backend/src/main/java/com/linkmind/agent/StreamBuffer.java#L68) | 调用外部持久化函数；它返回 false 时将缓冲置为停止，后续停止接收。 |
| [`flush()`](../../backend/src/main/java/com/linkmind/agent/StreamBuffer.java#L73) | 递增批次号、取消旧定时任务，再取出整段文字、清空缓冲并写入。 |

## WorkTools

给主助手的工具允许接委托，给事项执行者的工具允许等待、报告或交回。模型看到的是工具名字、说明和参数 schema，后端收到完整调用时还会自己验参数。

[打开 WorkTools.java](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`WorkTools(json)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L30) | 构造主助手和事项执行者各自的工具名、用途和 JSON 参数声明，让模型在当前入口看到合适的能力。 |
| [`forEntry(entry)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L78) | MAIN 可接受、管理、读取事项；WORKER 可等输入、报告或交回；普通 CHAT 返回空列表。 |
| [`contains(name)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L86) | 判断名字是否属于事项工具，过滤事项卡片里不需要重复展示的回执。 |
| [`find(entry, name)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L90) | 在该入口允许的定义中按名字查找，找不到返回空。 |
| [`valid(name, args)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L102) | 按具体工具检查参数个数、字段类型与限制。例如等输入可以给问题或事件键，至少要提供一种。 |
| [`validManagement(args)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L118) | 检查管理动作是否合法；暂停与恢复允许空文本，回复、排队、打断、撤回要求有效文字。 |
| [`id(args)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L128) | 将 workId 解析为 UUID，长度或格式无效返回 null。 |
| [`Session.validText(text, length)`](../../backend/src/main/java/com/linkmind/conversation/session/Session.java#L17) | 限制普通文字非空白、长度在上限内且没有零字符，卡片、搜索和工具都能复用。 |
| [`nullableText(args, name, limit)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L138) | 检查允许为空的 JSON 字段：显式 null 可接受，否则按受限字符串校验。 |
| [`validText(args, name, limit)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L142) | 先确认 JSON 字段是字符串，再交给 text 检查内容。 |
| [`tool(json, name, description, …)`](../../backend/src/main/java/com/linkmind/conversation/work/WorkTools.java#L146) | 将属性和必填项组为禁止额外字段的对象 schema，再包装为带版本的工具声明。 |

## RoomTools

房间例子由单独的本地验收服务返回回执。模型只能填小时和人数，调用地址、凭据和操作 ID 由服务端控制。这个文件能说明一次提议怎样变成可核对的结果，不能作为真实会议系统或微信已接通的证据。

[打开 RoomTools.java](../../backend/src/main/java/com/linkmind/replay/RoomTools.java)

使用的类型包括 [Tool](../../backend/src/main/java/com/linkmind/replay/RoomTools.java#L137)、[RoomRequest](../../backend/src/main/java/com/linkmind/replay/RoomTools.java#L138)、[Outcome](../../backend/src/main/java/com/linkmind/agent/tool/AgentTool.java#L36)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`RoomTools(actions, json, env, …)`](../../backend/src/main/java/com/linkmind/replay/RoomTools.java#L33) | 只为指定验收身份配置固定回环服务。replay 可声明查房间和预订，model-integration 只声明查询；普通运行没有房间工具。 |
| [`available(owner)`](../../backend/src/main/java/com/linkmind/replay/RoomTools.java#L70) | 核对 owner，返回该身份可用的固定工具列表。 |
| [`arguments(args)`](../../backend/src/main/java/com/linkmind/replay/RoomTools.java#L74) | 只接受 hour 和 capacity 两个整数字段，核对小时 0～23、人数 1～1000，生成结构化 RoomRequest。 |
| [`invoke(tool, operationId, request, remainingMillis)`](../../backend/src/main/java/com/linkmind/replay/RoomTools.java#L86) | 将参数和操作 ID 发往固定本地服务。查询校验 rooms 数组，预订核对 reserved 与操作 ID；缺可靠回执时，写操作记 UNKNOWN，读操作记 FAILED。 |

## RuntimeSettings

有三层数值需要区分：环境默认值、用户保存的覆盖值、某一轮入队时冻结的实际配置。读 view 能解释页面，读 snapshot 才能解释排队后究竟按什么配置执行。

[打开 RuntimeSettings.java](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java)

文件内的相关类型：[Budget](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L191)、[Context](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L193)、[Effective](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L206)、[Capacity](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L208)、[ConfiguredCapacity](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L238)、[View](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L239)、[Update](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L240)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`RuntimeSettings(mapper, json, env)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L28) | 加载默认预算、压缩参数、可选自定义容量与模型覆盖表。启动时拒绝重复模型和越界参数。 |
| [`number(env, key)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L59) | 从环境中以 linkmind. 为前缀读取必需整数配置。 |
| [`view(owner, choice, route)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L63) | 从全局默认值起步，叠加当前用户预算和模型专属上下文覆盖，再按实际容量算有效参数给页面。 |
| [`snapshot(owner, choice, route)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L75) | 创建轮次时冻结设置。缺容量、窗口组合不可用，或启用费用上限却没有价格时，返回 400。 |
| [`save(owner, choice, route, input)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L91) | 同一事务处理预算或上下文的重置与写入。通用预算用空供应商和模型键，模型专属上下文用实际键，最后返回重新读取的配置。 |
| [`requireEffective(effective)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L116) | 验证保留量小于压缩阈值，且给摘要留下正的输入容量。 |
| [`capacity(choice, route)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L122) | 优先取用户配置的模型能力，再按仓库内置的官方端点与模型配对，最后回退到自定义容量。结果可为空。 |
| [`rate(window, output, maxInput, …)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L145) | 将窗口、最大输入输出与每百万 token 价格打包为 Capacity，供后续算预算。 |
| [`validate(Capacity)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L150) | 容量重载核对各上限和价格范围，拒绝负价格、非正窗口或无法容纳的输出等组合。 |
| [`validate(Budget, Context, boolean)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L162) | 核对步数、时长、并发度、费用精度和压缩比例。页面设置的执行时间还须按整分钟。 |
| [`range(value, minimum, maximum, field)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L185) | 检查单个整数是否位于闭区间内，越界时带配置名抛错。 |
| [`Context.effective(capacity)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L195) | 从窗口先留出输出和余量，算硬输入上限、触发压缩点、要保留的近期量和摘要调用上限。 |
| [`Capacity.priced()`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L210) | 输入、输出两项价格都存在，才可按代码规则估费。 |
| [`Capacity.inputLimit(output)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L214) | 将窗口扣掉本次预留输出，再和可选的独立输入上限取较小值。 |
| [`Capacity.estimateCost(usage)`](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L218) | 从供应商用量读取输入输出 token，按已知缓存价与长输入规则折算美元，信息不足返回 null。 |

## 合上源码想一想

模型提议预订房间后，服务端若在派发之后收不到回执，应该展示什么？先读 dispatch → authorizeTool → RoomTools.invoke → settleTool。可确认的拒绝与无法确认的写入有不同状态。再看 hasPriorEffect 和 interruptOrphan，解释为什么简单重跑可能订两次。
