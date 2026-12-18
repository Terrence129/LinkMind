架构记录 · 2026-12-13（新加坡时间） · 各节分别标明设计与实现范围

**建议：前后端分离，后端先做一个 Spring Boot 模块化单体。** 对话、记忆、模型和外部应用分别有清晰边界，但先只运行一个后端进程。以同一份本地状态支持 DeepSeek 和 OpenAI 切换，记忆先设计生命周期，不让 ChatGPT 导入或微信未决接口卡住核心开发。产品背景见[讨论与决策台账](https://chatgpt.com/space/page_73d01d0b266481919188a95f2723a109)。

# 范围和技术基线

**已定：** 前后端分离；持续助手和普通多会话两个入口共用一套 Java Runtime；Spring Boot 后端；PostgreSQL 数据库；MyBatis 系列持久层；主配置使用 application.properties；DeepSeek 和 OpenAI 首版都接、可切换；本机运行；记忆模块优先，导入格式与来源后定；普通微信群真实代回复是 Demo 必选；外部交互共用应用连接、事件、委托订阅和动作边界，微信是首个接入场景。

**建议：** Java 21、Spring Boot 4.2.x、Maven Wrapper；Spring MVC + SSE；本机 PostgreSQL 18、MyBatis、Flyway 版本化 SQL。本机已升级到 PostgreSQL 18，MyBatis 变体仍待确认。模型适配先试 Spring AI 2.1.x 的底层 ChatModel，不让它持有记忆或执行写工具。Spring 官方确认 [Spring AI 2.1 与 Spring Boot 4.2 的配对](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/)。开工后在目标 Mac 上验证数据库连接、依赖组合和模型流式工具行为，再锁版本。前端框架未定。

PostgreSQL 是 Demo 唯一目标库。记忆的来源、修订、可见范围和证据关系使用常规关系表；只有形状会变的平台附加字段考虑 [JSONB](https://www.postgresql.org/docs/18/datatype-json.html)。对话、记忆读写、导入回执、后台任务和协作来源统一通过各业务包里的 MyBatis Mapper 访问数据库。应用层管理事务与锁的顺序。数据源、Flyway 和 MyBatis 类型映射使用底层 JDBC。Maven 验证编译后的业务类只通过 Mapper 执行数据库访问，数据库集成测试可用独立 SQL 校验结果。本地开发、联调和集成测试共用现有的 PostgreSQL 数据库 `linkmind_demo`。数据库事务保持简短，模型和外部应用网络调用不放进事务。首版不引入 JPA、消息队列、Redis、向量库或微服务。

# 后端边界

| 模块 | 负责 | 不负责 |
| --- | --- | --- |
| conversation | 会话、输入、消息、分支和历史，持久化轮次与回执 | 持有模型 SDK 或决定业务工具的选择 |
| agent | 领取并推进轮次、组装请求、控制预算、取消、恢复和工具调度 | 引用具体业务工具、特定渠道协议或回放实现 |
| conversation.work | 委托、Worker 授权、唤醒、交付和漏报处理 | 另起一套模型循环或把主会话历史交给 Worker |
| memory | 候选、来源、修订、授权范围、检索和删除；按实际读者返回获准的修订或历史片段 | 发送消息，或默认导入整份聊天历史 |
| model | OpenAI 和 DeepSeek 两个适配；处理各自的流式事件、工具格式和用量 | 授权、长期状态、自动运行外部工具 |
| conversation.tool 与业务执行方 | 校验当前身份、授权与操作目标，记录派发、实际效果、去重、撤回及未知结果 | 替模型决定要做什么或从外部正文推断授权 |
| channel | Web 与可对话入口的身份核验、会话和回复路径。与应用适配层交换可信来源信息 | 要求所有应用都具备会话或收发能力 |
| 应用适配（目标） | 发现账号、资源与能力，接收事件，执行已核验操作，解析平台证据 | 直接访问私人记忆、放宽授权或决定事项归属 |

单 Maven 模块按职责隔离。模型提出的外部操作统一经过后端校验。核心保存 Agent 身份，应用身份由已验证连接映射。沿用现有 Runtime、Worker、事务和记忆服务，无需另建编排器、OAuth 市场或独立连接器服务。

## 目录与配置

`frontend/` 与 `backend/` 各自启动、构建和测试，仅通过 HTTP / SSE 通信；建议先放同一仓库。后端仍为独立的 Spring Boot / Maven 工程，按业务分包，不拆成多个服务。

```text
LinkMind/
├── frontend/
├── backend/
│   ├── pom.xml
│   └── src/
│       ├── main/
│       │   ├── java/com/linkmind/
│       │   │   ├── agent/{context,tool}/
│       │   │   ├── conversation/
│       │   │   │   ├── session/  turn/  context/  tool/
│       │   │   │   └── memory/  work/  notice/  channel/  connector/
│       │   │   ├── memory/{draft,dreaming,social}/
│       │   │   ├── model/{chat,responses}/
│       │   │   ├── channel/{activity,archive,wechat}/
│       │   │   ├── connector/{catalog,oauth,protocol,execution}/
│       │   │   ├── replay/
│       │   │   └── health/  account/  persistence/
│       │   └── resources/
│       │       ├── application.properties
│       │       ├── com/linkmind/           # XML 跟随对应 Mapper 包名
│       │       └── db/migration/          # PostgreSQL 迁移脚本
│       └── test/                          # 测试与模拟事件
└── docs/
```

同一能力的实现、映射和内部类型放在一起。子包通过 [SessionAccess](../backend/src/main/java/com/linkmind/conversation/session/SessionAccess.java) 和 [WorkAccess](../backend/src/main/java/com/linkmind/conversation/work/WorkAccess.java) 查询会话可见性、继承的回执和委托归属。完整的历史与事项 Mapper 保持包内可见。跨会话和轮次共用的 ConversationMapper 留在父包，XML 通过类型全名引用子包中的记录。

`conversation.context` 核对来源与受众，`agent.context` 编排已获准的模型输入。`agent.tool` 选择本次声明对应的处理器，`conversation.tool` 管理派发与结算。微信协议放在 `channel.wechat`，跨会话指令放在 `conversation.notice`。房间工具仅在回放或模型集成验证时加载，代码归入 `replay`。

**配置文件固定在 `backend/src/main/resources/application.properties`。** 不放仓库根目录，也不并行维护 YAML。允许提交这个文件，但只写非敏感默认值和环境变量占位符；数据库密码、DeepSeek / OpenAI API Key 和微信凭据由本机环境注入，不提交、不记录到日志。

## 同一轮次执行契约

会话（Session）确定历史和受众，输入（Input）记录真实来源，轮次（Turn）是一次可以停止和恢复的执行。事项（Work）可以跨越多个轮次。Web、渠道、定时唤醒、跨会话指令均将获准的输入交给目标会话。每个会话至多运行一个轮次。

会话读写、轮次调度、模型请求、事项和外部交付各自拥有事务入口。共享锁顺序、输入有效性检查和回执写入。网络调用位于派发与结算两个事务之间。禁止用一个总仓储转发全部操作。

各模块按真实身份提供上下文和工具。运行时只理解执行约束。每个模型请求固定实际可见的工具定义和来源版本，派发时按当前事实重新核对。历史正文每步装载一次，后续检查只取必要的状态和版本。权限变化、来源失效或范围缩小后，旧快照不能继续授权执行。

### 不同来源怎样唤起同一个 Agent

**D21 设计目标。** 本人输入、渠道事件、到期事项和后台反思需要对话决策时，沿用同一轮次循环。各提供方给出可信来源、当前受众、工具与预算。经历和认识共用证据，分别表示发生过什么、目前怎样理解。关联指回既有记录，避免重复维护独立人物档案。

[Dreaming](memory/README.md#用-dreaming-主动提炼)负责合批整理经历、更新认识、复核受影响的判断。没有后续动作时直接提交进度，不为每条消息启动对话。只有对决策有实质影响的不确定性才交给 Agent 判断是否[私下请示](channel/secretary.md#怎样找到本人并接着办)。后台任务不能继承本人发言权。问题由来源模块保存和恢复，循环内不判断特定平台、工具名或社交关系。

[V96](../backend/src/main/resources/db/migration/V96__memory_understanding.sql) 区分提炼时见过的材料与实际引用的前提。已有依赖沿引用链核验，过期、撤回或身份变更时先排除失效判断。[当前重评范围](memory/README.md#纠正一次怎样影响后续行为)限于有来源的候选。[V99](../backend/src/main/resources/db/migration/V99__dreaming_notes.sql) 使私人后台纠正可以在原任务内再复核一次。模型通过[当前材料的短引用](memory/README.md#对标到哪一层)写笔记，版本、出处和账号归属由服务端解析。人物标注无法验证时不建立身份关联。Dreaming 自身不发送请示。

### 社交探索和按需读取

**当前执行路径**　[三种触发与偏好](memory/exploration.md#一个秘书三种探索时机)共用渠道适配器。后台只做一次有预算的选择。普通对话、后台访问和 Dreaming 分别记录来源与用量。

```mermaid
flowchart TD
    Q["本人提问"] --> T["原有对话循环"]
    T --> C["find_conversations / read_channel"]
    C --> G["复核本人、可见目标与该种读取权限"]
    G --> R["ArchiveTools 与渠道适配器"]
    E["获准的好友新交流"] --> B["SocialExploration"]
    I["空闲且本人允许"] --> B
    P["Web 偏好和好友授权"] --> B
    B --> V["锁定偏好，预留次数和费用"]
    V --> M{"渠道模型选择"}
    M -->|跳过| S["结算并记录结果"]
    M -->|资料或近期文字| R
    R --> W{"复核连接、授权和版本"}
    W -->|当轮有效| T
    W -->|后台仍获准| H["可检索的观察快照"]
    W -->|已撤权| X["丢弃迟到内容"]
    X -.-> S
    H --> S
    E --> D["Dreaming 整理原话"]
    D --> A["有来源的跨账号证据"]
    H -.->|下次判断时核对签名| A
    A --> L["按当前有效证据扩展私人原话检索"]
    L -.-> T
```

[ArchiveTools](../backend/src/main/java/com/linkmind/channel/archive/ArchiveTools.java) 管理一个 `read_channel`。本人按需查看头像、相册与媒体沿用 [D11](product-decisions.md) 的身份和目标范围。个人资料需单独授权，获准的资料读取不能打开聊天历史。[SocialExploration](../backend/src/main/java/com/linkmind/channel/SocialExploration.java) 只接收可信来源选出的联系人，不能由模型指定任意账号、地址、收件人或要发送的内容。后台没有工具循环，也不调用发信接口。

[后台来源](../backend/src/main/java/com/linkmind/memory/social/CollaborationSources.java)进入已有事件和检索视图，快照不单独再排一次付费整理。普通交流仍由 [Dreaming](../backend/src/main/java/com/linkmind/memory/dreaming/DreamingWorker.java) 处理。自动认人只为获准的私人检索提供别名，手工配对、身份验证与对外授权分别处理。见[实现与验收](memory/exploration.md#完成度与证据)。

## 一轮对话怎么走

1. Web 或渠道提交消息，后端先保存可核验的发言者、会话、引用关系和消息 ID。历史回补只入库，不触发自动回复。普通聊天不扫描外部工具目录。

2. Agent 加载近期对话和当前事项，由模型判断是否还需要查询记忆；查询时仅返回此场合允许使用的相关修订或历史片段。由模型选回复、追问或提出工具操作，不强制先输出意图分类。

3. 读工具返回最少必要数据；写操作必须经过执行边界。工具参数流式分片只供显示，不能在参数未完整时执行。模型不能直接更改权限、切换收件群或把草稿算作送达。

4. 对话和动作各自保存结果；前端断开只影响显示，不自动再发消息。已持久化的失败或结果未知能在重连后看见。

## 前后端接口草图

- 提交使用 `POST /api/conversations/{id}/turns`，返回消息 ID 与轮次 ID。客户端消息 ID 用于重试去重。显式当轮改向和打断后发送绑定目标轮次，排队发送分配独立轮次。

- 读取：GET /api/conversations/{id}/messages；GET /api/turns/{id} 读最终状态；GET /api/turns/{id}/events 流式输出。流事件包含正文增量、可见思考片段、工具状态和终态。断线先读取快照和游标，再接续事件流。

- `POST /api/turns/{id}/cancel` 单独停止指定轮次。`POST /api/conversations/{id}/queue/{messageId}` 按版本编辑、移动或撤回未领取消息。打断后发送在一个事务内停止原轮、保存渲染前缀并登记新消息。已派发的外部动作继续保存实际回执。

- 本机：前端可独立起服务，后端默认只监听回环地址。开发用固定来源的前端代理；若浏览器直连后端，则白名单限定来源并校验本机会话，不能把 localhost 或 CORS 当认证。页面拿不到模型密钥。

- [账号入口](local/account-system.md)使用 `POST /api/session/register` 注册、`POST /api/session` 登录、`GET /api/session` 查询当前身份。后端检查写请求来源，按服务端会话、账号状态和登录版本解析用户 UUID。后台按启用账号领取任务，工具与渠道仍需各自授权。回放进程仅接受独立测试身份。

## 连接器执行与历史校验

[运行时调度](agent/README.md#按当轮输入调度工具)只接收提供方绑定的工具、执行约束和批处理器。服务端按连接版本构建有界索引和动态声明，连接器负责账号级限流及派发时的再次校验。静态协议配置、服务授权和单次动作确认分别管理。

[应用操作确认](connector/README.md#风险与确认)由连接器提供方负责。通用调用和动态工具使用相同风险声明。后端按可信入口、已启用工具、连接版本和当前输入核验，模型不能授予权限。Channel 确认只关联原账号、本人、原会话内仍有效的待办。回复与 Web 卡片共用原提案参数、确认版本和派发状态迁移。派发前复核原请求和本次回复，取消与结果不明保留记录。[工具调用与性能验收](connector/README.md#工具调用与性能验收)列出配置、回放方法和观测口径。

[V63](../backend/src/main/resources/db/migration/V63__point_check_connector_context.sql)保留原有证据、适用时间和撤销规则。在同一条 SQL 的快照内按引用收集需要验证的修订和来源，复用相同证据的核验结果。包含共享授权、时效或特殊材料的操作继续使用原判定函数。跨语句不缓存可见性结论。更新记忆证据规则时，需要同步核对批量路径和单项路径，尤其要覆盖更正来源撤销、日期选项、过期及 Worker 受众。

# 两家模型并行接入与切换

**并行接入，不是并行执行。** 每轮明确只选一家模型，记下提供方、模型 ID、用量和耗时。切换默认从下一轮生效；新模型读取同一份产品维护的对话与记忆，不拿另一家的 response ID 或内部推理字段接续。一次工具往返期间固定提供方；首版不自动跨厂商接管失败轮次，尤其不能在群回复状态不明时重跑。

OpenAI 走 [Responses](https://developers.openai.com/api/docs/guides/function-calling)，DeepSeek 走 [DeepSeek Chat](https://api-docs.deepseek.com/guides/tool_calls/)。两家适配器保留 HTTP/SSE 路径。受支持的 OpenAI 官方路由默认使用 Responses WebSocket 进行原生改向，连接未建立即回到 HTTP/SSE。启用单轮费用限额时沿用 HTTP/SSE，确保收到本次用量再开始下一次调用。适配器解析原生工具和推理格式，由 Java 轮次执行器控制回填和派发。Spring AI 仍可按字段保真与版本兼容性独立评估。常规对话页提供账号官方目录返回的全部 GPT‑6 及以后型号，以及 DeepSeek Pro 和 Flash。页面注明允许使用的对话内容会发往所选云模型。

模型按需调用 `search_activity`，对照历史请求、当时回复、工具和连接器状态、渠道交付及后续恢复记录。一次正常结束的对话也可能只是说明无法办理。后端不根据措辞标记成败。群内查询限当前群和同一发起人。入口或授权版本变化后，只有当前允许读群历史时才可查回本人先前在群里公开的问答，不带回私聊答复、旧工具回执或旧授权。检索结果限本轮使用，来源随撤回或授权变更失效。

本人明确要求继续多项中断任务时，模型可在查询后逐条调用 `resume_turn`。同一会话锁下用 `resumed_from` 和已有恢复请求表记录来源，复用仍有效的回执，共享读取预算。续接关联只证明接手处理，外部效果和回复交付各看相应回执。[渠道回放](channel/README.md)使用合成消息和可控模型。

普通聊天、私人助手和微信会话通过只读工具 `get_agent_profile` 按主题获取 [Agent 资料](../backend/src/main/resources/agent-profile.md)。固定资料和 PPT 原句由同一份 Markdown 维护。当前章节均标记为公开，Runtime 会同时在工具声明和回执中过滤不可见章节。保留 `owner` 可见范围供后续启用，目前仅授权登录的 Web 本人会话具备该范围。本轮模型及本人微信自动回复开关取自运行时记录。模型按问题转述署名观点或引用原句，默认以 Yaqi 开发的个人 Agent 自我介绍。原始工具回执限本轮使用。

## 停止、恢复和长历史

会话事务裁定停止与完成的先后，按触发页面的已渲染游标截取正文并提交终态。后端通过数据库租约识别执行者失联，排队轮次仍可领取，运行中的失联轮次保留已保存进展。用户主动恢复使用原轮关联和唯一约束。已派发但缺回执的操作继续受原记录约束。短期 SSE 事件和权威正文分别保存，游标落在清理水位前时重读快照。默认通过 50 毫秒或 256 UTF‑8 字节合并后续分片，定期删除处于关闭状态。

每次模型请求在当前授权、目标模型容量及[当轮预算](agent/README.md#预算和思考强度)内组装。EXTERNAL 的当轮工具往返按渠道授权和版本核对，不受私人工具开关误过滤。仍有效的工具往返缺失时终止本轮，防止基于旧输入反复派发。历史请求保留取消状态，恢复需要新的指令。早期已闭合的对话可以生成有来源的会话摘要，近期原文和在途工具往返保持完整。摘要无工具权限，单独记录调用和费用，发布和派发时复核来源。原文回查工具只在用了摘要的请求中声明，访问范围限于本轮摘要的有效原文。正文与可用回执继续由对话表和操作表提供。上下文按提供方路由载荷估算 token，提供方实际超窗另走有界重组。详见[上下文组装与压缩](agent/README.md#长历史和模型切换)。

### 一次性读取和跨应用续办

[V64](../backend/src/main/resources/db/migration/V64__history_work.sql) 在已有委托上附加一个授权窗口。范围位于 `channel_history_work`，批次、游标、工具操作引用和累计笔记位于 `channel_history_batch`。只允许一个未提交批次。失效检查沿原始本人入口、连接版本、来源变更和默认地址版本回查，审批和实际派发共用检查。读取和保存分别见 [ArchiveTools](../backend/src/main/java/com/linkmind/channel/archive/ArchiveTools.java) 与 [WorkService](../backend/src/main/java/com/linkmind/conversation/work/WorkService.java)。

[ConnectorInbox](../backend/src/main/java/com/linkmind/conversation/connector/ConnectorInbox.java) 在原操作的所有权、会话和授权检查后，按会话与轮次读取源执行。公开 Web 查询由 [WebTools](../backend/src/main/java/com/linkmind/conversation/web/WebTools.java) 核对当前会话与渠道授权，Worker 不开放。Worker 的回执进入原事项，重复审批不重复派发。详见[跨应用用例](connector/external-interactions.md#一次性跨应用委托)。

## 持续助手与事项 Worker

私人主会话与每个事项独立的内部 Worker 会话使用同一 Java 执行器和 PostgreSQL 事务。主助手负责对话、接单和无明确归属的输入，Worker 在事项授权内执行。保存委托与首轮排队后才确认接单。等待状态在事项上持久化，定向回复和已绑定事项的授权事件直接投递。后台输出从事项的可见交付读取，内部会话排除在普通历史、搜索和轮次接口之外。同一会话一次执行一轮。[领取事务](channel/concurrency.md#执行容量和用户隔离)按有效租约在同一业务 schema 内共享 8 个位置，优先选择占用较少的用户，最后一个位置留给前台。[设计与验收](agent/README.md#5-long-running-agent)

`POST /api/work/{id}/control` 接收版本、用户操作 ID 和动作。主助手的结构化工具使用同一事项控制逻辑。界面发起打断时还绑定已看到的 Worker 轮次。提交在主会话及 Worker 的事务锁内校验授权和归属，用事项内操作 ID 去重。暂停保存原状态并阻止该 Worker 领取后继，继续时复核授权和未决问题，再使用其原会话启动。未派发的提议随旧轮停止，已派发动作继续保留独立回执。事项卡片通过授权后的可见投影读取进展。`POST /api/work/{id}/queue/{messageId}` 按消息版本调整待发项。 [源码与 Dots 对照](agent/README.md#事项控制和恢复)

# 记忆设计优先

[记忆数据库表结构与关系图](memory/schema.md)列出 V119 的全部记忆表、字段、主键和读取视图。整理任务记录覆盖关系和已审阅版本。发言人、结构化提及与正文提及分别核验，具体作者引用随原修订失效。

**三层记忆。** 记忆模块从获准经历和事实修订维护主题知识与精简基本认识，随材料记录可复核的依赖。共享 Runtime 在已核验的本人私聊首个回答请求中默认提供有效的基本认识，主题与原话由模型按需查询。账号和证据归属独立于模型。群聊、Worker、外部好友和对外草稿按实际读者另组材料。每次交付前复核来源、适用时间、版本和授权。过期或无法验证的部分立即排除，后台重建不阻塞正常交流。详见[首轮契约](memory/README.md#提示词与-runtime-的职责)。

**已定。** 考虑到来源、修订和证据会随着使用持续累积，记忆模块的 PostgreSQL 表不声明数据库外键。表间关联由记忆服务在事务内校验，数据库保留主键、必要的唯一约束和查询索引。性能影响以目标环境的完整事务实测为准。[存储结构](memory/README.md#1-怎样定义和持久化一条记忆) · [一致性与性能验证](memory/README.md#4-无数据库外键怎么保证一致性和重试安全)

[V52](../backend/src/main/resources/db/migration/V52__personal_context.sql) 增加 `memory_topic_member` 和 `conversation_background`。前者按修订记录主题和背景级别，后者记录每条回复实际收到的背景及继承的依赖。背景失效默认停止回放依赖答复，原聊天仍可见。[V53](../backend/src/main/resources/db/migration/V53__topic_backfill.sql) 复用整理队列，存量索引由管理员按授权分批触发。

[V127](../backend/src/main/resources/db/migration/V127__owner_voice.sql) 增加说话习惯（`prominence 3`）和按修订的本人勾选 `voice_approved_at`。`ConversationContext` 为每个会话统一提供一句说话方式；非本人私聊只取已勾选修订。可见范围由视图和勾选决定，模型的标注不能扩大读者。

[V55](../backend/src/main/resources/db/migration/V55__topic_identity.sql) 增加稳定主题 ID、成员移动记录和可独立验证的背景标志。

[V56](../backend/src/main/resources/db/migration/V56__memory_vectors.sql) 把向量迁到独立的 `memory_embedding`。本机 PostgreSQL 18 的 `public` 安装 pgvector，业务表仍按 schema 隔离。Dreaming 空闲时每批最多为 8 条当前有依据的修订补算 E5 向量，无需主题或云端调用。本人检索在账号和有效期内按余弦距离选 48 条，复核来源和对象后最多返回 12 条。默认精确扫描。大库可先对照召回，再在目标 schema 单独运行 [HNSW 脚本](../scripts/enable-memory-hnsw.sql)，查询使用严格顺序迭代扫描和 `ef_search=400`。

[V57](../backend/src/main/resources/db/migration/V57__topic_review.sql) 支持主动登记历史复查计划，默认无计划。任务调度、模型限制和预算见[记忆整理](memory/README.md#8-数据增长后怎样迁移和整理)。

[本机推理](../backend/src/main/java/com/linkmind/memory/LocalInference.java) 用标准输入输出与本地 ONNX 子进程通信，不继承后端环境变量。每次交换最多等待 2.5 秒。缺少模型、忙碌或异常时回退词项路径，异常后等待 30 秒再尝试。模型目录应由本机管理员控制，安装见 [README](../README.md)。

V43 有 20 张记忆独有表及 1 张会话侧记忆依赖表。后端将 Analyzer、Organizer 的任务持久化在 `memory_job`，使用 `memory_import_range` 逐段记录覆盖和失败。`memory_operation` 保存按操作 ID 去重的写入结果及导入结果。`memory_source_exclusion` 以范围区分整份撤源和片段遗忘。归并跳转、事项归属及协作来源归入对应条目或修订。 [记忆存储设计](memory/README.md#1-怎样定义和持久化一条记忆)

下表为设计契约，写入与派生路径见[数据关系图](memory/README.md#数据关系)。

| 记录 | 职责 |
| --- | --- |
| 来源 | 引用 conversation 中的消息或外部资源，定位到版本和片段。分别记录记忆归属人、实际发言者、发生时间和可见范围。一段获准历史即使没有支撑任何长期条目，也能独立回查。 |
| 条目、修订与适用区间 | 条目 ID 跨会话稳定。修订记录陈述、形成依据、发布状态和记录时间。按问题的目标日期选择有效区间；最近发布修订号用于并发校验。 |
| 证据与关联对象 | 每版陈述可引用多段来源，注明支持或冲突，转发追到原始出处。人物、设备、文档或事项按其在该修订中的角色关联，未核实的账号保留来源内称谓。 |
| 使用授权与派生索引 | 授权限定受众、用途、内容及版本范围。索引片段指回一份来源版本或条目修订，可按依赖重建。行动委托与执行回执分别由 Runtime 和 action 管理。 |

**写入。** V41 复用共享 Runtime 和记忆事务。模型从有权使用的原文提出记忆变更，Java 核对出处、授权和版本后提交。同义重述补出处，明确纠正按生效时间写入同一条目的新修订。暂定和冲突保留各自出处，提交后可按需读取。后台随后归并。明确导入仍沿用可停止、可续跑的任务和实际提交回执。 [目标读取流程](memory/README.md#总览) · [单条记忆生命周期](memory/README.md#一条记忆的生命周期)

**读取。** 模型可以直接答复，或按需查询长期修订、获准历史片段。memory 先绑定可信身份、实际读者与用途，再在对应范围内检索，回填前复核来源版本、适用性、当前授权和遗忘标记。两类结果带上各自的引用，便于区分当时原话和当前结论。先验证事项与文本检索，再按召回和延时实测判断是否引入语义索引。Runtime 的摘要原文回查仍限于本轮摘要覆盖范围；跨会话历史搜索单独鉴权，并遵守 Worker 会话的可见边界。[两种检索结果的回填流程](memory/README.md#两种检索结果怎样回到-runtime)

本人可请私人对话列出当前已保存的长期记忆。模型调用 `memory_list`，按条目 ID 每页最多读取 12 条当前适用且仍有依据的修订，按 `nextAfterItemId` 继续。回填和出处读取沿用记忆查询的有效性复核。Worker 和群聊的工具清单仅提供各自获准的查找与点读。

**社交网络记忆接入设计。** 渠道解析来源应用账号、发言者、引用与目标对象；记忆模块以修订关联多方人物及事项，保存身份映射依据。Runtime 让模型按需查关系，分别为本人解释和对外草稿组装对应受众可见的片段。现有授权覆盖的记忆更新沿用原范围，模型提议不能扩权。action 在派发时重新核验实际目标与委托，返回效果回执。用现有 PostgreSQL 与 Java 模块实现，接口及多应用真实效果待验证。[设计与验收](memory/README.md#2-怎样记住本人以及与本人有关的人和事)

**更新和删除。** 用户纠正后更新当前版本。删除来源时，重新核验剩余证据，并使相关摘要和索引失效。对 Dreaming 的写入也复核当前修订、证据和授权。忘记时记录受影响的来源版本与片段范围，使跨会话历史搜索、原文展开和后台重跑及时排除它；本人原会话仍按原有可见性读取。验收同时检查索引落后于纠正、回填前撤权时的实际模型请求。[Dreaming 提炼](memory/README.md#用-dreaming-主动提炼)

# 外部应用交互

**跨应用通用化目标。** 微信主动通知已接入，其他应用按各自证据验收。[外部交互的完整用户流程与验收](connector/external-interactions.md)定义可观察行为。以下为逻辑关系，表名、接口和迁移批次待实现设计确定。

| 对象 | 归属与约束 |
| --- | --- |
| 应用与连接 | 适配层声明真实能力。连接绑定用户、应用、外部账号或环境、执行身份及当前权限版本。本人入口需单独验证。 |
| 资源与事件 | 资源按连接和稳定外部标识寻址。事件记录可信来源、发生和接收时间、去重依据与必要内容。只有通信类资源才需要会话信息。 |
| 订阅与事项 | 复用 delegated_work。订阅关联事项、连接、资源范围及允许的变化。事件可投递给多个事项，分别记录命中的订阅版本和处理结果，不能将唯一事项写死在事件上。 |
| 动作与证据 | 可由本人直接请求、常驻接待或事项发起，允许没有上游事件。保留实际执行账号、操作、目标、授权依据、稳定操作标识、派发状态与平台证据。 |
| 活动 | 按登录用户投影有效请示、事项、来源、动作和结果。按连接、资源和事项过滤，不依赖厂商表拼接或固定应用枚举。 |

## 处理与恢复

1. 连接仅暴露当前可用能力。主动查询按用户和资源核验。接收入站时先核验来源与允许范围，对重复事件只接纳一次。支持游标的适配器将事件持久化、可靠投递安排和进度推进放在同一事务边界，避免先推进后漏处理。
2. 根据结构化订阅和接待范围确定可接收者。事件对每个事项独立去重，复用现有输入队列唤醒 Worker。外部正文带来源进入上下文，模型判断语义相关性。模型无法凭外部内容增加权限。
3. 派发前重查连接、身份、资源、受众、操作、相关事项和授权版本。多个来源不能拼出一份更大的授权。跨事项重复提议按同一业务操作协调，不能只按事项 ID 或整条事件去重。无法判断两个有冲突的提议时先请示。
4. 派发与核对使用同一操作标识。平台缺少幂等或回查能力时，不承诺恰好执行一次。未知结果不盲重试。撤权使相关旧提议和未执行动作失效，已提交的操作仅在仍获准时回查。账号失效不能切到其他连接代办。

## 现有实现与迁移边界

[V90](../backend/src/main/resources/db/migration/V90__channel_delivery_reports.sql) 复用 `channel_work_notice` 回传本人 Channel 文字直发的结果。适配器核验平台凭证，统一交给 [DeliveryReceipt](../backend/src/main/java/com/linkmind/channel/DeliveryReceipt.java) 和 `conversation_notice`。新请求由服务端登记 `reportToOrigin`。消费状态变化和登记回传在同一事务提交，按原操作与状态去重。入队和派发都通过 `channel_delivery_origin` 复核来源。迟到结果不覆盖已确定的结论，已过时的待核对通知不能再领取。原操作与回传各有独立的幂等标识。[V118](../backend/src/main/resources/db/migration/V118__channel_quote_digest.sql) 在本人群指令的进度答复派发时清除引用原文，保留 SHA-256 摘要。微信回传结果时用摘要核对引用，仍须校验原消息、作者和会话。

[V54](../backend/src/main/resources/db/migration/V54__conversation_instructions.sql) 增加 `conversation_notice`、`notice_attempt` 和 `work_alarm`。指令 ID 关联原操作、来源消息和获准目标，目标重排保留历次轮次。派发声明按版本提交，声明后只能回查。指令不占用微信入站 ID。模型可见历史只投影平台已接受的正文。定时唤醒将消费标记和输入登记放在同一事务。详见 [Agent Runtime](agent/README.md#跨会话指令如何执行) 和 [微信](channel/README.md#如何发起纠正和核对)。

[V58](../backend/src/main/resources/db/migration/V58__channel_resources.sql) 将原连接、资源、事件、配对与指令迁移到连接 ID 下，外部对话入口为 `EXTERNAL`。每位用户在每个应用选用一条连接。`channel_subscription` 允许多个事项关注同一会话，`channel_delivery` 对事件和事项分别去重。只观察的事件不用创建对话轮次。[ChannelInbox](../backend/src/main/java/com/linkmind/channel/ChannelInbox.java) 统一处理授权分发和回送。[V59](../backend/src/main/resources/db/migration/V59__channel_content_and_replies.sql) 记录上传来源、回复方式和消息变更位置。

[历史工具](../backend/src/main/java/com/linkmind/channel/archive/ArchiveTools.java) 在远程读取前后分两次短事务检查当前账号、权限、资源和订阅。原文仍由外部应用保存，模型调用关联本轮取得的有界回执。撤回、更新和撤权会使相关证据过期。派发前重新核对指令、授权和原始消息。历史默认关闭。私人助手按本人直接执行授权回复、转发和收藏，其他主动操作沿用审核规则。本人在 Channel 点击确认的操作独立校验账号、会话及消息版本。Agent 未读以已接收的输入、历史工具结果和近期讨论标识核对，浏览记录不写平台回执。

迁移时先保留现有账号归属、配对、稳定资源标识和历史授权证据，再映射订阅、事件关联、请示、未决动作和回执。保持原操作标识，不能因迁移补发或扩大权限。无法可靠映射的记录保留可追溯状态并暂停执行。核对迁移前后记录、隔离、旧请示失效和非聊天应用回归后再退役旧路径。平台专用游标、配对协议、好友关系、点名解析及原始回执留在适配层。

# 微信执行与本机运行

以下记录当前微信实现及限制。其他应用按上面的通用边界接入。

**普通微信群仍是独立验证门槛。** 腾讯的[公开个人微信插件](https://github.com/Tencent/openclaw-weixin/blob/main/src/channel.ts)声明的是私聊；[普通群支持请求](https://github.com/Tencent/openclaw-weixin/issues/42)不等于可用能力。需要依次证明：独立身份能进既有普通群、能读取允许范围内的群消息、能根据用户授权原群回复、连接可从本机运行。不把企微或模拟群算作通过。LinkMind 已加入本机 Agent WeChat 的接收与发送适配。单聊与受控回放用于接入验证，真实普通群单独验收。

**入口的默认推理强度。** 对配置槽位的模型，`LINKMIND_MODEL_DEFAULT_EFFORT` 与 `LINKMIND_ALT_MODEL_DEFAULT_EFFORT` 可为未显式选择强度的轮次提供经校验的默认值，留空保持原行为。回放按槽位设置强度，验收时核对实际轮次配置。

**群内本人指令。** [V62](../backend/src/main/resources/db/migration/V62__channel_owner_identity.sql) 分开连接内主体与私聊地址。[V66](../backend/src/main/resources/db/migration/V66__owner_reply_origin.sql) 用 `channel_owner_origin` 关联执行轮次和不可替换的入站事件。[ChannelInbox](../backend/src/main/java/com/linkmind/channel/ChannelInbox.java) 核对配对、作者、真实点名、本群开关与接待资格后，在同一事务内记录观察事件和 MAIN 执行。普通参与者沿用 EXTERNAL。旧 PRIVATE 记录维持原投递地址。

[ChannelContext](../backend/src/main/java/com/linkmind/conversation/channel/ChannelContext.java) 按本轮受众或事项回送目标提供[移动端回复原则](channel/README.md#在手机上回复多少)。模型在生成时决定详略，纯 Web 对话不注入。适配器通过 [ChannelText](../backend/src/main/java/com/linkmind/channel/ChannelText.java) 声明显示能力。纯文本渠道交付生成稿时展开 Markdown，逐字发送不经排版。

**主动发送。** [NoticeService](../backend/src/main/java/com/linkmind/conversation/notice/NoticeService.java) 核准发起方的完整正文后直接进入派发队列。仅拟稿和评估复用目标模型轮次。渠道领取时保存实际提交的正文，活动与回执共用该证据。[NoticeMapper](../backend/src/main/java/com/linkmind/conversation/notice/NoticeMapper.java) 在首次确认接受的事务内追加目标会话的助手消息，关联原指令，不创建入站或触发模型。

会话历史按群与授权版本过滤。主答复写回原事件，连接器后续答复和 Worker 通知复用 `channel_work_notice`。发送前复查来源、原话、作者、目标和授权，原群失效时停止。见[原群回复与撤销](channel/README.md#我在群里交代私事时会怎样)。

[V65](../backend/src/main/resources/db/migration/V65__model_recovery.sql) 将一次决策与每次请求的计量分开。`conversation_model_call` 保存决策序号、前一次请求、等待时间及受限故障元数据。模型错误原文不入库。[恢复策略](../backend/src/main/java/com/linkmind/agent/RecoveryPolicy.java) 与时间、费用和工具效果共同约束重试。等待期间不持有数据库事务，停止或改向可中断。续办沿用既有唯一后继和有效证据检查。详见[模型中断](agent/README.md#模型调用中断时怎样继续)。

微信为本机用户绑定已核验的 Agent 账号。每个外部会话有独立的 `EXTERNAL` 上下文，复用 Runtime 和 token 窗口。同步目录不投递历史消息。配对后本人的微信私聊进入与 Web 共用的 `MAIN`。普通答复回到本轮发起入口。模型可直接写正文，用 `decide_reply` 略过、原生引用或点名，用 `ask_owner` 私下请示。平台适配器在发送前复核账号、原消息、好友关系或本群触发依据。

[V94](../backend/src/main/resources/db/migration/V94__channel_observation.sql) 将记忆来源与回复轮次分开。接待过的群消息适用账号群记忆授权。日常群消息另需逐群开启学习。普通私聊逐会话授权，配对本人后退出该来源。入站去重、来源登记与游标推进同事务提交。原作者、实际时间、经核验的提及与平台接受的助手回复可供 Dreaming 合批整理。撤回或撤权在读写时复核。微信补收在授权范围内只登记可核验的文字，不补发旧回复。

[V71](../backend/src/main/resources/db/migration/V71__channel_group_replies.sql) 在会话资源保存自然接话开关，默认关闭。入站事件保留触发方式和所关联的公开发言标识。微信适配器核对直接引用，Channel 按当前连接和本群已接受的回执核验发言。单独引用和自然接话先在 EXTERNAL 判断，复用普通文本回复，协作记忆另按来源授权处理。`ACK` 仅对本条保持沉默。只有模型通过 `decide_reply` 选择 `IGNORE` 并成功完成轮次才结束接话。[接续查询](../backend/src/main/java/com/linkmind/channel/ChannelMapper.java)排除旧版误记为略过的失败轮次。

[V89](../backend/src/main/resources/db/migration/V89__verified_group_follow_up.sql) 将收件时核实的本人身份与点名分开。自然追问转交 MAIN 需同时满足本人配对、逐群本人指令、自然接话、有效接待与原发言校验，不允许事项限定的回复转交。模型可通过无参的 `use_personal_assistant` 提议由 MAIN 处理。符合转交资格的群聊追问在 MAIN 中同时使用已授权的应用与网页检索，EXTERNAL 只处理本会话范围内的回答和转交。后端在连接锁内复核条件，沿用原事件和作者原话，绑定唯一原群回送。[NoticeMapper](../backend/src/main/java/com/linkmind/conversation/notice/NoticeMapper.java) 对各渠道的本人文字指令采用同一来源校验。原生引用和有效自然接话可沿用发送账号的直发授权，审核答复和事项续办不产生新授权。周期任务的群内授权仍需真实点名。

[模型上下文](../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml)在本次自然追问旁附上对应的公开答复。已撤回、授权过期或本人调用个人工具取得的内容不会通过这条路径复用。带引用的本人点名单列 `untrustedQuote`。两种补充都只在本轮生效，保留原始消息，引用不授予权限。

[V95](../backend/src/main/resources/db/migration/V95__private_owner_questions.sql) 复用入站事件或事项原有的等待状态。[OwnerContact](../backend/src/main/java/com/linkmind/channel/OwnerContact.java) 根据账号偏好、Web 前台信号与近期核验过的本人私聊选择可用入口。每次投递在 `channel_work_notice` 保留独立幂等键，原轮次的唯一索引防止并发重投。只有明确失败才可改走另一条私人通道。接收和发送平台可不同，派发前各自复核。[ChannelQuestions](../backend/src/main/java/com/linkmind/conversation/channel/ChannelQuestions.java) 只向私人 MAIN 提供答复或接手能力。工具没有目的地参数。锁定原事件并核实本人当轮的可公开原话后，只恢复原会话一次。事项答复沿用原版本，通知选路不改变汇报目标。

[V98](../backend/src/main/resources/db/migration/V98__reception.sql) 将持续接待绑定实际会话、来源和修订。[Reception](../backend/src/main/java/com/linkmind/conversation/channel/Reception.java) 只允许私人 MAIN 选择本轮核实的会话。委托依据来自本人当次输入。接待侧只取得选中的原文或本轮读到、有本人原话支持的有效字段。引用旧字段时，派发前按条目和版本复核。限制接触时，模型上下文排除旧来往，历史工具在授权解析和返回前都复核。该账号的限制在普通权限修改后继续生效。替换或撤销安排会取消尚未派发的旧回复。见[秘书行为与合成验收](channel/secretary.md#怎样验收)。

[V75](../backend/src/main/resources/db/migration/V75__channel_concurrency.sql) 建立工作回送绑定。[V85](../backend/src/main/resources/db/migration/V85__channel_application_routes.sql) 将选中连接限制调整为每人每个应用一条。本人私信从原事件确定连接，Web 仅在存在唯一可用地址时绑定。接单时保存工作通知的连接、地址、主体与授权版本。普通回复、工作通知和主动指令按连接与实际地址选择待发项，预检取消只能更新待发记录。回复范围使用单独的修订号。见[通知、派发和回执](channel/concurrency.md#通知派发和回执)。

发送先将待发动作标为已派发，使用入站记录的 UUID 作为 Agent WeChat 幂等键。关闭开关或修改回复范围会撤回尚未派发的回复。派发后按原幂等键查回执，不因超时重复发起。未知结果保留为未知。续读游标过期时关闭自动回复，由用户重新开启后继续接收新消息。[操作和验收](channel/README.md#本机启动和回复)

## 活动与委托来源

助手接单后，用户在「活动 → 正在关注」为事项选择经核验的微信会话。一个事项可选多个会话，每个会话也可以被多个事项关注。来源配置取事项版本、登录用户、当前微信账号和会话身份。回复范围由用户明确填写，回复同时遵守会话的公开范围。Worker 可以观察符合原有条件的新消息、询问本人或通过 `report_work_update` 汇报后继续等待。对外会话仍由自己的轮次处理，模型只收到该会话的公开上下文和用户填写的回复范围。

入站事务保存原事件、当时的事项与绑定版本，并复用事项输入队列唤醒 Worker。仅关注、暂停或结束期间的入站记录可回查。暂停、修改范围或移除来源会使旧的未派发动作和微信请示失效。已派发记录继续按原操作核对。待处理数字按当前授权汇总事项、有效请示和待办操作。记录归属登录用户，按应用、会话、事项和收件时间回查；重新回答微信请示仍用原入站 ID 核对记录。 [回放与实群验收](channel/README.md#单聊与本地回放验收)

# 开工顺序与验收

1. **记忆切片：** 用手写资料验证存储与引用，并从正常对话验证后台学习、按需取用、更新、授权和忘记。具体完成条件见[记忆整体验收](memory/README.md#9-怎样验收整个模块已经成型)。先不实现 GPT 导入。

2. **前后端联通和双模型：** 先用模拟模型跑通消息、SSE 和取消，再给两家跑同一批用例。换模型后同一会话仍可接续；普通闲聊零外部工具调用；报价、引用、取消和确认导致不同结果。

3. **渠道模拟：** 私聊授权后独立身份模拟群回复；重复事件不重发；旧的确认失效；超时显示未知而不是重复发。对真实微信授权路径的查证并行进行。

4. **通用交互验收。** 从私人助手发起无入站事件的操作，用非聊天资源验证多事项关注、跨应用授权、断线和部分成功。受控回放与真实效果分别取证。

5. **实群验收。** 在允许使用的普通微信群，验证从前端指示到群内真实回复，加一条“不得回复”的反例。无可用官方或获授权路径，就把微信标为阻塞，而不是换平台算完成。

评审中仍待确认：MyBatis 变体与前端框架。双模型继续按下一轮切换、无自动跨供应商重跑来设计。记忆同时用手写样例和自然对话回放验收，导入格式按实际来源确定。普通微信群的接入仍需独立验证。

# 变更记录

- 2026-12-12　明确共享轮次、业务工具和上下文来源的职责，拆开会话、轮次与事项的事务入口。

- 2026-12-12　记录 V54 主动指令、投递尝试和事项定时唤醒的持久化边界。

**2026-12-12** 本机升级 PostgreSQL 18，V56–V57 接入 pgvector 与有额度的主题复查。

**2026-12-12** V55 接入主题成员历史、本地向量与重排、可独立复算的答复。

**2026-12-12** 接入本人私聊背景和主题索引，记录 V52–V53 依赖追踪、失效和历史整理。

**2026-12-11** 将固定 Agent 资料迁到单份 Markdown，沿用自述工具按主题返回公开资料，并预留后端受众筛选。

**2026-12-11** 自述工具新增署名 Yaqi 的设计观点和行业假设，并同步微信单聊适配层实测与 Agent 端到端验收状态。

**2026-12-11** 普通聊天和私人助手通过共享 Runtime 按需读取 Agent 的身份、技术资料和本轮模型。

**2026-12-11** 将后台记忆、导入回执和协作访问统一迁入 MyBatis Mapper，并在 Maven 测试中防止业务代码重新直接依赖 JDBC。继续使用 V43 schema。

**2026-12-11** V43 将记忆表从 26 张减至 20 张，回执复核改为一次加载操作与会话上下文，并保留原文点查和历史回执兼容。

**2026-12-12** 私人对话增加 `memory_list`，分页列出当前适用的长期记忆及出处。

**2026-12-11** V41 按 Claude Cookbook 接入直接写入、按需读取和后台归并。V42 缩小回执复核的原文读取范围。补充现行架构和生命周期入口。

**2026-12-10** 增加私聊材料导入、可恢复的发布复核和可停止的任务回执。

**v0.2 · 2026-12-07：** 确定 PostgreSQL、MyBatis 系列和主配置文件位置，替换上一版的 SQLite / Spring JDBC 建议，加入最新目录结构。此版本未实施。

**2026-12-08** 确认记忆模块采用无数据库外键的表关系。跨表完整性由记忆服务校验，性能数据待验证。

**2026-12-08** 同步个人记忆写入和 Dreaming 的设计摘要。来源明确的日常偏好可自动供本人私聊使用，对话回放覆盖自然学习和跨会话使用。

**2026-12-08** 对齐对话中的按需检索与记忆整体验收条件。

**2026-12-09** 确认在 Spring Boot 内移植 DSH、Superagent 和 FreeHand 的相关逻辑与断言。各入口、上游函数及本地职责见[双入口设计](agent/README.md#共享执行核心)。

**2026-12-09** 确认现有本地开发库同时用于测试与验收。

**2026-12-09** 加入默认本机账号快捷入口和正常会话的来源检查，保留回放身份的独立密码认证。

**2026-12-09** 对话持久化统一迁入 MyBatis Mapper，复用现有 PostgreSQL 表结构与 Spring 事务。

**2026-12-09** 对话执行接入 OpenAI Responses 与 DeepSeek Chat。按账号目录提供 GPT‑6 及以后型号，DeepSeek 提供 Pro 和 Flash，工具派发和回执按轮次持久化。

**2026-12-09** 实施按渲染游标停止、按租约识别中断、幂等恢复、流式合并与清理，以及带来源的长对话压缩。

**2026-12-09** 确认私人主助手与事项 Worker 共用执行内核，独立保存会话及授权范围。

**2026-12-09** 增加在途消息投递和 V8 迁移。改向中止旧模型请求，队列领取与编辑共用会话锁，打断和后继登记共同提交。 [三种发送契约](agent/README.md#在途消息怎样送达)

**2026-12-09** V9 为独立事项增加定向改向、排队、暂停和原事项接续，控制入口与 Worker 共用授权、事务和输入记录。

**2026-12-10** 模型目录公布支持的思考强度，轮次保存提交时选择。可见思考用现有 SSE 和快照交付，OpenAI 原生改向分别记录待确认与实际纳入。 [思考和在途交互设计](agent/README.md#预算和思考强度)

**2026-12-10** 明确社交记忆来源、人物映射、成稿受众与对外执行职责。

**2026-12-10** 同步来源与修订的数据职责、跨会话历史搜索及忘记后的回填边界。

**2026-12-11** 记录微信本机接入、外部会话隔离、回复权限、去重与回执。

**2026-12-11** 微信使用共享 Runtime 的普通文本回复，并按需调用 Agent Profile。

**2026-12-11** 微信本人私聊复用普通对话记忆，群内真实点名使用协作记忆来源和现有受众授权。

**2026-12-11** 本人微信私聊与 Web 共享 `MAIN` 会话和事项 Worker，按轮次来源回送普通回复。

**2026-12-11** 微信面板同步好友私聊和群目录，已有回复范围、关联及记录沿用原会话 ID。

**2026-12-12** 明确通用外部交互的目标边界、微信现状和迁移验收，暂未变更实现。
