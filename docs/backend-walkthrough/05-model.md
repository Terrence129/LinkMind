# 模型选择、请求、流式回答与改向

[回到走读目录](README.md)

点击方法名可直接打开源码。带类名前缀的是内部类或回调接口的方法。

[ModelCatalog](#modelcatalog) · [OpenAiModels](#openaimodels) · [ModelClient](#modelclient) · [ChatProtocol](#chatprotocol) · [ResponsesProtocol](#responsesprotocol) · [ResponsesSocket](#responsessocket) · [ModelFailure](#modelfailure) · [IntegrationTrace](#integrationtrace)

## ModelCatalog

页面只需要知道有哪些模型可选。后端还要知道请求发到哪个 URL、使用哪种协议、凭据应当交给哪个地址。这里把可公开的 Choice 与只在后端使用的 Endpoint 分开保存。

[打开 ModelCatalog.java](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java)

文件内的相关类型：[Choice](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L255)、[AvailableModel](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L256)、[Protocol](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L259)、[Settings](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L261)、[Endpoint](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L308)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ModelCatalog(environment, openAiModels, openAiKey, …)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L41) | 读取主备槽位与可选官方凭据，验证模式、地址、模型、协议和声明的思考强度。用供应商与模型组成的 Choice 索引端点，重复配置会报错。 |
| [`resolveKey(primary, host)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L107) | 优先使用明确配置的官方密钥，否则尝试从匹配同一官方主机的槽位取已配置凭据。 |
| [`availableModels()`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L115) | 刷新官方目录，汇合可用官方模型和自定义槽位，给页面返回名称、是否远程和可用强度。 |
| [`settings(Choice)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L145) | 按 Choice 找当前端点并检查能否选择，不可用抛 400，通过则给出基础路由设置。 |
| [`settings(Choice, String)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L153) | 带 effort 的重载先取基础设置，再核对请求的强度是否受此路由支持。 |
| [`steeringEndpoint(choice, settings)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L162) | 只有符合本项目条件的 Responses 路由才生成 WebSocket 地址。回放可使用本机 ws，合格官方路由使用 wss。 |
| [`reasoningEfforts(choice, route)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L172) | 根据具体协议、模型与地址给出允许的强度；自定义端点使用显式声明。兼容同一报文格式不能推导出全部模型能力。 |
| [`keyFor(choice, saved)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L187) | 对照持久化的 URL 和协议，取仍匹配该路由的凭据。找不到匹配路由或远程路由缺凭据时返回对应失败原因。 |
| [`matchesRoute(endpoint, saved)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L206) | 比较当前端点和轮次快照的 URL、协议，保证取到的密钥属于同一路由。 |
| [`findEndpoint(choice)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L211) | 优先匹配有密钥且符合目录条件的官方模型，再查自定义主备槽。 |
| [`canSelect(choice, endpoint)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L221) | 在启用官方目录时对官方主机实施模型选择过滤，其他配置按当前环境处理。 |
| [`hasOfficialHost(endpoint, host)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L234) | 核对 HTTPS、主机名和默认或 443 端口，供归属判断和凭据匹配使用。 |
| [`refreshOpenAi()`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L240) | 在同步方法内按期限刷新；成功的列表过滤、去重、排序后缓存五分钟，失败保留已有结果并在二十秒后允许重试。 |
| [`eligibleOpenAi(model)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L251) | 根据仓库采用的模型 ID 格式筛选官方目录条目，这里处理的是标识符。 |
| [`Settings(String, int, Protocol, boolean, int, int)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L263) | 短构造方法用于建立基础端点，填默认工具并发度、零费用上限和空上下文配置。 |
| [`Settings.withReasoningEffort(effort)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L267) | 返回一份带本次思考强度的新设置，none 对应关闭思考。 |
| [`Settings.withReasoningEfforts(efforts)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L272) | 返回一份新的设置，记录这个端点所声明的强度选项。 |
| [`Settings.forSummary()`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L277) | 派生摘要调用的设置，关闭 thinking 并清空本次 reasoningEffort，保留路由和执行预算。 |
| [`Settings(完整配置)`](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L290) | 紧凑构造方法在反序列化旧轮次时补齐缺失字段，包括旧协议、步数、执行时长与费用等。 |

## OpenAiModels

这个类只负责取官方目录。取到空列表和请求失败是两件事：前者可以更新缓存为空，后者返回空 Optional 让目录保留旧数据。

