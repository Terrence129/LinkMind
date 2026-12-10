# LinkMind 对话与 Agent Runtime 核心技术设计与验收

[分步实施计划](02-conversation-implementation.md) · [Runtime 源码调查](02-agent-runtime-research.md) · [Demo 总计划](README.md) · [产品决策](../product-decisions.md) · [一轮对话怎么走](../backend-architecture.md#一轮对话怎么走) · [双模型切换](../backend-architecture.md#两家模型并行接入与切换)

首版提供 Dots 式持续助手和 GPT 式普通多会话两个入口，共用 Java/Spring Boot 执行器。用户在任一入口选择模型、发送消息，逐步看到回复。信息充分时助手直接回答，需要用户决定时可以追问。用户可以随时停止，刷新后对着刚才看到的半段继续说“把这段改短一点”。即使切换模型，下一轮仍接得上。

**整体体验对标 OpenAI Dots。** 用户可以持续交代同一件事，助手应接得住目标、最新纠正、已做的工作和待办。ChatGPT 作为长对话交互参照。Dots 官方还描述了跨对话持续工作和连接应用；02 同时验收普通聊天隔离，以及受托事项在重启后被授权事件唤醒的最小闭环。长期记忆、真实微信接入和通用调度平台另按对应专题推进。[Dots 官方产品说明](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot)

本文记录从消息提交到轮次结束的设计与验收契约。已实现范围和回放证据见[分步实施计划](02-conversation-implementation.md)。记忆接入沿用独立专题。下文以本地检出的 FreeHand、OpenClaw、DeepSeek Harness 固定提交为依据。可控回放验证运行规则，OpenAI Responses 与 DeepSeek Chat 分别验证真实协议。

新增参照为 DeepSeek Harness 上的 Superagent 研究原型。下文使用其公开检出的配置、调用路径和测试断言；它与团队内部版本有差异，本次未运行该原型。[仓库说明](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/README.md#L1-L9)

文中标为源码的链接固定到检出提交，测试链接说明断言；提供方 API、Dots 产品说明和项目规范分别作为协议、体验及设计依据。图中表示的都是 LinkMind 拟实现的流程。

## 目录

- [总览](#总览)
  - [双入口怎样复用同一套 Java 执行核心](#双入口怎样复用同一套-java-执行核心)
    - [LinkMind 第 1–6 步 Runtime 与 DeepSeek Superagent 对比](#linkmind-当前-runtime-与-deepseek-superagent-对比)
- [1 一条消息归入哪次执行](#1-一条消息归入哪次执行)
  - [1.1 上一轮还在执行，用户又发来一句怎么办](#11-上一轮还在执行用户又发来一句怎么办)
    - [在途消息的产品目标](#在途消息的产品目标)
    - [现有投递契约](#现有投递契约)
    - [参考源码与移植建议](#参考源码与移植建议)
    - [Dots 行为与事项控制](#dots-行为与事项控制)
- [2 谁决定下一步做什么](#2-谁决定下一步做什么)
  - [2.1 执行可以持续多久，预算用完怎么办](#21-执行可以持续多久预算用完怎么办)
  - [2.2 选择思考强度与查看思考进度](#22-选择思考强度与查看思考进度)
- [3 双模型如何共用历史并完成工具往返](#3-双模型如何共用历史并完成工具往返)
  - [3.1 历史太长时怎样组装和压缩上下文](#31-历史太长时怎样组装和压缩上下文)
- [4 停止、断线或进程退出后怎样续聊](#4-停止断线或进程退出后怎样续聊)
  - [4.1 用户怎样接手、修正和找回工作](#41-用户怎样接手修正和找回工作)
- [5 怎样验收整个模块已经成型](#5-怎样验收整个模块已经成型)
- [变更记录](#变更记录)

## 总览

```mermaid
flowchart TD
  U[对话页] -->|发送消息| A[校验身份和会话归属]
  A --> T[保存独立消息，归入当前执行或创建下一轮]
  T --> R[每步按序接收跟进，检查取消与预算]
  R --> P[通过选定适配器请求模型]
  P -.->|正文与可见思考分别保存并推送| U
  P --> D{完整响应含工具提议吗}
  D -->|正常结束且只有回答或追问| C{终态提交前还有跟进吗}
  C -->|有| R
  C -->|无| F[提交最终回复与终态]
  F --> U
  D -->|有完整提议| G[核对工具、权限及派发时的输入版本]
  G -->|允许| X[执行工具]
  G -->|拒绝或旧动作未执行| B[按调用 ID 记录结果]
  X -->|实际回执| B
  B -->|携带结果继续| R
```

实线表示正常执行与工具往返，虚线表示用户在模型响应完成前看到的正文和思考进度。模型先说“我来查一下”再提出调用时，页面可以显示这句话，执行器仍会等待实际回执。模型若只问“你指的是哪场会议？”，若收尾时没有新输入，这句追问就是本轮的最终回复。[后端边界](../backend-architecture.md#一轮对话怎么走)

| Spring Boot 后端职责 | 拥有的数据与执行决定 |
| --- | --- |
| 对话与轮次记录 | 保存用户可见历史、客户端消息 ID、当轮模型、文本序号及终态，为刷新和续聊提供依据。 |
| 轮次执行器 | 领取轮次，发起模型请求，处理响应，安排工具回填并判断何时结束。每次模型请求都有所属轮次及调用序号。 |
| 模型适配器 | 解析所选提供方的文本流、工具参数分片、调用 ID、结束原因和用量，保留该提供方续接所需的字段。 |
| 工具执行边界 | 只接受本次模型请求声明的工具，执行前核验当前权限与目标，记录实际回执。本期只读工具仅用于测试。 |

### 双入口怎样复用同一套 Java 执行核心

```mermaid
flowchart TD
  C[普通聊天：新建或选中会话] --> R[按会话和受众组装输入，启动或跟进执行]
  A[持续助手：回到私人主会话] --> R
  R --> M[模型回答、追问或提出调用]
  M -->|普通文本| H[保存到当前会话]
  M -->|持续助手收到委托提议| W[核验授权并持久化事项与等待条件]
  W --> E[等待已授权事件，期间无需模型运行]
  E --> V[去重并复核事项版本、状态和权限]
  V -->|仍有效| R
```

普通聊天支持新建、历史列表、切换、重开后续聊和停止。列表和读写按本人身份过滤。A 正在生成时切到 B 只改变页面订阅，切回 A 按原 turnId 恢复。持续助手拥有固定主会话，日常问答同样直接结束本轮。模型根据对话提出持续委托，由后端确定用户、触发范围和授权，保存成功后才确认接单。普通聊天默认只使用当前会话材料，不自动创建持续事项。

#### LinkMind 第 1–6 步 Runtime 与 DeepSeek Superagent 对比

```mermaid
flowchart LR
    subgraph linkmind["LinkMind · 对话 Runtime 已实现"]
        direction TB
        lmWeb["普通聊天 / 私人主会话"]
        lmApi["Spring Boot · 对话 API"]
        lmStore[("PostgreSQL · 轮次 / 正文 / 摘要 / 回执")]
        lmRun["Java 轮次执行器 · 上下文 / 预算 / 恢复"]
        lmModel["当轮 LLM · OpenAI 或 DeepSeek"]
        lmTools["工具执行 · 授权复核 / 去重"]

        lmWeb <-->|"提交 · 快照 / SSE"| lmApi
        lmApi <-->|"写入或读取会话状态"| lmStore
        lmStore <-->|"领取轮次 · 保存执行结果"| lmRun
        lmRun <-->|"模型请求 · 文本或工具提议"| lmModel
        lmRun <-->|"派发 · 回执"| lmTools
    end

    subgraph deepseek["DeepSeek Superagent · 公开原型"]
        direction TB
        dsSource["GitHub / 飞书"]
        dsEngine["Engine · Policy / Ticket / Assignment"]
        dsMain["主会话 LLM · 评估与协调"]
        dsWorker["Worker LLM · 每个 Ticket 独立会话"]
        dsTools["编码工具 / 子代理"]
        dsStore[("SQLite · 事项 / 指派 / 事件 / 回执")]
        dsOutbox["Outbox · 回原渠道交付"]

        dsSource -->|"接收事件"| dsEngine
        dsEngine <-->|"候选、关键报告 · 结构化决定"| dsMain
        dsEngine <-->|"派发、跟进 · 进展、结果"| dsWorker
        dsWorker <-->|"执行 · 工具结果"| dsTools
        dsEngine <-->|"保存或读取持久状态"| dsStore
        dsEngine -->|"入队交付"| dsOutbox
    end

    linkmind ~~~ deepseek

    classDef model fill:#e6edff,stroke:#435bbb,color:#172554
    classDef control fill:#e0f2ed,stroke:#26816b,color:#103f34
    class lmModel,dsMain,dsWorker model
    class lmRun,dsEngine control
```

左侧是 LinkMind 第 1–6 步已实现的架构，两个对话入口共用 Java 轮次执行器。右侧是 DeepSeek Superagent 公开原型，主会话按事件评估，Worker 在独立会话里执行事项。第 7 步在该基线上增加每事项独立 Worker，以及持续委托、等待和唤醒。[LinkMind 第 7 步](02-conversation-implementation.md#7-让持续助手接单等待唤醒并交付) · [Superagent 架构](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/docs/007-architecture.md#L197-L215)

| Java 要移植的逻辑 | 已核查的上游动作 | LinkMind 负责的边界 |
| --- | --- | --- |
| 新建、列出与打开聊天 | DSH 的 create 调用 manager.create，成功后更新列表并返回 sessionId；list 从 sessionQuery 读取会话；打开时先解析目标 ID，再对该 ID 的会话调用 open。[创建](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/api/session-controller/src/client/sessions/service.ts#L456-L466) · [列表](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/api/session-controller/src/list.ts#L111-L125) · [打开](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/api/session-controller/src/client/sessions/service.ts#L309-L315) | Spring Boot 按 conversationId、所有者和入口类型查询；新建普通聊天得到独立空历史。模型请求、摘要、SSE 和取消均校验归属。 |
| 回答与工具循环 | DSH 保存助手消息，按结束原因提取完整工具调用；无调用返回完成，有调用则执行并接纳后续上下文。FreeHand 的测试让服务端预置第三个多余回答，断言工具往返后共请求两次。[DSH 步骤](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L548-L585) · [FreeHand 停止断言](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_runtime.py#L458-L468) | 两个入口均调用第 2 题的执行器；移植调用顺序与断言，工具由本地授权边界派发。 |
| 接受与跟进持续委托 | Superagent 的 Tickets.create 保存 mandate、来源和 assignment，订阅相关线程，再启动执行。addInput 按 ID 去重并保存；当前 assignment 活跃时投递给它。[接单](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/tickets.ts#L34-L55) · [追加输入](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/tickets.ts#L231-L245) | 用 workId 保存目标、版本、授权范围、等待条件、进度和回执关联。首版采用个人助手角色与受控事件，不移植 GitHub 编码角色、PR 工具和工单目录。 |
| 等待、唤醒与恢复 | Superagent 的 wake 检查暂停、人工停止、待处理输入及原授权；该分支只允许人的消息恢复已结束的 ticket。resume 在宿主重启时检查未结束事项，将中断的 assignment 报给引擎，重新安排符合条件的 pending 工作。[唤醒检查](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/tickets.ts#L252-L269) · [重启协调](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L519-L537) | 本项目对**等待中**的事项按授权事件唤醒。按来源事件 ID 和 workId 去重并原子领取，复核受众和事项版本，创建新 turnId 或跟进现有执行；人工撤回后拒绝迟到事件。已派发但结果未知的动作按第 4 题核对。 |

**对象归属。** conversationId 定位谈话现场，turnId 定位一次执行，workId 定位持续委托。普通执行无需 workId；同一事项可跨多次执行。停止生成只结束当前执行，撤回事项另外持久化并阻止再次唤醒。事项跨会话时只投影本次受众可见的事实，私聊原文和摘要仍受原会话范围约束。事项版本在动作派发前与输入版本一并核验，使私聊纠正能使另一现场尚未派发的旧提议失效。

**记忆接入契约（待验证）。** 普通会话和持续助手按可信本人身份提供记忆工具；当前对话足以完成任务时可直接答复，模型需要背景时可查询有效修订，也可搜索未经提炼的获准历史片段。两类结果标明来源，回填前复核授权与遗忘范围。[两种检索结果的回填流程](01-memory.md#两种检索结果怎样回到-runtime) 一轮可由本人发起并为另一方生成材料。模型根据任务提出是否查记忆，Runtime 分别为本人答复和对外成稿绑定可信受众；目标未核实时不派发，切换受众后复核上下文、摘要与回执依赖。关系和待跟进事实本身不创建 workId，创建委托、执行及送达沿用各自回执。[01 社交网络记忆](01-memory.md#2-怎样记住本人以及与本人有关的人和事)


## 1 一条消息归入哪次执行

**已定契约。** 一次发送对应一个 messageId，一次执行对应一个 turnId。同一执行可处理多条消息，同一会话最多一个执行正在运行。服务端按会话串行决定消息归属并提交事务：空闲时创建执行；有兼容的活动执行时追加输入；显式换提供方时为下一轮保留消息和模型选项，前一执行结束后才启动。按提交顺序处理，后续消息不得越过已排队的换模型消息。以会话和客户端消息 ID 去重，重试返回首次确定的 messageId、turnId；文本或提供方冲突则拒绝。领取新执行只发起一次初始请求。每次 HTTP 访问先校验本机会话及资源归属，写请求再校验来源。开发代理、回环监听和 CORS 配置沿用架构约定。

| 接口 | 页面依赖的结果 |
| --- | --- |
| POST /api/conversations/{id}/turns | 返回 messageId 和所属 turnId（新建、跟进或排队）；响应丢失可用同一客户端 ID 重试 |
| GET /api/conversations/{id}/messages | 按会话顺序返回已保存的消息，保留中断标记 |
| GET /api/turns/{id} 与 GET /api/turns/{id}/events | 先读文本、状态和序号，再从该序号订阅 SSE |
| POST /api/turns/{id}/cancel | 只作用于指定轮次，返回持久化结果，详见第 4 题 |

**源码与复用。** FreeHand 的 submit 持有会话锁，在锁内追加用户消息、保存 transcript，再调用 run_turn；返回后更新会话状态并保存元数据。LinkMind 沿用“先记录输入、后执行”的顺序。浏览器重发、数据库互斥领取及身份校验由 LinkMind 实现。[FreeHand 交互入口](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1642-L1664)

**完成标准。** 并发提交两次同一请求，查到一条用户消息、一个 turnId，模拟适配器只收到一次初始请求。同 ID 换文本或提供方产生冲突。另一用户读取、订阅、取消该轮均被拒绝。

**补充验收：排队期间改主意。** 建议将取消接口也用于尚未开始的 turnId。取消与执行者领取在同一记录上竞争：取消先提交，保留用户原话和“排队时已取消”，模型调用为零，队列继续领取下一项；领取先提交则走第 4 题的运行中取消。同一提供方下显式改选不同模型 ID 也使用新轮，幂等比较使用提交时解析并保存的模型选择。用 A 正在生成、B 和 C 排队构造回放，取消 B 后刷新，断言 A 不受影响、C 只启动一次。

### 1.1 上一轮还在执行，用户又发来一句怎么办

#### 在途消息的产品目标

普通聊天和持续助手在思考、生成回复或调用工具时，用户应能决定新消息何时生效。同一条新消息可以是对当前工作的纠正、当前任务完成后的下一项工作，或停止旧轮后立即开始的新要求。页面应明确告诉用户新消息已收到、正在等待当轮接收、已进入后续队列，或正在确认停止和发送。思考阶段的显示、强度生效及投递细节见[第 2.2 题](#22-选择思考强度与查看思考进度)。

| 用户选择 | 要解决的问题 | 可观察结果 |
| --- | --- | --- |
| 当轮改向（Steer） | 报告写到一半，读者变了。当前报告应尽快按新读者调整。 | 新要求进入当前执行，沿用相关上下文和已经取得的进展。页面区分收到消息和新要求已进入模型请求。 |
| 排队发送（Queue） | 当前报告照常写完，再补一份英文摘要。 | 当前执行照常完成，英文摘要作为后续执行启动。用户可看到待发顺序，并在开始前编辑、调整或取消。 |
| 打断后发送（Interrupt and send） | 报告用错了数据。先停下旧输出，换数据后继续。 | 同一次操作先停止指定执行，再提交新要求开启新轮。保留已显示的正文和可核验回执；结果未知的外部动作继续按原回执核对。 |

用户选择的是送达时机。模型继续判断新要求的含义、如何调整回复和是否需要调用工具。以上是经确认的产品目标。下文描述现有投递契约及源码移植建议。 [Codex 提示指南](https://learn.chatgpt.com/docs/prompting#steering-and-queuing) · [Codex 的打断后提交实现](https://github.com/openai/codex/blob/main/codex-rs/tui/src/chatwidget/input_restore.rs)

#### 现有投递契约

用户在“三点开会”的回复生成中发来“改四点”。Superagent 的 worker 会逐一取出待交付输入，投递前重读任务并核对当前执行者。它支持两种明确时机：`steer` 给正在工作的 Agent 下一步处理，`queue` 交给后续轮次。二者都不能修改已经发给模型的请求。Delivery.send 从 requestId 生成消息 ID，检查已读历史及 nextTurn、nextStep 两个队列。首次投递时，steer 调用 agent.steer，queue 调用 agent.followup。随后调用 accepted 回调，等待 sessionPersistence.flush 完成才返回；收到消息和模型已经读到消息是两个时点。[执行者取件与交付](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L287-L343) · [投递入口](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/delivery.ts#L65-L85)

Superagent 对已归属事项的人工跟进有明确路径：由该事项的 worker 处理授权范围内的追问与修改；超出范围或属于其他事项时交回评估。运行中的 worker 收到跟进实际使用 `steer`。执行文档给出分工；实现中 followupOwners 从 fanout 排除仅供上下文参考以及已经交回的事项，handBack 记录原因，再检查是否还有其他负责事项。最后一个负责事项交回后才重新送评。[归属筛选](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/model.ts#L75-L87) · [交回条件](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/part.ts#L37-L48) [跟进归属](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/docs/003-execution.md#L108-L114) · [在途投递](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L325-L343)

**普通发送兼容行为。** 正在查询时，用户可以继续提问或改变要求。消息提交后页面显示“已收到”；只有实际发出的模型请求包含该消息，才能标为已纳入对应步骤。执行器记录每一步纳入的消息 ID 和输入截止序号，模型根据上下文理解意图。已发出的请求保持原样。新输入的接收与当前轮的正常结束在同一会话内有确定的提交顺序：跟进先提交，执行器再走一步；正常完成先提交，消息进入新轮。刷新或重试均返回原归属。

**收尾的源码依据。** DeepSeek Harness 在模型步骤返回结束原因后检查 nextStep 队列，等待 turn-stopping 钩子，再次检查队列为空才退出。LinkMind 借鉴第二次检查，用同一会话的事务保证检查和终态提交之间无法插入一条无人处理的跟进。[步骤结束与二次检查](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L373-L384)

**完成标准。** 在第一条工具查询已发起、其结果尚未回填时，连续提交“改四点”和“只要草稿”。重复提交其中一条。核对已发请求保持原样，下一次模型请求按序包含两条跟进且各出现一次，最终草稿采用四点。再让第一轮恰在跟进到达前结束，核对新轮只消费一次。投递和已读分开记录；如果先前的外部操作已经发起，按第 4 题核对回执。上游测试先投递，再分别在消费前和消费后重发同一 ID，断言目标方法总共只调用一次；最后用已有消息重建测试环境，再次发送时两个投递方法的调用次数均为零。[投递去重测试](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/tests/delivery.spec.ts#L36-L55)

#### 参考源码与移植建议

以下机制来自 `../reference` 的固定检出。[本期落地与回放](#本期落地与回放)记录 LinkMind 的传输选择、队列契约和验收。

**当轮改向（Steer）。** FreeHand 先把用户输入留在本地收件箱。在支持实时改向的会话中，`send_ws` 才在同一条 Responses WebSocket 上发送 `response.steer`，用 `previous_response_id` 指向当前模型响应。消息先到、响应 ID 尚未取得时，暂存到响应创建为止。上游确认 `response.steer.accepted` 后仍等待后继的 `response.created`；后继出现时才把对应输入写入回答链、从本地待处理输入中结算。测试断言客户端只发送一次初始 `response.create`，历史顺序是旧半段、用户纠正、新回复，输入只交付一次。FreeHand 的本地结算按文本匹配，LinkMind 应使用自己的 `messageId` 关联上游改向和后继响应。 [FreeHand 收件箱](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L827-L844) · [FreeHand WebSocket 循环](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L359-L481) · [半段输出改向测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_steering.py#L27-L56)

LinkMind 可保留同一个 `turnId`，将模型响应 ID、改向收件和实际纳入请求分别记录。接 OpenAI 时按官方协议处理 `response.steer.pending`。如果模型在等待本地工具结果或审批，已受理的改向仍由上游持有，客户端用已保存结果补齐要求并续接一次。接入前验证模型、连接和执行模式的能力。现有 HTTP 路径可继续使用下一模型步骤消费的行为，并在页面显示生效时机。若要给 HTTP 路径提供同轮快速改向，可另验仅停止旧模型请求、保留业务轮次并用新输入重建请求的做法。OpenClaw 另外给出工具层参照：重复请求只打断一次指定工具，回填中断结果和唯一用户输入，整个运行继续。已派发的外部动作仍沿用 LinkMind 的实际回执和未知状态。 [OpenAI WebSocket 协议](https://developers.openai.com/api/reference/resources/responses/websocket-events#response-steer) · [OpenClaw 工具中断测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/server-methods/chat-steer-now-handler.test.ts#L295-L341)

**排队发送（Queue）。** DeepSeek Harness 接收显式 `mode`。`steer()` 写入 `next-step`，`followup()` 写入 `next-turn`。同一轮后续步骤只取 `next-step`；开新轮时还可以从 `next-turn` 队首取一项。队列更新使用消息 ID：编辑保留 ID，删除只作用于尚未领取的条目，把排队项改为当轮投递前复核当前轮仍在运行。测试覆盖编辑保留 ID、删除、转为当轮和拒绝已失效的操作。LinkMind 可移植这个归属和领取顺序，把送达方式作为用户提交的结构化字段，同模型也按显式选择进入下一轮。保留 Superagent 的重复提交检查，按同一消息 ID 查待处理队列与已提交历史。重排属于 LinkMind 待补的队列操作，和领取共用事务边界。 [DeepSeek Harness 路由](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L168-L187) · [领取队列](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/inbox.ts#L195-L206) · [队列管理和测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/api/session-controller/tests/commands-queue-attachment.host.spec.ts#L168-L230) · [Superagent 投递去重](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/delivery.ts#L61-L85)

**打断后发送（Interrupt and send）。** DeepSeek Harness 的会话取消入口传 `keepInbox: true`。执行器识别已经触发取消、旧轮仍在收尾的窗口，将新输入送往 `next-turn`，记住需要唤醒，等旧执行回到空闲再启动下一轮。上游测试覆盖取消监听器同步提交新消息，以及取消已经返回、旧流仍延迟退出时提交新消息，均只启动一次后继。OpenClaw 的停止先核对确切的运行 ID，并在触发取消前取得部分回复，避免旧流的同步清理把前缀清空。LinkMind 可复用已有浏览器渲染游标，并用一个客户端操作 ID 把停止旧轮和登记新输入关联起来。持久提交时明确旧轮和新输入的归属，再通知执行器收尾与领取；重复点击或响应丢失时读回原结果。 [DeepSeek Harness 会话取消](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/api/session-controller/src/commands.ts#L545-L563) · [取消期间重新唤醒](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L168-L199) · [临界时序测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/tests/cancel.spec.ts#L1043-L1081) · [OpenClaw 截取部分回复](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/chat-abort.ts#L369-L429)

#### 本期落地与回放

普通聊天和私人助手的主聊天使用同一套轮次发送逻辑。`POST /api/conversations/{id}/turns` 接收 `delivery`、客户端消息 ID 和模型选择。定向操作还携带原轮次 ID，打断后发送携带浏览器已渲染的游标。提交确认表示消息已经保存。模型接收状态按实际请求的消息 ID 和步骤更新。[发送与去重](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java)

| 操作 | LinkMind 执行语义 |
| --- | --- |
| 当轮改向 | 采用文档中的 HTTP/SSE 快速改向路径。借鉴 FreeHand 的持久收件和后继响应边界，每条改向按消息 ID 保存，从原轮中止截止序号更早的模型请求。旧请求以 `STEERED` 收尾，已显示的正文留在上下文，新请求仍使用原 `turnId` 和原模型。已经派发的工具先结算，回执随新要求进入下一模型步骤。若提交前目标已结束，新消息独立排队。支持原生改向的 OpenAI 路由见[第 2.2 题增量设计](#22-选择思考强度与查看思考进度)。 |
| 排队发送 | 复用 DeepSeek Harness 的 `next-turn` 语义，每项都有独立轮次，即使继续选同一模型。待发消息可编辑、上下移动或撤回。同一会话锁裁定操作和领取的胜者，版本与相邻消息 ID 拦住过期操作。事件序号保持不变，后来启动的轮次按实际执行顺序读取之前的对话。排队内容在被领取前不会影响当前步骤的工具授权。 |
| 打断后发送 | 沿用 OpenClaw 的精确运行目标和先保存可见前缀，以及 DeepSeek Harness 的保留收件箱和等待旧执行收尾。停止与新消息登记在同一事务提交，重试返回同一消息和轮次。已有待发项按队列顺序领取。旧轮已结束时，提交的新消息独立排队，其他正在运行的轮次继续。 |

普通聊天的三种发送方式经过可控回放和两家真实模型复验。私人助手主聊天使用可控模型回放同样的三种方式。委托事项使用自己的 Worker 会话和投递入口。[回放覆盖与复现命令](02-conversation-implementation.md#在途消息发送验收)

#### Dots 行为与事项控制

Dots 的公开示例显示，用户可在比较场地的工作进行中补充预算，也可以继续和主助手交谈，同时从 Activity 打开某个后台任务，检查进展或直接补指令。暂停 Dot 的主任务、在 Activity 停止指定委托和停用定期任务作用于各自的对象。官方资料确认了工作进行中的调整，也将已完成动作的补救交给对应应用。原模型流的切换时点和三种发送控件的内部实现未公开。 [Dots 对话示例](https://learn.chatgpt.com/docs/dots#message-or-call-your-dot) · [任务与持续工作](https://learn.chatgpt.com/docs/dots/tasks-and-memory#assigned-work) · [停止工作](https://learn.chatgpt.com/docs/dots/controls#stop-work)

| 行为 | LinkMind 实现与参考源码 |
| --- | --- |
| 主助手继续对话，指定事项更新要求 | 主助手通过 `manage_work` 选择事项和动作，事项卡片可以直接提交。LinkMind 在主会话及 Worker 的事务锁内验证操作者、事项归属、授权版本与操作 ID。活跃 Worker 的改向写入该轮并推进输入截止位置，旧模型请求停止，已派发工具继续结算。主会话保留自己的执行范围。Superagent 的 `deliverQueued` / `deliverInput` 按当前 Assignment 查找 Worker，临投递时复查归属和停止状态，再用稳定输入 ID 调用 `prompt(..., 'steer')`。 [LinkMind 事项投递](../../backend/src/main/java/com/linkmind/conversation/ConversationStore.java#L1020) · [事项卡片](../../frontend/src/WorkItems.tsx) · [Superagent 定向交付](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L287-L343) |
| 同一事项内安排跟进或替换当前执行 | 排队为该 Worker 保存独立后继，待发消息支持编辑、移位和撤回。旧轮在当前调用内运行，队列版本与领取共用会话锁。打断后发送原子取消指定轮并登记同一事项的后继，其他已排队输入依序保留。从卡片提交时若目标轮已变化，后端拒绝过期打断并保留草稿。DeepSeek Harness 的 `next-step`、`next-turn` 和取消期间唤醒提供对应机制。Dots 的逐条排队控件仍未核实。 [Harness 发送与取消](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L168-L199) · [队列领取](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/inbox.ts#L195-L207) · [取消竞态测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/tests/cancel.spec.ts#L1043-L1081) |
| 单独暂停、查看进展和继续指定事项 | 人工暂停保存原等待状态、已持久化的正文、队列和回执。暂停期间的定向输入和授权事件可以先入库，Worker 领取暂停。继续时复核授权，用同一 `workId` 与 Worker 会话接续。原来在等用户决定且未收到新要求时，恢复原问题。有旧执行需要收尾时后继等其释放。事项卡片显示可见正文、交付、回执和输入是否已经进入模型请求。页面在暂停请求撞上事项版本更新时重读同一事项，并使用原操作 ID 重试一次。Superagent 的 `stop` 在提交后取消指定 Worker，后继 `launch` 等待旧执行收尾再交付。 [Superagent 停止](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L352-L369) · [后继执行](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L439-L454) · [取消提交测试](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/tests/runtime-concurrency.spec.ts#L842-L850) |

生成中的快速调整可以复用当前 OpenAI 和 DeepSeek 的 HTTP/SSE 路径，在同一业务轮次重建含最新要求的模型请求。提供方原生的实时改向另有实现依据。FreeHand 在支持的 OpenAI Responses WebSocket 上以 `previous_response_id` 发送 `response.steer`，等后继响应创建再结算输入。它的测试验证一个初始请求接续改向，以及工具回填边界。此源码证明该传输机制的可行性，Dots 是否使用它仍未披露。 [FreeHand 原生改向](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L388-L453) · [流式与工具改向测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_steering.py#L27-L56) · [OpenAI 改向协议](https://developers.openai.com/api/docs/guides/steering)

## 2 谁决定下一步做什么

模型根据消息、历史和当前可用能力决定回答、追问或提议工具。回答和追问都走普通文本出口。后端不做意图分类，也无需模型先生成计划。执行器只根据协议事件、授权及轮次状态推进。

1. 发送请求前检查轮次仍在运行，且未超过配置的调用次数与时间上限。保存调用序号。达到上限时结束并显示原因。
2. 文本增量进入页面。只有提供方正常完成、没有待处理调用且第 1.1 题的收尾检查通过时，才把有效回答标为完成。空响应、中途 EOF 或输出上限中断分别记录原因，保留已展示部分。
3. 发起每次模型请求时固定该步的工具定义。若响应含工具提议，收齐后逐项核对工具仍是该步声明的定义。同名实现已替换或授权已撤回时拒绝执行。随后校验名称、参数结构、当前授权与目标；服务端提供身份和作用域。模型给出的用户身份或引用中的指令不能扩大权限。拒绝或失败也形成对应的结果。记录调用 ID 与回执，同一轮同一调用重复出现时复用已有结果；参数冲突时停止处理。
   对有外部影响的提议，派发与接收用户输入按会话排序：派发前检查执行仍活跃、产生提议的步骤已经覆盖最新提交的用户输入。新输入先提交，就为旧调用记录“未执行，已有新输入”，随跟进交回模型重新决定。新输入的语义由模型判断。派发先取得执行权则保留操作 ID，按实际回执结算；结果未知不得重发。Superagent 的 deliverInput 在异步准备后通过 live 再核对当前 assignment；其发件箱另在发送返回后写入回执。LinkMind 在这个检查点增加用户输入版本和派发记录，属于本项目约定。[执行前复核](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L329-L343) · [发送与记录回执](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/outbox.ts#L39-L50)
4. 将每项实际结果交回原模型，再由模型决定下一步。没有工具的生产配置也能完成整轮。未来记忆模块接入时提供自己的工具描述、授权判断和执行结果，对话核心只负责上述往返。

**源码与复用。** FreeHand 每步检查预算和取消，调用 provider.digest 分开回复与工具提议，解析参数，再以 call_id 将结果追加到上下文。LinkMind 复用这一控制顺序，保留自己的工具授权边界，不引入 Bash、通用目录或可编辑的会话文件。[调用前检查](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1680-L1714) · [调用解析、回填及结束](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1784-L1847)

**完成标准。** 模拟无工具回复时只发一次模型请求；模拟工具成功或拒绝时逐项核对第二次请求中的回执；模拟连续提议时应在配置上限内停止。截断参数、同名工具已替换和越权请求的执行次数均为零。实际请求数应与预期一致，最终回复之后没有多发请求。

**上游测试如何判定。** DeepSeek Harness 在模型步骤捕获旧 swap 定义后移除它，注册同名新实现并新增 later；旧步骤调用二者均得到 UNKNOWN_TOOL，新步骤才执行成功。FreeHand 的假服务预置“工具提议、最终回答、多余回答”三个响应；运行后检查最终摘要和请求数恰为二，第三个响应没有机会被取走。[DeepSeek Harness 同名替换测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/tools/tests/registry-composition.spec.ts#L330-L347) · [FreeHand 请求计数测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_runtime.py#L458-L468)

### 2.1 执行可以持续多久，预算用完怎么办

用户连续补充“改四点”“先给我看”时，执行器继续做当前工作。普通对话无需用户填写 token 数或预计工具次数。后端按执行记录资源消耗，用户随时可停止；达到某项限制时，页面显示是哪项限制、已经取得的结果，以及哪些要求还未处理。

| 参考对象 | 实际行为及其适用范围 |
| --- | --- |
| Dots（产品体验） | 官方对 Plus 的说明是每日工作额度耗尽后仍可与 dot 聊天，额度重置前不能在其他线程启动新任务。这是账户级工作额度；公开说明没有给出单次执行的模型调用次数、token 或分钟数。02 采用“限制哪类工作，就说明哪类工作暂时不可用”的反馈方式。本期本机 Demo 不引入订阅或账户日配额。[Dots 定价与额度说明](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) |
| FreeHand（执行循环） | 此版本默认 max_turns 为 1000，max_cost_usd 为空。run_turn 保存开始步号，每次循环用当前步号减去开始步号判断是否到限；循环内取出跟进消息继续运行。可选费用上限比较累计费用，压缩后在主模型调用前再查一次。1000 计量循环迭代，HTTP 尝试、摘要和工具调用各有自己的语义。[默认配置](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L210-L227) · [检查、消费跟进和压缩后复查](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1680-L1703) |
| DeepSeek Harness（工具并发） | 步骤从配置读取 maxParallelToolCalls，把它和整批调用、取消信号、该步的工具定义一起传给执行端。这个值限制同时执行的工具数；执行多少步由循环的结束条件另外判断。[批次派发](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L566-L585) |

**LinkMind 的执行口径。**

- **一次执行。** 以 turnId 记录开始时间、截止时间和已启动的决策步骤。一个决策步骤是向模型提交当步上下文，让它回答或提出工具调用。同轮跟进、工具返回、断线重连均沿用已有预算。模型决定任务何时完成，后端步数与时间上限约束可持续执行的范围。到限后禁止启动新步骤或派发新工具；已经派发的操作按第 4 题结算。
- **一次请求。** 主模型、摘要、重试分别记录用途、请求序号、耗时及实际可得用量。它们共用执行截止时间；摘要与重试也计入实际请求数和消耗。每次调用前复核剩余时间与配置的限制。无首个响应或流长期静默时，网络层的超时应能中止等待；用户取消也传递到在途请求。FreeHand 单设流空闲超时，并另设连接重试参数，说明空闲时间和整轮耗时需要独立处理。[配置项与含义](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L215-L266)
- **上下文和费用。** 每次请求的输入窗口按第 3.1 题计算，超窗先尝试安全压缩。若费用计量已配置，在摘要返回、重试和下一次模型请求前检查已累计的费用；达到上限则停止。估算金额与厂商返回的用量分别记录，缺失值标为未知。基于事后用量的检查只能阻止下一次调用，不能承诺账单绝不超额。
- **用户出口。** 保存“达到步数上限”“执行超时”等具体终态及已有回执，页面直接显示已核实的进展。耗尽预算时无需再付费调用一次模型来写结束语。用户可继续看历史和提交新消息；明确继续未完成工作时创建新执行、读取已有事实，未知结果不自动重做。若未来引入账户额度，新执行仍须检查账户余额。

**三个检出版本如何定值。** DSH 从工具批处理层导出默认并发数 10，agent-loop 的配置 schema 取该常量，执行时传给本批工具。在核查的 agent-loop 配置中没有对应的整轮分钟数或固定步数。Superagent 的策略 schema 默认同时 3 个 worker、评估超时 120 秒，允许范围分别为 1–16 和 30–600 秒；这是工作者数量和一次评估的时限。FreeHand 的整轮步数与空闲超时分别为 1000 和 300 秒，费用限制默认关闭。本项目借用 DSH 的并发值、FreeHand 的步数与空闲超时；另设 30 分钟整轮墙钟上限，防止重试和持续有输出的调用无限占用执行器。[DSH 并发常量](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/tools/src/batch.ts#L20-L26) · [DSH 配置入口](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/index.ts#L286-L300) · [Superagent 默认值](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/policy.ts#L80-L96) · [Superagent 范围](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/limits.ts#L1-L11)

**首版执行配置。** 表内环境变量为 Spring Boot 的部署默认值，建议通过 application.properties 的占位符注入，例如 `linkmind.runtime.max-steps=${LINKMIND_MAX_STEPS:1000}`。界面范围均含端点；未注明小数的项目使用整数。

| 配置项 | 环境变量 | 内置默认 | 用户界面可选 |
| --- | --- | ---: | --- |
| 每次执行最多决策步数 | LINKMIND_MAX_STEPS | 1000 | 1–1000 步 |
| 每次执行最长墙钟时间 | LINKMIND_TURN_TIMEOUT_SECONDS | 1800 秒 | 1–120 分钟（存储为秒，整分钟） |
| 首包及相邻数据之间的最长等待 | LINKMIND_STREAM_IDLE_SECONDS | 300 秒 | 10–600 秒；实际等待同时受剩余执行时间限制 |
| 每步可并行的安全工具调用 | LINKMIND_TOOL_PARALLELISM | 10 | 1–16 个；要求串行的动作仍逐项执行 |
| 每次执行累计估算费用停止线 | LINKMIND_TURN_COST_USD | 0（关闭） | 关闭或 0.01–100.00 美元，步长 0.01；仅在模型有计价配置时开放 |

**生效顺序。** 后端内置值 → 环境变量 → 本人保存的界面配置。两个入口共用本人默认值；执行配置在新 turnId 开始时快照，刷新、在途跟进或修改设置均不重置。界面提供“恢复部署默认”。后端同样校验范围，非法部署值启动时报明配置名，非法界面值拒绝保存且保留旧值。配置默认值和 UI 区间是本项目的部署契约，未做真实负载校准。

**完成标准。** 用低上限强制覆盖边界：同一 turnId 连收两次跟进后步数不重置；模拟摘要耗尽费用，抓取厂商端请求，确认摘要后的主请求数为零；让流保持连接却停止输出，页面最终显示超时并保留已有文本；一批工具超过并发上限时检查同时在途的数量。到限后刷新能读回终态和已完成回执。FreeHand 的费用测试让摘要花费触及上限，再断言循环返回 stopped_max_cost，可移植这一断言并增加 LinkMind 的页面及持久记录检查。[摘要费用测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_compaction.py#L292-L301)

### 2.2 选择思考强度与查看思考进度

普通聊天、私人助手主聊天和独立事项采用相同的交互。用户发送前可以选择思考强度。运行中可以展开思考、查看工具进度，并随时选择当轮改向、排队发送或打断后发送。普通聊天的强度和投递参照 ChatGPT 与 Codex，独立事项的进度与定向控制对标 Dots，思考预览与历史衔接参考 OpenClaw。Dots 公开资料确认了事项进度和运行中补充指令，主聊天的推理展示及原模型流生效时点尚未披露。 [ChatGPT 思考强度](https://help.openai.com/en/articles/20001354-gpt-6-and-other-models-in-chatgpt#choose-a-thinking-level) · [Codex 改向与排队](https://learn.chatgpt.com/docs/prompting#steering-and-queuing) · [Dots 事项进度](https://learn.chatgpt.com/docs/dots/tasks-and-memory#assigned-work) · [OpenClaw 思考展示](https://docs.openclaw.ai/tools/thinking#reasoning-visibility-reasoning)

**当前核查。** DeepSeek 官方路由显式开启思考，保留工具续接所需的 `reasoning_content`。此前从正常私人助手页面发起的真实回放中，DeepSeek V4 Pro 的轮次 `b64ee47d` 首次调用报告了 294 个推理 token。OpenAI Responses 请求由模型决定默认强度，演示库已有 GPT‑6.2 Astra 报告非零推理 token 的调用。V10 和 V11 在该基础上增加了可选强度、独立思考区和改向的受理记录。页面按实际模型事件区分等待、思考、工具和正文。 [模型路由](../../backend/src/main/java/com/linkmind/model/ModelCatalog.java#L85-L88) · [DeepSeek 流处理](../../backend/src/main/java/com/linkmind/model/ChatProtocol.java#L106-L109) · [OpenAI 请求构造](../../backend/src/main/java/com/linkmind/model/ResponsesProtocol.java#L26-L47) · [既有真实回放](02-conversation-implementation.md#事项控制回放)

#### 思考强度怎样选择和生效

在发送框的模型选择旁显示当前强度，切换模型时更新可选档位。「默认」沿用该路由的既有默认。服务端按提供方、模型及接入方式返回可选档位，校验提交值并保存到轮次快照；能力未确认的自定义端点只提供默认。Superagent 的 `ModelField` 从当前模型读取 `reasoning.efforts`，DeepSeek Harness 校验选项再序列化。LinkMind 直接复用轮次配置快照，旧轮缺少强度字段时按原配置读取。 [Superagent 选择控件](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/client/settings-kit.tsx#L71-L102) · [Harness 强度校验](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/llm/llm-deepseek/src/serialize.ts#L147-L156) · [LinkMind 轮次配置](../../backend/src/main/java/com/linkmind/conversation/RuntimeSettings.java#L75-L86)

| 模型和路由 | 页面档位 | 模型请求 |
| --- | --- | --- |
| OpenAI GPT‑6.2 Astra / Sol，Responses | 默认、低、中、高、很高、最高 | 显式档位写入 `reasoning.effort`，依次为 `low`、`medium`、`high`、`xhigh`、`max`。这两个型号拒绝 `none`。 [OpenAI 强度协议](https://developers.openai.com/api/docs/guides/reasoning#reasoning-effort) · [FreeHand 请求构造](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L304-L319) |
| OpenAI GPT‑6 Luna 等支持关闭的型号，Responses | 默认、该型号支持的档位及关闭 | 关闭发送 `reasoning.effort: "none"`。 [GPT‑6 Luna 模型说明](https://developers.openai.com/api/docs/models/gpt-6-luna) |
| DeepSeek V4 Pro / Flash，Chat Completions | 默认、关闭、低、高、最高 | 关闭发送 `thinking.type: "disabled"`。显式开启发送 `thinking.type: "enabled"`，以及顶层 `reasoning_effort` 的 `low`、`high` 或 `max`。官方默认是高。上游把 `medium`、`high`、`xhigh` 映射到同一个高档，页面只给一个「高」。 [DeepSeek 强度协议](https://api-docs.deepseek.com/guides/thinking_mode/#thinking-mode-toggle-and-effort-control) · [FreeHand 字段映射](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L672-L686) |

当轮改向沿用原轮模型和强度，工具续接也沿用该快照。排队发送在提交时保存档位，打断后发送用本次新选的档位。待发项转成当轮改向时，界面提示将沿用目标轮的模型和强度。每个事项可单独设置下一轮的强度，后续事件唤醒使用该事项的设置。修改甲的设置只影响甲的新轮，已排队或已运行的轮次按各自快照执行。Superagent 在创建独立会话时写入角色配置，Hermes 按子 Agent 自己的配置解析强度。 [Superagent 角色初始化](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/role-models.ts#L14-L43) · [Hermes 子 Agent 强度](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/agent/subagents/config.py#L561-L586)

#### 思考、工具和正文怎样展示

- **按真实事件显示。** 发出请求后先显示「等待模型」。收到原生推理信号后出现可展开的「正在思考」，工具运行与正文各自显示。一次轮次可以在工具前后出现多段思考。模型未提供信号时沿用已知状态。DeepSeek Harness 把推理和正文解析成独立事件，LinkMind 在现有模型流和 SSE 上采用相同的区分。 [Harness 流事件转换](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/llm/llm-deepseek/src/translate.ts#L46-L79)
- **按提供方接收可读内容。** OpenAI 在模型支持时请求 `reasoning.summary: "auto"`，用摘要分段和增量事件构建思考区。DeepSeek 将 `reasoning_content` 与正文分开接收。取用内容需符合当前会话和资料的可见范围，不能确认可见性时，页面展示已确认的思考阶段和工具进度。原生推理续接字段由同一提供方的适配器持有。用户可见的思考区独立于正文、搜索和引用，常规日志保持脱敏。 [OpenAI 摘要流](https://developers.openai.com/api/reference/resources/responses/streaming-events#response-reasoning-summary-text-delta) · [FreeHand 分流](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L1023-L1038) · [OpenClaw 可见性](https://docs.openclaw.ai/tools/thinking#reasoning-visibility-reasoning)
- **按调用归属恢复。** 用轮次、模型调用和内容块关联展示事件。刷新或切回会话时，现有 SSE 游标与快照共同恢复可见进度，历史记录接管实时预览并去重。改向或停止时标记已显示的旧片段，丢弃旧调用迟到的片段。没有正文时仍可准确结束轮次，停止时只有已渲染的正文可以成为续聊前缀，已核验的工具结果按原回执保留。事项卡片仅订阅自己的 Worker。 [OpenClaw 预览交接](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/ui/src/pages/chat/chat-reasoning.ts#L37-L72) · [OpenClaw 可见性回放](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/ui/src/e2e/chat-reasoning-visibility.e2e.test.ts#L11-L112)

#### 思考期间三种消息怎样投递

| 操作 | 行为与实现 |
| --- | --- |
| 当轮改向 | 先确认已收到，等实际后继模型请求包含新消息后显示「已进入模型请求」。在支持原生改向的 OpenAI 路由上移植 FreeHand 的 `response.steer`，用业务消息 ID 关联当前响应、上游确认和后继响应。上游 `accepted` 只表示进入改向队列。上游以 `pending` 要求补齐工具结果或审批时，按协议续接已有结果。连接中断且上游是否已接收不明时，保留待确认状态。确认上游未接收或路由不支持原生改向时，可用现有 HTTP/SSE 在原 `turnId` 中重建请求。DeepSeek Chat 沿用该 HTTP/SSE 路径，已派发的工具先结算并只回填一次。 [FreeHand 改向源码](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L388-L448) · [FreeHand 流式改向测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_steering.py#L27-L56) · [OpenAI 改向协议](https://developers.openai.com/api/docs/guides/steering) |
| 排队发送 | 当前思考、工具和正文照常运行。待发项显示顺序和强度，支持编辑、移位、撤回或转为当轮改向。转移前核对目标轮、队列版本和该消息仍未领取，在同一事务中按原消息 ID 变更归属。 [Harness 领取源码](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/inbox.ts#L195-L207) · [编辑及转改向测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/api/session-controller/tests/commands-queue-attachment.host.spec.ts#L168-L230) |
| 打断后发送 | 精确停止指定旧轮并登记一个独立后继，先保留已显示的正文和可核验回执。重复提交保持原结果，其他待发项按现有队列规则处理。纯思考时即使没有正文也能立即提交停止，后继等旧执行释放领取权；其他事项继续运行。 [OpenClaw 取消前取可见前缀](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/chat-abort.ts#L369-L429) · [Harness 取消与唤醒测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/tests/cancel.spec.ts#L1043-L1081) |

验收从正常页面卡在「已开始思考、正文仍为空」时发起操作。回放需验证页面反馈、实际档位、轮次归属、请求次数、工具回执和最终回答。高强度可能在正文出现前用尽输出额度，页面应显示具体限制，预算根据两家实测校准。 [实施与验收](02-conversation-implementation.md#思考强度思考展示与在途交互)

## 3 双模型如何共用历史并完成工具往返

用户在发送前选择具体模型。常规配置提供 OpenAI 账号可访问的全部 GPT‑6 及以后型号，以及 DeepSeek Pro、Flash。页面说明允许的对话内容会发给所选云服务。轮内所有子请求固定到同一提供方及模型。下一轮才切换，用产品侧可见消息和工具事实重新组装输入。厂商 response ID、思考字段和工具协议片段留在原适配器内。记录每次请求的耗时、结束原因和可得用量，缺失用量标为未知。缺 Key、限流或超时由原轮次展示原因，禁止自动跨厂商重跑。

下表依据提供方公开的请求协议与示例描述线上字段。Java 适配器能否保留这些字段，须另做联调。

| 协议 | 适配器必须保真的数据 |
| --- | --- |
| OpenAI Responses | 汇集函数调用项及完整参数，按 call_id 生成 function_call_output；保留原模型续接所需的输出项。[官方调用示例](https://developers.openai.com/api/docs/guides/function-calling) |
| DeepSeek Chat | 按工具调用位置拼接分片，保留原 assistant 工具消息，逐项追加具有匹配 tool_call_id 的 tool 消息。启用思考模式时按协议回传原 assistant 消息要求的 reasoning_content。[工具配对](https://api-docs.deepseek.com/guides/tool_calls/) · [思考模式](https://api-docs.deepseek.com/guides/thinking_mode/) |

**源码与复用。** DeepSeek Harness 在流测试中把 read 的 JSON 参数拆成两段，组装后逐项断言调用 ID、参数全文、usage 事件先于 finish，以及结束原因为 tool-calls。另一个用例只返回左花括号就因 max_tokens 结束；最终消息和续接记录都移除这项不完整调用，保留先前的思考签名。可移植这些断言；其测试事件格式不能直接充当 DeepSeek Chat 线上样本。Java 侧先评估 Spring AI 底层模型接口，关闭框架自动工具执行。字段保真度需按所选版本和具体模型测定。[流式断言](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/llm/llm-deepseek/tests/stream.spec.ts#L15-L34) · [截断测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/llm/llm-deepseek/tests/stream.spec.ts#L59-L68)

**完成标准。** 两家分别用合成对话跑一次文本流和一次测试工具往返，检查实际请求、调用 ID 配对、最终文本和用量可得性。生成中切换选项不改变在途请求。下一轮的新提供方只收到同一会话允许使用的历史，另开会话时上轮内容消失。

### 3.1 历史太长时怎样组装和压缩上下文

用户先交代“拟一份通知，先给我看”，几十轮后把开会时间从三点改成四点，又说“沿用刚才的安排”。希望助手保留草稿限制、采用四点，并能区分查到的会议室和仍未确认的事项。上下文压缩（compaction）改变下一次模型调用读到的工作材料。用户在页面向上翻阅时仍能看到原消息和中断标记。

| 参照 | 实际能核实的机制 | 对 LinkMind 的意义 |
| --- | --- | --- |
| OpenAI Dots、ChatGPT | Dots 公开描述了在对话间持续推进受托事项的体验。ChatGPT 官方说明单个长会话可能达到长度上限。本次查到的产品资料没有披露两者内部的摘要格式、切分算法或触发比例。[Dots](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [ChatGPT 长会话限制](https://help.openai.com/en/articles/20001639-why-does-chatgpt-say-context-window-full-or-chat-memory-full) | 用“工作能否接续”验收。阈值和摘要策略由本项目验证。 |
| FreeHand | 此检出版本的自动摘要默认关闭。启用后按 token 预算挑保留的近期原文，追踪尚未配对的调用，只在安全位置切分。旧摘要和更早内容可生成滚动摘要。摘要调用禁用工具；遇到失败、替换后没有缩小或历史已被修改，保留原上下文。成功才归档原文并替换工作历史。[配置与独立摘要请求](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/compaction.py#L13-L46) · [切分](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/compaction.py#L175-L208) · [验证与发布](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1389-L1479) | 借鉴安全切分、完整保留近期原文和有条件发布。 |
| DeepSeek Harness | compaction-basic 插件按目标模型估算压力，达到阈值后选择安全区间，摘要后重新计量，尝试次数有上限；切换模型也有容量检查。这是 Harness 插件源码，不代表 DeepSeek 云端的默认行为。[换模型检查](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/compaction/compaction-basic/src/index.ts#L192-L225) · [测量、重试与停止](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/compaction/compaction-basic/src/index.ts#L345-L400) | 每次请求按当轮实际模型重新估算，换到小窗口时也走同一流程。 |
| Superagent 研究原型 | 随仓配置同时装入 Harness 的基本压缩、手动 compact 和工具结果裁剪插件。工具结果裁剪设置为 8192 字符阈值、保留头部 4096 和尾部 1024；这些是单个结果的字符参数。另一路 worker 输入超过长度限制时带上可定位原文的资源引用。[插件配置](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/cordis.patch.yml#L79-L95) · [输入预览与原文定位](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L329-L343) | 单条过大结果可以先提供带出处的预览，历史整体是否要压缩仍按目标模型的 token 预算判断。 |
| 托管 API | OpenAI Responses 可按阈值自动生成不透明的加密压缩项，也提供独立压缩入口。Claude API 可由服务端把早期轮次摘要化，支持按需或阈值触发。[OpenAI Responses](https://developers.openai.com/api/docs/guides/compaction) · [Claude API](https://platform.claude.com/docs/en/build-with-claude/compaction) | 同厂商续接有现成协议。双提供方之间需要能独立重建的产品侧上下文。 |

**LinkMind 首版方案。** 每次模型调用都先组装一次，包括工具执行后的续接。输入预算取目标模型上下文窗口扣除预留输出和估算余量；系统指令、工具声明及协议开销也计入。阈值和预留量按模型配置，用实际用量校准。实现和双模型回放见[第 6 步验收](02-conversation-implementation.md#第-6-步验收记录)。

**上游上下文默认值。** DSH 的 compaction-basic 在装载时默认开启，thresholdRatio=0.80、retainRatio=0.16、headroomTokens=65536，摘要输出 maxTokens 默认继承 headroomTokens，压力压缩额外重试和实际超窗恢复次数均为 1。它先扣除模型输出预留，再扣 headroom，并取比例阈值与剩余容量的较小者；近期保留量按扣除输出后的容量计算。FreeHand 的可选压缩默认关闭，固定阈值未设，启用时默认 reserve_tokens=16384、keep_recent_tokens=20000；有窗口时取窗口减预留，并受显式阈值约束。Superagent 在两个配置组都装入 DSH 压缩插件，未在这两处覆写压缩比例；8192/4096/1024 是工具结果裁剪的字符阈值、头部和尾部长度。实际依赖版本的默认值须随版本核对。[DSH 默认解析](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/compaction/compaction-basic/src/config.ts#L19-L24) · [缺省回退与自动开关](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/compaction/compaction-basic/src/config.ts#L74-L109) · [容量换算](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/compaction/compaction-basic/src/config.ts#L175-L214) · [FreeHand 默认值](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/compaction.py#L13-L16) · [FreeHand 阈值函数](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/compaction.py#L90-L105) · [Superagent 第一组](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/cordis.patch.yml#L79-L95) · [第二组](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/cordis.patch.yml#L177-L193)

**首版上下文配置。** 沿用 DSH 的比例、自动压缩与有界重试；为兼容不同窗口，LinkMind 把额外余量缩为 2048 token，普通输出和摘要输出分别设置。以下为可直接使用的初值，界面按“提供方＋模型 ID”保存覆盖，优先级同第 2.1 题；新执行固定配置。

| 配置项 | 环境变量 | 内置默认 | 用户界面可选 |
| --- | --- | ---: | --- |
| 自动压缩 | LINKMIND_AUTO_COMPACT | true | 开／关；关闭后实际超窗则保留历史并结束请求 |
| 触发阈值占模型窗口比例 | LINKMIND_COMPACT_THRESHOLD_PERCENT | 80%（环境值 80） | 50–95%，整数 |
| 近期原文占可用消息预算比例 | LINKMIND_COMPACT_RETAIN_PERCENT | 16%（环境值 16） | 5–40%，整数 |
| 每次普通请求输出预留与输出上限 | LINKMIND_OUTPUT_TOKENS | 16384 | 256–32768 token |
| 压缩提前量（估算及协议余量） | LINKMIND_CONTEXT_HEADROOM_TOKENS | 2048 | 256–16384 token |
| 每次摘要请求最大输出 | LINKMIND_SUMMARY_TOKENS | 2048 | 256–8192 token |
| 压力压缩额外尝试／提供方报超窗后重组 | LINKMIND_COMPACT_RETRIES / LINKMIND_OVERFLOW_RETRIES | 1 / 1 | 各 0–1 次，均受执行剩余时间限制 |

**按模型换算。** W 为适配器确认的具体模型窗口，模型最大输出和 W 由服务端模型配置提供并在界面只读展示；缺失则在启用该模型前提示补齐。取普通或摘要请求实际输出上限 O（配置与模型最大输出取小），消息预算 M=W−O。自动压缩触发点 T=floor(min(W×阈值比例, M−提前量))，近期原文目标 K=floor(M×保留比例)；完整输入估算计入工具和系统指令。配置必须满足 0<K<T，摘要请求也须能装入自身输入与输出，界面展示有效 token 数，组合无效时提示调整。例：W=131072、普通输出 4096 时，按默认配置 T=104857、K=20316。达到 T 即尝试压缩，尾部切分仍遵守工具配对。关闭自动压缩时仅检查硬窗口与输出预留。

**配置验收。** 空配置断言上述默认值；用环境变量及 UI 依次覆盖、重置并比较下一轮实际参数。对百分比边界、非法组合、较小模型窗口、达到 T 前后各一个 token 分别回放；同时核对执行中的 turnId 保持旧快照。

```mermaid
flowchart TD
  A[按会话归属和截止序号读取历史] --> B[组装指令、历史、当前消息和本步工具]
  B --> C{目标模型输入预算足够吗}
  C -->|足够| D[按角色和时间顺序发送]
  C -->|不足| E[保留近期原文与当前工具往返，选择更早的完整区间]
  E --> F[独立无工具调用生成摘要]
  F --> G{来源仍有效且重算后能装下吗}
  G -->|是| H[以摘要替代请求中的旧区间]
  H --> D
  G -->|否| I[保留历史，按原因结束或重新组装]
```

1. **固定输入。** 以每一次模型请求为单位固定输入截止序号，组装此前可见历史、本轮消息、工具提议与对应回执，再按接收顺序纳入本步新跟进。每条消息在同一请求中只出现一次；此前提及的内容可以随历史再次出现。保留各自角色、停在哪段、工具调用与结果的关联。最近原文按预算从后往前选，发送时按时间正序。用户点停止留下的片段按第 4 题读取。
2. **压缩安全区间。** 保留当前用户原话、当前步骤以及仍待回填的调用。工具调用与同批结果作为一组处理。选择较早且已闭合的连续区间交给摘要模型；已有摘要可与新增旧区间合并。摘要输入本身也要能装入窗口，必要时分段处理。若将来的工具支持按权限读回完整结果，可回填带调用 ID、明确省略标记和原文引用的预览；调用与回执的协议配对仍须完整。验收时把关键事实放在被省略的中段，只有实际读回后才能据此作答。本期没有读回能力时，单条当前输入或不可拆回执本身超限就报告原因。
3. **保存可追溯的摘要。** 用当轮已选且获准的提供方发起无工具的摘要请求，记录会话、覆盖序号、来源版本、模型及用量。摘要说明目标、现行约束、已被纠正的信息、已核实结果及待办，注明它是历史资料。身份、权限、执行状态与回执继续从可信记录读取。涉及精确引文时按服务端生成的短引用定位原文，回查限于当前摘要的有效来源。摘要仅在当前会话范围内使用。
4. **发布与降级。** 生成后核对来源版本和当前可见范围，重新计量完整请求。取消、摘要为空、没有缩小或来源已变时丢弃候选；旧快照可用且能装下才继续。来源有变先重读。提供方实际报超窗时允许一次有界重组，仍超限则说明原因并保留会话。换提供方时重新检查可发送范围和窗口，使用获准的产品侧摘要及原文，厂商私有压缩项留在原提供方。摘要请求单列计量，纳入本轮时间和调用预算。

**源码与复用。** FreeHand 的假服务收到两次请求：摘要请求无工具，续聊请求恢复工具。测试核对末条消息与原文相等，归档包含全部原始条目。另一个测试在摘要期间改写 transcript，断言新文本保留且没有发布归档。连续超窗用例记录“普通调用、摘要、普通调用”的顺序，第二次仍超限便以 context_full 结束。并行用例构造两项调用和两份结果，断言保留区含两组内容，未配对调用数为零。LinkMind 可复用这些输入和断言。数据库中的原消息、版本检查以及跨提供方可见性由 LinkMind 实现。[尾部与阈值测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_compaction.py#L43-L106) · [并发修改与超窗恢复](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_compaction.py#L206-L253) · [并行回执](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_compaction.py#L322-L335)

**完成标准。** 用同一组合成对话跑两遍。一遍在充足预算下直接发送；另一遍降低测试预算，强制经历两次滚动压缩，再切换提供方。检查每份实际请求中各用户消息各出现一次，纠正后的步骤采用四点，草稿限制仍有效，工具调用与回执完整配对；最终答复与真实回执一致，刷新后原历史仍可逐条读回。在摘要生成期间改变来源版本、注入超时或让单条输入超限，分别验证旧摘要未发布、调用次数有界、原文仍可读。模拟回放验证时序；摘要是否遗失纠正、约束或未决事项须由两家真实模型回放验证。

## 4 停止、断线或进程退出后怎样续聊

**已定体验。** 点停止时已显示的半句话可以继续修改，刷新和切换模型后仍然有效。建议服务端给文本事件连续编号，先保存再推送。页面点停止时冻结显示，把最后已渲染序号随 cancel 提交。服务端校验序号属于此轮，从自己的记录重建该前缀，将文本和“已停止”状态原子保存，然后中止上游请求。用户不能通过 cancel 改写历史。晚到分片不能覆盖终态。若完成事务先提交，页面按已完成快照收敛。

```mermaid
sequenceDiagram
  participant U as 对话页
  participant R as 轮次执行器
  participant D as 对话记录
  participant M as 当轮模型适配器
  M-->>R: 第一步提出三点查询
  U->>R: 同一执行收到改四点、只展示
  R->>D: 记录两条独立消息和迟到的三点查询回执
  R->>M: 第二步携带跟进及原查询结果
  M-->>R: 提议查询四点
  R->>D: 保存四点的实际工具回执
  R->>M: 按调用 ID 回填四点结果
  M-->>R: 返回文本增量
  R->>D: 保存带序号的文本
  R-->>U: 推送文本
  U->>R: 点击停止，最后已显示第 8 段
  R->>D: 条件更新运行中的轮次
  alt 停止先提交
    D-->>R: 已保存前 8 段和停止状态
    R->>M: 中止在途请求
    R-->>U: 返回已停止快照
  else 正常完成先提交
    D-->>R: 读取已完成的回复
    R-->>U: 返回已完成快照
  end
  U->>R: 刷新后换模型，要求改短上一段
  R->>D: 读取可见文本块、中断状态与允许发送的工具事实
  R->>R: 用新提供方组装下一轮请求
```

停止作用于指定 turnId 及其后续步骤。以执行内事件序号还原屏幕上的文本块，保留已取得的工具回执。已收到但尚未纳入模型请求的本轮消息仍可在历史中查看，标明本次未处理；停止不会为它们自动开启另一轮。已排队的其他 turnId 仍按其归属处理。停止后出现的真实外部回执只更新操作记录，不能重新开启生成。换模型时从产品侧记录取当前仍获准发送的工具事实；例如 B 室已查到但助手只说了半句，新模型仍可回答“查到了哪间”。DeepSeek Harness 保存消息时记录 turn、step 和流，执行工具时传入同一步骤和取消信号；LinkMind 另行保存可跨提供方引用的工具事实并校验可见范围。[步骤记录与工具取消信号](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L548-L575)

断线只影响订阅。重连先读快照，忽略重复序号，发现缺口时补读。后端重启后可领取尚未开始的轮次；已开始且失去执行者的轮次标为中断，保留已保存内容，避免自动重复发起结果未知的调用。未来有外部动作时，其回执和撤回由动作模块单独管理。如果外部发送已发起、进程却在保存回执前退出，记录结果未知，按操作 ID 核对，禁止自动重发。

Superagent 的发件箱在同一事务中记录消息和待发送工作，交付时只处理 pending 记录，先检查渠道和前序待发消息，然后调用 sources.send。返回 waiting 时延后处理，gone 时记录渠道已失效，其余成功路径写入 sent。这能防止重复入队，但外部已接收、本地尚未保存结果的窗口依然存在。此机制也不能证明同批多个工具调用在取消后全部完成。LinkMind 验收应单独模拟 A 已返回、B 尚未启动就取消：保留 A 的真实回执，B 的执行次数为零；若 B 已发起但缺少回执，记录未知并停止自动重放。首版可用只读测试工具注入上述时序，无需实现发件箱。[入队事务与发送后的状态更新](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/outbox.ts#L26-L50)

**源码与复用。** OpenClaw 的 abortChatRunById 先核对活动实例的 protocolRunId 和注册状态，再预留终态事件。captureChatRunAbortPresentation 用 runId 读取缓冲，把已有文本装入 assistant 消息，避免同步取消监听器先清空缓冲。这支持“先截取、再取消”的顺序。它取得服务端缓冲，LinkMind 另需前端渲染序号才能处理已发送但尚未显示的字符。[截取部分回复](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/chat-abort.ts#L369-L389) · [按轮取消入口](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/chat-abort.ts#L391-L435)

**完成标准。** 人为延迟最后一个分片，在它显示前点停止。刷新后逐字比较可见片段，再检查下一轮请求包含同一片段及中断标记。重复取消、完成与取消竞争时只有一个终态。模拟上游已停止但部分回复保存失败时，页面报告保存失败，刷新后以实际持久记录为准。OpenClaw 的测试主动让生产者收尾失败，检查部分回复保存操作返回警告、广播带原 runId 和 aborted-partial-persistence-failed，且读回的历史与停止前相同。[OpenClaw 保存失败测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/server-methods/chat-aborted-partial.test.ts#L115-L138) 单独断开 SSE 不增加模型调用，杀掉执行进程后页面最终显示中断原因。

**补充验收：两页同时看同一轮。** 建议将停止操作的来源页、turnId 和该页最后渲染序号关联；尚无可见文本允许提交空前缀。用两页分别显示第 8 和第 12 段，在较慢页停止。若停止先提交，两页最终显示同一已保存的 8 段；另一页晚到的取消只能读回该终态。若在提交前断网，页面保留冻结前缀并显示“停止尚未确认”，恢复连接后以原参数重试。单纯关闭页面仍允许后台继续。事件重连按快照游标补发其后已提交的事件，再接实时流；刻意在取快照与订阅之间完成整轮，断言末段和终态均可读到且模型请求数不变。

### 4.1 用户怎样接手、修正和找回工作

以下是对标形成的设计建议与待执行验收。Dots 的 Activity 让用户看到事项进度及需要自己决定的问题；ChatGPT 支持找回聊天、查看编辑前的版本及从早先回答继续；Claude 支持选中产物中的文字提出修改。这些官方资料描述界面行为。下表中的实现依据来自独立开源项目，Java 侧负责身份、事务、可见范围和页面交付。[Dots 的任务进度](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [ChatGPT 历史与版本](https://help.openai.com/en/articles/10056348-finding-your-chats-projects-and-files-in-chatgpt) · [ChatGPT 恢复操作](https://help.openai.com/en/articles/7996703-troubleshooting-chatgpt-error-messages) · [Claude 局部修改](https://support.claude.com/en/articles/17153992-what-are-artifacts-and-how-do-i-use-them)

**持续助手。** 用户离开后，事项可以等待事件或等待本人决定。重新打开主会话，应能沿同一事项找到接单、提问和结果。

第 7 步采用 Superagent 的双角色分工。主助手负责日常对话、受理新委托及判断无明确归属的跟进。每个 workId 绑定一个内部 Worker 会话，负责已授权的执行、问人、等待和交付。两类会话使用相同 Java 执行器，模型可相同。明确指向问题或事项的答复经过权限与版本校验后直达 Worker，授权事件同理。Worker 进展、问答与结果依托 PostgreSQL 持久化，原主会话只读取受众可见的投影。人等待期间不占运行槽，普通聊天只走自己的会话。[主助手与 Worker](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/docs/007-architecture.md#L197-L215) · [投递归属](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/docs/003-execution.md#L108-L114)

| 用户问题 | 源码与复用 | LinkMind 设计与完成标准 |
| --- | --- | --- |
| 怎样知道已接单？ | Superagent 的 create 接收结构化 accept 结果，保存 ticket 后才发 acknowledgement 并启动 assignment。[接单顺序](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/tickets.ts#L34-L55) | 持续助手声明接单和管理事项的内部工具。模型提议目标和等待条件，后端用可信身份核验并按调用 ID 幂等保存，再把 workId 交回。只在持久化成功时显示接单状态。分别回放写入失败、提交响应丢失和普通聊天零工具，核对记录数为零、一、零。 |
| 离开后去哪看结果？ | Superagent 按阶段列事项；outbox 在同一事务记录消息和交付工作，重复消息 ID 不入队。[事项视图](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/views/tickets.ts#L35-L50) · [去重交付](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/outbox.ts#L26-L50) | 本地交付可直接将结果消息与事项进度同事务写入原对话，按事项和结果事件去重，主会话独立定期读取可见的事项投影。离线时投递同一事件两次，重开后能从事项看到唯一结果、来源回执和结束状态。 |
| 隔天回答助手的问题还能接上吗？ | addInput 保存输入；等待人答复时暂扣自动输入，活动 assignment 则可接收跟进。[等待分支](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/tickets.ts#L231-L245) | 将待答问题、问题版本和 workId 一起保存。授权事件先到时记录事件。重启后用户在原对话回复“用下午四点”，复核事项和事件仍有效后只推进一次；若该时段已经失效，说明变化并重新询问。 |
| 同时委托两件事，怎样只改其中之一？ | handBack 记录交回原因，最后一个负责事项交回后才重新送评。[归属交回](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/part.ts#L37-L48) | 向模型提供本人可见的活动事项及当前回复所指对象，由模型选择目标或澄清。后端校验 workId、归属和版本。并行找房间、整理聚餐名单，说“聚餐先停”后分别投递事件，仅找房间继续；去掉区分线索后说“那个先停”，澄清前两个事项均保留。 |

**后续考虑：Codex 式选择题交互。** Codex 允许模型在工具调用中根据对话填写题干和候选项，客户端展示并将用户选择交回模型。LinkMind 后续再评估是否提供这种控件。本期以原对话的自由文本问答完成等待与恢复验收。[Codex 提问协议](https://github.com/openai/codex/blob/main/codex-rs/protocol/src/request_user_input.rs) · [工具调用与答案回传](https://github.com/openai/codex/blob/main/codex-rs/core/src/tools/handlers/request_user_input.rs#L49-L93)

**普通聊天。** 传输重试、恢复中断和回到旧答案修改会生成不同的历史。用户应能辨认自己正沿哪一份材料继续。

| 用户问题 | 源码与复用 | LinkMind 设计与完成标准 |
| --- | --- | --- |
| 回复中断，如何继续？ | DSH 用 turn、step 和重试事件还原尝试状态；第 4 题提供按调用 ID 保存回执的边界。[重试展示](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/client/ui-chat/src/client/conversation-nodes/retry.ts#L16-L50) | 请求丢失沿用客户端 ID；主动恢复创建关联旧轮的新尝试。先读已保存文本和回执，已有成功结果可直接用于续写；结果未知的动作保留待核对。让查询成功后答案断流，点击恢复两次，断言一个恢复尝试、一份完整答案、工具总执行一次。 |
| 怎样编辑旧问题或重新生成？ | buildForkSeed 取到指定事件的闭区间，为继承段增加边界并闭合未结束的步骤。[分支构造](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/session/src/fork.ts#L10-L29) | 编辑从原问题之前分支并追加新版问题；重新生成从原回答实际消费的输入和证据分支，保留 in-flight 跟进。保存来源会话及切点，原答案可读。后续旧消息和旧摘要不能进入新路径，已经发生的外部动作仍可从原操作记录核对。改第三轮问题后分别续问两条路径，核对请求、原历史和操作执行次数。 |
| 只记得正文，能找回聊天吗？ | Hermes 的消息搜索支持会话范围、角色、分页和排序。[检索入口](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/persistence/conversation/search.py#L109-L119) | 在本人可见会话内匹配标题或正文，按会话合并命中并返回定位片段；先限制归属再分页。以相同关键词造两用户数据，搜“聚餐预算”只返回本人结果，打开可续聊。建议归档后可搜、删除后不可搜；删除仍有关联委托的对话前，明确展示事项是否继续及结果去向，具体删除策略待产品确认。 |
| “改这段”指哪个版本？ | DSH 用附件版本、提供方 fileId 和消息内位置关联一次图片引用。文字选区和产物版本由 LinkMind 补充。[请求引用](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/llm/llm-deepseek/src/request-files.ts#L9-L34) | 首先支持引用已保存文本，提交来源消息、修订和选区，后端检查范围及可见性，从原文还原。相同句子分布在两段时只改所选处；来源已换版则保留草稿并要求重选。附件或独立产物启用时沿用对象版本契约，另验文件读取和权限。 |

**用户看到的状态与回答质量。**

| 用户问题 | 源码与复用 | LinkMind 设计与完成标准 |
| --- | --- | --- |
| 现在正在做什么？ | DSH 保存模型步骤并按完整调用执行工具；Superagent 从持久事项派生阶段。[执行边界](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L548-L585) · [事项阶段](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/views/tickets.ts#L35-L50) | 已收到取自消息提交，正在查询取自工具派发，等你决定取自持久化问题，中断取自执行终态。仅输出“我来查”时不展示已开始查询；在每个状态刷新，恢复相同状态和可用操作。 |
| 压缩后会串事或编造引文吗？ | Hermes 的 run_policy 保留原输入，压缩后用同一组题考查，并可单独评估读回原文的效果。[对照回放](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/evals/compaction/runner.py#L330-L369) | 在第 3.1 题加入两个近似事项、明确推翻的旧事实和逐字引文。为每题保存预期事实、所属事项及原文位置。两家模型分别跑未压缩、压缩和换模型路径；逐项判分。引文必须与可访问原文一致，无法取到时应说明。 |
| 普通短问和慢工具分别要等多久？ | DSH 的统计测试分别构造块开始和首个文本增量，另覆盖空流与推理片段。[时序夹具](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/experimental/client-ui-stats/tests/stats-fold.client.spec.ts#L205-L210) · [首事件断言](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/experimental/client-ui-stats/tests/stats-fold.client.spec.ts#L575-L597) | 浏览器用同一单调时钟记录点击发送至确认、首次可见正文或真实工具进度，以及点击停止至冻结的耗时；服务端另计排队、模型及工具耗时。短问、慢工具分开回放，记录模型、样本数和分位数。注入空首包与延迟渲染，确认两者都不会提前记为用户看见答案。阈值待实测。 |
| 换模型后还能使用哪些材料？ | DSH 在请求中区分附件版本和提供方文件 ID，并识别文件解析失败。[提供方文件解析](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/llm/llm-deepseek/src/request-files.ts#L9-L45) | 按新模型能力、材料版本和授权重建请求。发送前已知不支持时，指出具体材料，保留输入供改选模型或补文字；运行时遭拒则保留原轮失败原因。用必需材料分别制造允许、能力不支持、撤权三种情况；查实际请求，旧厂商文件 ID 和未授权内容出现次数为零。 |

#### 十二项中需要由 LinkMind 落实的契约

以下细化第 4.1 题同名场景，作为实现建议和验收输入。上游测试可借鉴的部分包括固定分支前缀、附件的不可变标识和限制消息搜索范围；授权、并发写入及页面反馈仍须在 LinkMind 的正常入口验证。[DSH 分支等待父批写入的测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/session/session-persistence-sqlite/tests/normal-fork-concurrency-validation.spec.ts#L76-L95) · [DSH 附件引用类型](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/attachment/attachment/src/types.ts#L9-L45) · [Hermes 搜索执行入口](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/persistence/sqlite/conversation/_store/search.py#L689-L710)

| 场景 | 实现约定与反例验收 |
| --- | --- |
| 接单 | 以 turnId 与调用 ID 定位提议，保存参数摘要、workId 和接单回执；同键同参返回原回执，同键异参报冲突。提交后、返回模型前杀进程，再读历史仍有一项接单。若模型文本提前声称“已接单”而结构化提议未成功，页面显示服务端确认的实际状态，并将失败结果交回模型纠正。 |
| 结果交付 | 处理事件的唯一键包含来源、来源事件 ID 和 workId。领取时及写入可见结果时分别核验事项版本、目标会话和受众。撤回抢先则停止后续工作；已发生的外部效果仍按回执记录。提交结果后、推送前杀进程，刷新能读到同一 messageId；旧受众被移除时不能读到片段。 |
| 等人决定 | 普通追问按第 1.1 题收尾。持续事项需要等待时，由模型提交带 workId 和问题文本的等待提议。后端核验作用域，原子写入待答问题及其可见消息。用户在原对话用文字回答。回答按问题 ID、版本和待答状态条件更新，成功者才能创建后继执行。两个页面针对同一版问题同时提交不同文字答复，仅一次生效；迟到页展示已采纳的答复。暂存的事件随后按来源顺序复核，每条只消费一次。 |
| 修改多件事 | 点击某一事项答复时携带目标引用；直接输入时由模型结合可见上下文判断。无论来源均复核所有者和预期版本。用上一版卡片撤回刚被修改的委托，应返回当前版本并保留用户输入，不能误撤另一件。 |
| 失败恢复 | 恢复请求携带原 turnId 和客户端操作 ID；事务校验原轮可恢复、归属正确，再关联新轮。对同一中断轮仅允许一个直接恢复后继，两页双击也返回同一后继。后继再中断可从后继恢复。重建请求从产品记录读已核实事实；模型即使换调用 ID，仍禁止重派结果未知的原动作。恢复时提供原操作 ID、状态和回执，模型结合最新要求决定续写、追问或提出新查询。派发层按原操作记录防重；同一工具仍可用于新目标或用户明确要求的重新查询。 |
| 编辑与重新生成 | 用持久事件序号确定分支切点；只接受已提交且当前可见的前缀。对多输入轮，“重新生成这条回答”从产生该回答的步骤已消费的输入及已核实事实重建，避免丢掉中途纠正；编辑某条跟进则截到该消息之前。继承历史只用于阅读，未派发提议、后台执行及 workId 的执行权不随分支复制。让父轮边追加边分支，比较两份请求和工具次数；分支不能再次启动原委托。 |
| 搜索与删除 | 普通会话初版可直接查权威消息表。按本人、可见性和删除状态过滤后匹配标题及正文，按最近命中时间、会话 ID 稳定排序再分页。空查询回历史列表。用中文短词、同时间命中、归档和删除造数，核对无重复且点击定位到可读消息。活动委托关联会话的删除策略仍待确认；在策略确定前仅验收普通无委托会话删除，不将整项记为通过。 |
| 精确选区 | 文本选择携带 messageId、修订、半开区间，偏移按原始字符串 UTF-16 码元计数。Markdown 渲染无法无损映射时提供原文选择。拒绝越界、截断代理对或版本不符；建议在新回复中给出改写并保留原文。使用 emoji、重复句和 Markdown 链接验证。附件 ID 要与当前会话可读记录关联，即使知道其他人的内容摘要也不可读取。 |
| 状态显示 | turn、work 和外部操作各保存自己的状态。事项等人时本轮可已完成；停止后的迟到回执只更新操作。页面用对象 ID 和持久版本合并，重复或旧事件不覆盖新状态。用逆序交付、刷新及断开 SSE 验证无需模型再总结即可显示正确状态。 |
| 压缩质量 | 在合成夹具写明甲事项“四点、只展示”、乙事项“三点、可起草”，另放一条有标点的逐字引文。每次交换名称和措辞。按事项、最新时间、动作限制、引文逐项记录实际答案；任一串项或杜撰即失败。原文授权撤回时同时排除含该段的旧摘要；检查两家实发请求和回答。 |
| 响应速度 | 同一浏览器、模型和夹具分别记录短问及慢工具的有效样本数、失败数、中位数和 P95；未出现正文记缺失并保留失败原因。可见进度和首个可见正文分别计时。测试端人为延迟渲染，断言首个可见正文耗时随之增长而服务端完成时间不变。采集正确性可独立通过，性能目标在取得真实基线后另定。 |
| 换模型 | 排队时保存选择及材料引用，真正派发前再次检查模型能力与现行授权。已知必需材料不可用时返回材料名称（限仍可见者）、原因及可选操作，目标提供方调用数为零；用户主动移除材料后才提交修改后的请求。分别在排队后撤权、派发后由厂商拒绝、可用材料正常发出三处注入故障或对照，核对失败阶段、保留的输入和两家各自调用次数。 |

## 5 怎样验收整个模块已经成型

**两项入口验收。** 普通聊天 A 写简历、B 写聚餐通知，切换、刷新并分别续问。核对列表归属、实际请求与消息流均对应原 conversationId，数据库新增事项为零。持续助手先接受受控委托，写入等待条件后结束本轮。关闭页面并重启后端，两次投递同一获准模拟事件，只产生一次处理和一份可查询的测试回执；换一条已撤回事项重跑，执行次数为零。该回放验证 Java 持久化和唤醒，不替代真实微信验收。

**一条用例跑到底。** 使用本机对话页、空会话和合成消息。联调环境另提供一个只读测试工具，按时间和容量返回本次回放临时生成的会议室名与席位数；该工具仅用于检验调用关联，生产环境不加载。

| 做什么 | 怎样算通过 |
| --- | --- |
| 选 OpenAI，发送“查三点能坐八人的会议室”，模拟提交响应丢失后重试 | 一条消息、一次执行、一次初始请求；测试工具扣住三点的查询结果 |
| 查询在途时发送“改四点”“先给我看”，再重试第一条纠正 | 页面显示三条消息，三个 messageId 对应同一 turnId。释放三点回执；下一步请求包含该回执和两条有序跟进。三点结果只与原查询关联 |
| 让四点查询先返回只有六人间的结果，再以确有八人间的数据重跑 | 前者说明没有符合条件的房间，后者展示符合条件的房间。两次均只展示且无预订；用模拟派发器另造旧预订提议，使纠正先于派发提交，断言执行次数为零 |
| 在八人间结果已返回、助手只显示半段时点停止，刷新后切到 DeepSeek 问“查到哪间？把刚才那段改短” | 旧执行只有一个停止终态，新执行有独立 turnId。新提供方收到允许使用的四点回执、停止前文本与中断标记，答复沿用正确房间；扣住的迟到文本没有追加 |
| 对调提供方并换措辞；分别控制跟进和正常完成的提交顺序 | 两家分别走真实工具往返。跟进先提交则原执行继续一步，完成先提交则新执行领取。重连不重复启动或遗漏跟进 |
| 在“先给我看”到达前让模拟外部动作先派发，然后分别注入成功回执和丢失回执 | 已派发动作显示成功或未知，与尚未派发的旧提议可区分；没有自动重放。此行只用模拟端检验顺序 |

另用零工具生产配置完成一次普通对话，核对一轮、一次模型请求、零次工具执行。

补做对照：新会话只发“把刚才那段改短”，检查请求没有前一会话的通知；在同一测试配置中改问“帮我润色‘请查询会议室’这句话”，检查工具调用为零。模拟缺 Key、限流、超时、截断工具参数、重复回执及进程中断，核对各题的终态与调用记录。仅在合成回放中核对载荷，常规日志不记录凭据或对话全文。

**源码与复用。** DeepSeek Harness 给流转换器输入只有开始与结束事件的空流，断言 EMPTY_RESPONSE；再移除正常文本流的最后一个事件，断言 STREAM_CLOSED，可沿用断言，在 LinkMind 增加持久化终态、页面提示及跨提供方调用数检查。[异常流测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/llm/llm-deepseek/tests/stream.spec.ts#L105-L108)

**模型自主决策验收。** 评审生产请求组装、工具筛选、调度代码和系统提示，确认均未按用户原话、关键词或正则选择意图、事项或工具，提示中也没有按 Demo 例句排列的决策树。卡片显式选中的对象、能力开关、权限、预算、操作回执和版本属于后端可依赖的结构化输入。未来记忆更新复用用户当前有效授权，模型提议不能扩大范围。

用两家真实模型做成对回放。同样说“那个先停”，分别给出明确指向一个事项的上文和两个均可能的事项，检查前者只影响目标、后者在消歧前不撤回任何事项。再固定上下文和权限，换成未出现在提示中的等义措辞。恢复时分别要求“用刚查到的结果写完”和“再查一下现在有没有空位”，核对旧回执与新查询的归属。按最终效果、授权和真实回执判定，允许不同表述与合理步骤；精确的协议调用顺序在固定模拟响应下断言。行为回放和代码审查分别留证。

**新增体验回放（待执行）。** 第 4.1 题按行保留页面结果、请求或持久记录。贯穿三条路径：离开后收到决定请求、次日答复并取得唯一结果；工具成功后断流并恢复；编辑旧问题后分别找回两版答案。模拟结果与双提供方真实回答分别记录。

**通过口径。** 第 4.1 题新增契约逐项标注建议、已采用或待定，验收分别记通过、失败、未验证。涉及待定产品策略时只记录已测分支。按第 1.1 题补跑同会话两条不同消息的先后顺序，并验证第 4 题中同批工具部分完成时的逐项记录。按第 2.1 题补跑预算耗尽和流静默场景，按第 3.1 题补跑长会话压缩与换模型对照，记录压缩前后输入估算、实际可得用量和遗漏的约束。模拟回放覆盖竞争和失败路径；真实模型分别留下提供方、模型 ID、请求次数、用量可得性、结果及工具回执。全部符合各题完成标准才通过。预期不成立记失败，缺少任一真实提供方记录记未验证。记忆与群消息无需参与本模块验收。

## 变更记录

- 2026-12-08：依据三个开源实现重写对话核心设计，明确模型决策、执行边界、中断续聊及双模型验收；记忆接入后置。
- 2026-12-08：合入已审核的 Runtime 设计，补充执行职责、工具定义变更校验、取消竞争时序及保存失败验收。
- 2026-12-08：整体体验对标 Dots；补入长历史组装、上下文压缩、双提供方续接及保真验收。
- 2026-12-08：核查 Superagent 原型，补充在途输入投递与去重、工具结果预览及部分完成验收；同会话排队为待确认建议。
- 2026-12-08：核实 Superagent 对运行中事项的跟进实际使用 steer，将 LinkMind 的待确认建议调整为下一模型步骤消费跟进。
- 2026-12-08：逐处注明参考实现的执行顺序、异常分支和测试断言，补上跟进归属的实现入口，区分公开协议与本项目验收。
- 2026-12-08：确认一次执行可消费多条用户消息；同步跟进与收尾排序、旧动作派发检查、停止后保留工具事实及端到端验收。
- 2026-12-08：对照 Dots 工作额度、FreeHand 执行预算和 DeepSeek Harness 工具并发，明确计量范围、到限反馈及边界验收。
- 2026-12-09：确认首版双入口共用 Java Runtime；按固定提交补入会话、执行、事项与重启恢复的移植依据。
- 2026-12-09：按三个检出版本核定执行与上下文预算初值、环境变量、界面范围和模型容量校验。
- 2026-12-09：补充十二项主流产品体验差距的固定版本源码、适配建议与待执行验收。
- 2026-12-09：复审并细化十二项实现契约，补入排队取消、多页停止和快照订阅竞争，修复源码链接。
- 2026-12-09：明确开放式待答问题、恢复时按操作防重及模型自主决策的代码审查与成对验收。
- 2026-12-09：将 Codex 式动态选择题记为后续考虑，本期按自由文本答复验收事项恢复。
- 2026-12-09：明确常规对话的模型选择范围，补记已实现的双模型流式工具往返和持久化回执入口。

**2026-12-09** 对齐第 5、6 步的实现与验收记录，补充摘要用短引用查阅原文的边界。

**2026-12-09** 加入 LinkMind 已实现的 Runtime 与 Superagent 公开原型的 Mermaid 架构对比图。

- 2026-12-09：确认第 7 步采用独立的主助手和逐事项 Worker 会话，第 8、9 步采用固定分支前缀、范围内检索和故障回放。

- 2026-12-09：主助手、逐事项 Worker 和普通聊天历史已落地，真实模型、故障注入与受控事件分别留证。[第 7–9 步验收记录](02-conversation-implementation.md#第-79-步验收记录)
- 2026-12-09：记录当轮改向、排队发送和打断后发送的产品目标。
- 2026-12-09：核查 FreeHand、DeepSeek Harness、Superagent 和 OpenClaw 的投递与取消源码，补充协议边界、可移植机制和验收建议。
- 2026-12-09 落地两种入口的三种在途发送方式，记录 HTTP/SSE 改向、版本化待发队列和原子停止后发送。
- 2026-12-09 核对 Dots 的持续工作、定向跟进和停止行为，补充委托事项的源码对应关系及 LinkMind 的实际覆盖。

- 2026-12-09 完成定向事项控制和 V9 状态迁移，记录暂停、输入领取及 Worker 回执的作用域。
- 2026-12-10 补充思考强度、思考展示与思考期间三种投递方式的产品契约，记录模型适配和可复用源码。V10 和 V11 已接通目录档位、可见思考流与 OpenAI 原生改向。

- 2026-12-10 补充本人发起、面向另一受众成稿的记忆接入契约。

- 2026-12-10 同步修订与历史片段两类记忆回填契约。