[打开 OpenAiModels.java](../../backend/src/main/java/com/linkmind/model/OpenAiModels.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`OpenAiModels(json)`](../../backend/src/main/java/com/linkmind/model/OpenAiModels.java#L20) | 保存 JSON 解析器，供读取模型目录使用。 |
| [`list(key)`](../../backend/src/main/java/com/linkmind/model/OpenAiModels.java#L24) | 带服务端凭据请求固定的 /v1/models，设置连接和读取超时，禁止跟随重定向。成功提取 data 中的字符串 ID；非 200、坏 JSON 或网络失败返回空 Optional。 |

## ModelClient

执行器给它统一的输入列表、截止位置和可用工具，它负责编码、鉴权、收流、判断结束并归还结果。浏览器和供应商之间有两条独立连接：浏览器断开 SSE，后台模型连接仍有自己的生命周期。

[打开 ModelClient.java](../../backend/src/main/java/com/linkmind/model/ModelClient.java)

文件内的相关类型：[Input](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L480)、[Definition](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L486)、[Call](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L491)、[Result](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L492)、[SteerBatch](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L511)、[Steering](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L513)、[Reasoning](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L522)、[Protocol](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L526)、[Stream](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L531)、[Execution](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L566)、[Request](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L572)、[InvalidEvent](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L586)。

### 连接生命周期与路由

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ModelClient(json, catalog, trace, nativeSteering)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L58) | 建立两个协议适配器，保存目录、追踪器和改向开关，配置到期任务取消后的队列清理。 |
| [`begin(turnId)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L69) | 为本轮建立进程内执行状态，后续取消和改向可以按轮次找到当前请求。 |
| [`end(turnId)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L73) | 轮次执行退出后移除这份内存状态，持久化结果仍在数据库。 |
| [`cancel(turnId)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L77) | 给执行状态打取消标记，有进行中的请求就中止连接并保留原因。 |
| [`steer(turnId, through)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L86) | 只向前推进改向序号。原生连接唤醒读取循环；普通流若已落后就中止旧请求，让执行器带新输入重新决策。 |
| [`abort(request, reason)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L99) | 原子记录第一个中止原因，再异步取消等待响应头的任务、关闭输入流或 socket，唤醒等待者。 |
| [`closeBody(response)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L112) | 尝试关闭已有 HTTP 响应流，容忍已经断开的连接。 |
| [`estimate(choice, settings, inputs, …)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L142) | 按实际协议先生成 JSON，连工具定义与原生续接项一起估算 token。结果用于容量控制，供应商实际用量另行记录。 |
| [`protocol(settings)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L157) | 根据路由协议选择 Responses 或 Chat 编解码器。 |

### HTTP 与 WebSocket 收发

| 方法 | 执行过程与结果 |
| --- | --- |
| [`generate(turnId, cutoff, choice, …)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L168) | 用冻结的设置构造请求并按路由取密钥；核对取消、改向、空闲及整轮期限。HTTP 成功且是事件流才标接收；只有原生连接在首个请求发送前建立失败才能回退 HTTP。 |
| [`readSocket(execution, request, endpoint, …)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L265) | 在同一 WebSocket 上处理 response.create、改向接收及后继响应；按 ID 核对事件。待确认时断线会留下 MODEL_STEER_UNCERTAIN，避免盲目重发。 |
| [`superseded(execution, request)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L398) | 检查原生连接正在读的输出是否已被更新输入超越，过时文字不继续交给正文回调。 |
| [`sendSocket(socket, body)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L405) | 将一条结构化事件编码为完整文本帧，限时等待发送完成。 |
| [`httpFailure(response)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L410) | 读有大小上限的错误体，识别上下文超限；即使正文无法解析，413 仍可归为 CONTEXT_FULL。 |
| [`readStream(reader, stream, cutAfterText, request)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L424) | 按空行拼出一个 SSE 事件，多行 data 拼接。把 JSON 帧交给协议解析，把 [DONE] 交给结束处理；提前 EOF 返回 STREAM_CLOSED。 |
| [`continuation(settings, result, receipts)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L457) | 先保留模型的原生输出，再按调用顺序把每个 call ID 配上相应回执。Responses 写 function_call_output，Chat 写 role=tool。 |
| [`stop()`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L474) | 关闭超时调度器、HTTP 客户端与异步断开执行器，避免组件已销毁还有网络任务。 |

### 输入、回调和解析接口

| 方法 | 执行过程与结果 |
| --- | --- |
| [`Input(role, content)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L481) | 文字输入的简写构造，保存角色和内容，并把原生协议项初始化为空列表。 |
| [`Result.failure(reason, usage)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L506) | 建立包含原因与可选用量、但没有工具提议及原生输出的 Result。 |
| [`Steering.initialAccepted()`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L514) | Steering 接口的首次响应确认回调，实现者负责决定此轮还能否接受。 |
| [`Steering.inputs(through)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L516) | Steering 接口按新上界向存储层索取允许投递的一批改向输入。 |
| [`Steering.advance(batch, prior)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L517) | Steering 接口在后继响应到达时通知上层切换调用记录，可附带旧响应的用量。 |
| [`Steering.rejected()`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L518) | Steering 接口通知持久层清除已明确拒绝的改向。 |
| [`Reasoning.accept(block, text)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L523) | Reasoning 回调接口把一个有块名的预览片段交给调用者，展示条件由上层决定。 |
| [`Protocol.request(model, settings, inputs, …)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L527) | Protocol 接口规定如何把统一输入、工具及输出额度编码成供应商请求。 |
| [`Protocol.stream(settings, delta, reasoning)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L528) | Protocol 接口为单次请求创建独立的流解析状态，连接正文与预览回调。 |
| [`Stream(delta, reasoning)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L537) | 基类保存正文和预览回调，两种协议复用同一套基础输出处理。 |
| [`Stream.thought(block, text)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L542) | 检查块名长度和零字符，再转交供应商提供的预览片段。 |
| [`Stream.event(event)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L547) | 抽象方法，由具体协议解释一帧 JSON；返回 null 表示还要继续读取。 |
| [`Stream.done()`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L549) | 基类收到没有协议终态支持的结束标记时返回 INVALID_STREAM，Chat 的实现另行核对 finish_reason。 |
| [`Stream.usage()`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L553) | 交回本次解析器最新取得的供应商用量，可为空。 |
| [`Stream.text(text)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L557) | 检查零字符，记录是否出现过非空白文字，向上游提交片段；回调拒收时返回取消结果。 |
| [`Request(cutoff)`](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L581) | 按当前输入截止序号初始化单次网络请求状态，供超时和改向逻辑比对。 |

## ChatProtocol

一次 Chat 流可能把同一调用的函数名、参数文字分成许多片，还会额外送用量。类中的状态专属于一次请求，直到协议结束才拿得到完整提议。

[打开 ChatProtocol.java](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java)

文件内的相关类型：[ChatStream](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L71)、[Fragments](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L160)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ChatProtocol(json)`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L24) | 保存编码器，供构造和恢复 Chat 消息使用。 |
| [`request(model, settings, inputs, …)`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L29) | 把统一输入变为 messages，填流式选项、最大输出和工具。DeepSeek 可携带 thinking 设置，末尾若是普通助手残文会补一条继续请求。 |
| [`stream(settings, delta, reasoning)`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L67) | 按路由创建本次 ChatStream，仅 DeepSeek 这条适配路径解析原生工具和思考片段。 |
| [`ChatStream(delta, preview, supportsTools)`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L78) | 绑定正文及预览回调，记住当前协议是否支持工具，并为这一条流单独积累内容。 |
| [`ChatStream.event(event)`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L84) | 读取 choices[0] 里新到的正文、结束原因、工具参数分片与用量；按 index 归集调用，对不支持的输出返回明确错误。 |
| [`ChatStream.done()`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L123) | 收到 [DONE] 时看 finish_reason。stop 需要有可见文字且没有未结工具，length 表示截断，tool_calls 则组装完整提议。 |
| [`ChatStream.toolResult()`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L137) | 将各索引的分片变成完整调用，并保存带 tool_calls 的原生助手消息供下一步续接。 |
| [`ChatStream.assistant()`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L151) | 组装带 role、content 及必要 reasoning_content 的原生助手消息，保留供应商续接所需字段。 |
| [`Fragments.append(part)`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L165) | 拼同一调用的名称与参数，核对类型及 ID 一致，限制参数长度；尚未生成可执行操作。 |
| [`Fragments.call()`](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java#L183) | 收齐后核对 ID 和名称，生成包含原始参数字符串的 Call。 |

## ResponsesProtocol

Responses 用带 type 的事件区分文字、思考摘要和函数参数。一次调用最终还会提供完整 output 数组，解析器可以把它和此前收到的分片相互核对。

[打开 ResponsesProtocol.java](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java)

文件内的相关类型：[ResponsesStream](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java#L64)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ResponsesProtocol(json)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java#L24) | 接入编码器，用于构造 Responses 格式的 input 与工具定义。 |
| [`request(model, settings, inputs, …)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java#L29) | 用 input 混排角色消息与原生条目，设置 store=false、流式返回、可选输出上限、推理强度或摘要预览，以及严格函数 schema。 |
| [`stream(settings, delta, reasoning)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java#L60) | 为一次请求新建 ResponsesStream，供网络层交入各个事件。 |
| [`ResponsesStream(delta, reasoning)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java#L67) | 保存本次输出回调，并按 item ID 独立拼接函数参数分片。 |
| [`ResponsesStream.event(event)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java#L72) | 按 type 分派正文、拒绝、思考摘要、函数参数、失败及完成事件。中间帧继续读，完成或错误才返回结果。 |
| [`ResponsesStream.completed(response)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java#L115) | 核对响应完成状态与 output 数组，把最终函数参数与已收到分片对比。存在调用就交回完整提议，否则须有可见文字才能正常结束。 |

## ResponsesSocket

JDK 会在自己的线程上回调网络事件，模型执行器则想按先后顺序处理完整消息。这里用有上限的队列衔接两者。真正决定是否采纳改向的是 ModelClient 与存储层。

[打开 ResponsesSocket.java](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java)

文件内的相关类型：[Event](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L62)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`onOpen(socket)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L17) | 建立连接后向 JDK 请求接收第一条消息。 |
| [`onText(socket, data, last)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L22) | 累积分片，last 为真才将整条文本事件入队。超过单事件大小或队列已满就中止连接，正常时继续请求下一帧。 |
| [`onClose(socket, statusCode, reason)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L35) | 对端关闭时标记并唤醒等待事件的线程。 |
| [`onError(socket, error)`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L41) | 网络层报告错误时同样标记关闭，使读取循环能退出。 |
| [`signalClose()`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L45) | 写关闭标记，并放入唤醒信号。 |
| [`wake()`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L50) | 尝试投递 text 为 null 的事件，用于通知读取线程检查关闭或新的改向。 |
| [`next()`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L54) | 从有界队列最多等待 250 毫秒取一项，超时可重新检查状态。 |
| [`closed()`](../../backend/src/main/java/com/linkmind/model/responses/ResponsesSocket.java#L58) | 同时满足已标记关闭和队列已排空才返回真，使已到达的事件仍有机会被处理。 |

## ModelFailure

模型网络、上下文或执行预算都可能让当前步骤停止。此异常只承载原因码，最终如何落到轮次状态要继续看执行器和存储层。

[打开 ModelFailure.java](../../backend/src/main/java/com/linkmind/model/ModelFailure.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ModelFailure(reason)`](../../backend/src/main/java/com/linkmind/model/ModelFailure.java#L4) | 把模型层的可识别原因码放进运行时异常，执行器可以将它转换成轮次结果。 |

## IntegrationTrace

需要证明集成模式实际向供应商发了什么时，可以显式启用本地追踪。文件记录经过处理的请求正文；调用方另行设置的鉴权头不会传给这个类。

[打开 IntegrationTrace.java](../../backend/src/main/java/com/linkmind/model/IntegrationTrace.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`IntegrationTrace(json, environment, path, cutMarker)`](../../backend/src/main/java/com/linkmind/model/IntegrationTrace.java#L24) | 只有 model-integration 且配置了路径才创建仅用户可读写的新文件，用于合成身份的请求证据。 |
| [`request(body)`](../../backend/src/main/java/com/linkmind/model/IntegrationTrace.java#L37) | 解析请求正文并脱敏，逐行追加 JSON。测试标记匹配且已有工具结果时，每种模型至多触发一次指定的断流条件。 |
| [`redact(node)`](../../backend/src/main/java/com/linkmind/model/IntegrationTrace.java#L55) | 递归替换 reasoning_content、encrypted_content，并从 reasoning 项移除 summary。普通输入正文仍可能写入，因此此功能限定在隔离的集成模式。 |

## 合上源码想一想

从 ChatProtocol.done 和 ResponsesProtocol.completed 分别找出能执行工具的时刻，再回到 ConversationExecutor.parse 和 execute。能拼成字符串、能解析成 JSON、通过授权、收到业务回执，是四个独立判断。
