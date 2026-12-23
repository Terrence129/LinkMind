# 研究能力的工程契约

> 「把上次那条判断拿出来。还是按当时的数字，看看如果毛利率再低两个点，什么最先变。」

2026-12-23 · [产品与方法](README.md) · [源码审计](evidence.md) · [数据契约](data.md) · [界面契约](../frontend/generative-ui.md) · [测试与依赖](acceptance.md)

**审查结论。** 延伸现有 `finance` 业务包，保留一个 Agent 循环、一套会话与 Work 状态。独立的可审计事实、计算和研究版本是新增持久业务。生成式结果是横向展示能力。投资研究只是描述能力的名字，不需要注册一套 Domain Capability 框架。除明确标为基线外，本页的表、接口与行为均为实施契约，允许在保持验收行为的前提下精简。

[架构比较](#为什么不单独做投资-agent) · [会话](#一个入口怎样承接已有会话) · [模块](#职责与最小接口) · [共享类型](#共享类型与写入权) · [私密输入](#私密输入与读版) · [数据库](#数据库契约) · [交互接口](#结果与交互接口) · [跟踪](#持续跟进与交付) · [安全与变化](#哪些约束不随模型变化)

## 为什么不单独做投资 Agent

| 候选 | 适用场景与收益 | 反例、复杂度与决定 |
| --- | --- | --- |
| Skill 主导 | 加载行业研究问题、报表核对方法、反证清单和示范，维护成本低 | 文档无法证明身份、字段真伪、撤权、复算和任务状态。保留知识，拒绝在提示中实现整个流程或从外部自动安装脚本 |
| 原生工具与业务包 | 一次问价、期间转换、额度、证据检索和估值可独立测试，沿用 Java 事务和权限 | 为每个指标设一个函数会淹没模型。以少量语义操作和按需参数解决，方法选择交给模型 |
| 固定金融 Specialist 或移交 | 很长的行业分析可获得独立窗口 | 企业问题与个人规划、日程交织。常驻专家容易丢改口、口径和受众，增加模型成本。主助手始终负责澄清与交付 |
| 临时子任务或多代理 | 大量相互独立的证据、需隔离上下文的反方审阅 | 同一错误源和相同提示会导致相关错误。可并行的读取直接走工具，不为三张表开三个 Agent。只有隔离确有增益时委派，交付证据与异议，不投票定事实 |
| 专用研究服务、整套外部应用 | 供应商 SDK 只能独立运行、资源隔离或独立扩展有明确要求时有用 | 另建用户、凭据、消息、模型、调度或数据库造成双写和撤权漂移。当前选模块化单体。可隔离文档解析或行情网关，不复制业务控制面 |
| 混合方案 | 主助手选研究深度，方法资料解释判断，纯函数和授权读取提供约束，Work 负责时间 | 需要明确谁拥有真源。以下每份状态只有一个写入者，普通消息无需经过金融流程 |

[Agent Skills 规范](https://agentskills.io/specification)描述技能的元数据和材料组织，不规定研究顺序。[Anthropic 的 Agent 设计经验](https://www.anthropic.com/research/building-effective-agents)和[多代理研究实测](https://www.anthropic.com/engineering/multi-agent-research-system)提供工程经验，[OpenAI Agents SDK 的编排模式](https://openai.github.io/openai-agents-python/multi_agent/)说明委派与移交的差异，均非 LinkMind 的依赖要求。[ChatGPT for Financial Services](https://help.openai.com/en/articles/20001517-chatgpt-for-financial-services)值得对照的是来源可核与可编辑分析，不能假设任意模型 API 自带相同数据。

## 一个入口怎样承接已有会话

基线 `frontend/src/main.tsx:179–185,374,448–479` 分别装载 MAIN 和 CHAT，`SessionService.java:291,382` 限制部分分支与整理操作只适用 CHAT。`WorkTools.java:60–74` 仅向 MAIN 显示接单工具。一个入口不能靠隐藏切换按钮或把所有会话改成 MAIN 实现，后者也违反单账号活动 MAIN 唯一性及历史归属。

**目标。** 一个「新对话」和一份会话历史，不再显示选择助手、工作或投资的入口。默认续接最近有权访问的本人会话，新话题保留独立 CHAT，历史 MAIN 与原消息仍按原 ID 可达。保留原搜索、定位、分支权限和设置，不把 MAIN 历史抄入新对话。后台持续助手归属现有 MAIN。普通问题在当前会话就地结束。暂停或删除持续助手后普通聊天可用，受托能力不可用，有需要时说明恢复条件。

**入口必须一起接通。** `ConversationMapper.xml.listConversations` 已返回可用且未归档的 MAIN 和 CHAT，`main.tsx` 又过滤了 MAIN，`ChatHistoryMapper.search` 仅搜 CHAT。统一侧栏、快速搜索、消息定位、后退、归档恢复、发布提示和活动回链。保留 `conversation_available`、本人、非 Channel、排除撤回队列和原分页约束。已有 MAIN 按真实历史展示，空的内部 MAIN 不新增导航行。`?chat=&message=` 定位优先，失效则提示并回安全列表，不自动另投。无可用会话时在唯一输入框起新 CHAT，删除或暂停助手也能发。`Chat.tsx` 移除模式标签，按后端能力显示分支、回执、委托和确认，不用 `mainEntry` 代替授权。仍从原 Channel 进入的消息保留原渠道契约。

**接单与回送。** 保持一份 `delegated_work`，通过同名 Work 工具接单。`WorkTools.forEntry / workCapabilities` 和 `WorkService.executeWorkTool` 对本人 Web CHAT 同时开放并重验可用的接单、读取与管理子集。不得放开 Worker 自接单或将 CHAT 强转 MAIN。`WorkService.workItems` 对 CHAT 目前返回空，改为按真实来源查。本人活动以 workId 汇总，在原话题回送，其他 CHAT 不自动拥有控制权或上下文。`WorkContext`、`WorkSearch`、`ActivitySearch`、`WorkInbox`、hand-back、等待问题与通知均按受众投影。即使同 owner 的渠道私聊，工具发现、最近事项、历史、标题、问题、搜索和回执也不得暴露 Web 私有研究。

- 显式委托沿用 V6 非空 `accepted_operation + origin_message_id`。用原工具行关联真实来源轮与消息，不造 MAIN 消息。`WorkMapper.createWorker` 从本账号唯一活动 MAIN 创建 Worker，`grant_version` 取 MAIN 当前版本，另存 `originGrantVersion, originRevision, assistantGeneration, destinationKind=OWNER_WEB` 和来源会话。两种授权版本不能互代。创建、改口、唤醒与交付分别重验版本、未见输入、事项状态与来源可见性。原线程删除、换受众或失效即停相关后续，真实回执只按许可留本人活动，不猜替代收件人。分支不复制委托。
- `webOwner()` 说明会话范围，`role=user` 也可能来自回执、转交或恢复。新增授权以服务端可追溯的本人原始输入或明确操作为据，核 owner、消息修订、原操作、目标与可执行范围。模型解释意图，附件、引文、工具参数、系统补发和恢复边都不能自行授权。现有范围内直接复用。CHAT 需要对外分享时，经 `NoticeTools / NoticeMapper` 扩展真实 Web 来源，遵守 D11、D18 的目标、正文、风险、审核与回执，不能借 MAIN 伪造直发资格。研究跟进固定本人私下交付，分享是独立操作。
- **助手生命周期。** D16 尚无全局暂停开关。在 `assistant_preferences` 上沿用 revision 并增加暂停状态与执行代次，暂停、恢复、重置、删除均用 CAS。统一在 `SessionService.main`（含 `ChannelInbox / ChannelTurns` 来件）、接单、`InputGuard`、后台学习与观察、`WorkWakeups`、连接器、自动渠道回复和出站派发重验。暂停时 MAIN 可读不可新发，CHAT 普通问答仍可用。已派发留真实回执，恢复按新代次重核未来计划，不复活旧审批和待发内容。删除后禁止隐式重建，沿用设置中的明确重新创建。
- **重置不等于暂停。** 保留 `AssistantController.clear` 的 `CLEAR_SHARED_MEMORY`、版本校验与忙碌 409。提示先结束在途 MAIN、撤回或结束活跃及等待事项。确认成功才退役旧 MAIN、清共享记忆并阻止包括已暂停事项在内的所有旧代次恢复，失效临时输入、结果、助手自动草稿和观察授权。保留普通聊天原文、独立获准另存的本人档案及外部文件，确认框说明边界，不能从保留件自动重建旧记忆。删除单个档案、取消观察、撤销来源分别作用于各自依赖。

## 职责与最小接口

```text
本人 Web → ConversationScheduler → ConversationExecutor → ModelStep
          → ToolRegistry / ToolDispatcher → InputGuard / ToolExecution
               ├─ finance  识别、查询、证据、计算、研究版本
               │     └─ connector  连接与权限、来源适配、额度、执行回执
               ├─ conversation.work  事项、观察授权、唤醒、投递
               └─ 受信结果投影 → 消息绑定 → History / TurnView
                                      → Web 摘要、图表、受限交互
```

这是依赖说明，非执行脚本。查一条行情可以直接命中现有获准工具。财报比较可以只用用户给的两份文件。只有确实要新材料才联网，已有快照可直接重放。同行查询独立时并行，遇单位或版本矛盾先澄清数据，模型可随时缩小问题、停止或报告无法作答。

| 代码归属建议 | 拥有的责任 | 不引入的状态 |
| --- | --- | --- |
| `finance`，按文件规模再分 `data / calculation / research` | 证券关系、事实与出处、字段标准化、公式、论点及版本、组合基准与情景 | 不持有供应商密钥、不调模型、不读全量个人记忆、不发通知 |
| `connector` 及具体 provider | 发现、用途权、额度、受控网络、来源规范、版本与回执。现有授权账本保持真源 | 不在 finance 复制 OAuth、工具授权、Key 或事件轮询框架 |
| `agent`、`conversation.context/tool`、`model` | 选择模型与动作、定义快照、输入纠正、预算、派发、回执、上下文裁剪、恢复和终止 | 循环里不出现股票代码、触发词、财务报表规则和估值步骤 |
| `conversation.work` 与既有活动、通知 | 受托范围、调度、读取进度、待唤醒工作、结果路由及恢复。finance 只提供事实差异和论点引用 | 不建第二个 cron、告警机器人或状态面板 |
| `conversation.session` 及结果投影，`frontend/src` | 消息和结果绑定、读者校验、通用展示计划。业务提供数据投影和动作实现 | 不将研究私有对象序列化进通用事件，不把答案反向解析成事实 |
| `memory` | 授权的长期偏好、用户观点与研究档案的出处关系 | 不复制证券数据库、组合数值、整份报表或反复灌入上次结论 |

### 模型能发现的能力

先复用 `AgentTool.Provider` 和已连接来源的发现入口。下列研究、证据、计算、组合和档案工具的发现、执行与回放最少要求 `scope.allowed() && scope.webOwner()`，仅本人 Web MAIN/CHAT，另核当前资料和操作许可。不能由 Worker、本人渠道来件、群或外部会话直接使用。已经存在的普通应用能力沿各自授权工作，不自动获得研究权限。下列是语义能力及建议名，已有工具满足时只暴露一个入口。新工具按上下文权限、支持协议、实际数据能力和本轮已发现的结果提供。禁止关键词决定意图或强制依次调用。换用更强模型后可直接删减引导性知识和示例。

| 接口 | 形状与约束 | 可观察效果 |
| --- | --- | --- |
| `resolve_instrument` | query、市场提示、有效日、所需身份层级。接受标准化交易所代码，歧义保留候选 | 返回 issuer、security、listing、证据和有效期。已明确且已核的标的不必再查 |
| `financial_data` | subjects、字段、期间、asOf、知识视角、时效、复权、目的。按需要提供分组 schema | 返回短期结果引用、可见事实、来源和缺口。若直接 connector 已取到相同材料，做本地映射。不能回传受限行 |
| `read_financial_evidence` | 授权的结果、字段、页表或上下游公式引用，带范围和分页 | 返回允许的原行、相邻表头或鉴权后的出处。不可用作任意 URL、文件路径查询或跨轮读取旧回执 |
| `financial_analysis` | C 独占工具名和 v1 实现。同一步仅绑定一个版本。v2 兼容 v1 输入，扩展操作声明 factRef、情景、计量和方法版本。用户输入与模型假设显式标类 | 计算和诊断。若需要带交互结果，在结算前将许可允许的输入引用传给结果提供者，维持不重复保存回执的承诺 |
| `read_research / save_research` | 读按本人范围给研究 ID 或候选查询、rev 或 asOf、受限游标。写带 `researchId?, expectedHead, change, claims[], commandId`。用户原话及作者由服务端验证 | 读版本与反例，或追加草稿。本人确认的观点必须能追到本人原话。保存不自动创建持续跟进 |
| 呈现与互动 | 通过工具结果携带可展示元信息，允许模型提引用式计划，或由宿主生成默认摘要。纯控制按下方 `commands` 执行 | 展示不再取数。受保护的本机结果可单独直接交付。自然语言和按钮调用同一业务命令。不是每个图形一个工具 |
| 持续委托 | 已有 `accept_work / accept_recurring_work`、管理、等待、报告与更新，额外关联获准的研究引用和私有目的地 | 受理、暂停、改口、停止和交付用相同状态与回执。没有可用来源时不承诺已建实时盯盘 |

**相同能力只注册一次。** `ToolRegistry.snapshot` 拒绝同名 Provider，`after` 会在 PRIVATE_READ 成功后仅保留同类。C 在同一 Provider 内选择定义，v1 旧调用按旧解析与输出，v2 将字面量和引用分成互斥输入。R 补 `read_research / save_research` 与按需方法材料，H 以 `portfolio_scenario` 接收受限输入引用或已绑定结果、操作及覆盖参数。跨轮只传本轮重新映射的句柄，系统绑定真实基准、版本、到期和命令键。呈现计划可省略，模型不能指定本机路径或投递主机。不另建金融规划器。S 提供 `resolve_instrument / financial_data`，E 提供 `read_financial_evidence`，R 与 V 只提交已验证的结果引用。v1 的 `scope` 字符串保留为**报表范围说明**，与服务端授权范围无关。

**论据与回写。** `Claim{id, kind, text, author, horizon?, state, evidence[], alternatives[], nextCheck?, invalidation?}` 中 `kind=fact / statement / derived / inference / hypothesis / unknown`。事实指原件定位，派生值指计算节点，推断和假设记录反证与缺口，未知不造引文。`author=user / assistant / system`，本人观点必须匹配本人已确认的原话和版本。`read_research` 跨会话只按本人明确选择或已授权的同一档案引用打开，不继承旧回执、模拟写权或此前模型权限。`save_research` 仅创建或追加，返回 `researchId, rev, state, changedClaimIds`，并发冲突返回允许的差异。删除由本人在原回复或对话确认后通过同一档案命令以 `expectedHead` 条件执行，先失效档案、依赖交付及观察，再按权清理。保存、订正、终止观察与删除分别留回执。

### 共享类型与写入权

以下字段同时约束 Java、Mapper、工具 schema 和测试夹具，名称变更由单一拥有者更新消费者。真实对象按用途裁剪，前端与模型都不直接取得内部对象。`ID` 为 UUID，`rev` 为正整数，初次创建 `expectedHead=0`，经济日按场所日历，时刻为带偏移的 ISO 8601，区间约定见下。`Decimal` 是有限十进制字符串，不接受浮点舍入后回填、指数膨胀、非数或未声明单位。率 10% 传 `"0.10"`，变动 100bp 是加 `"0.01"`。

| 拥有者 | 固定契约 |
| --- | --- |
| P | `Origin(owner, conversationId, turnId, messageId, messageRevision, operationId, originGrantVersion, mainId, mainGrantVersion, assistantGeneration, destinationKind)`，按真实动作解析。授权、actor、目的地永远来自服务端 |
| S | `Subject(issuerId, securityId?, listingId?, counter?, effectiveOn)`，`Query` 如下。`Access` 绑定 owner、真实来源/协议、目的、目的地、权利版本和预算。`ReadResult` 含逐标的来源版、原文引用或内存材料、信息时间、`rightsRef`、回执、质量及缺口 |
| E | `FactRef(documentId, rev, factKey, mappingVersion)` 在 owner 内唯一，factKey 包含字段定位与维度，映射版本变更不得覆盖原版。`Fact` 含[全部证据字段](data.md#怎样保存当时能知道的事实)。`view=public / provider / system`。`Quality(presence, flags[], reason)` 只用数据契约枚举。缺失与数值零分开 |
| C | `Operand` 只选 factRef、已有计算节点或带作者和依据的 literal。每个量含 value、unit、currency、scale 与 period。`CalcResult` 输出有向无环节点，含 nodeId、method/version、inputs、value 或不可用原因、单位、精度与质量。H/R 消费结果，展示不另算 |
| H / R | H 写 `Snapshot(id, portfolioVersion?, asOf, view, members[], rightsRef[], expiresAt)` 的组合成员，E 管理公共事实快照存取和冻结。`baseRef` 只定位已冻结版。R 写 `Research(id, headRev)`、不可变论据版及依赖。H 维护业务版存储，H/R 提交各自业务载荷，V 管理结果绑定、当前版与命令 |
| V / U / W | V 定义下方 Web 契约及消息绑定，U 据此做严格运行时校验。W 以 `workId + researchId? + rev? + grantRef + logicalEvent + eventRevision + transition` 关联观察与投递。无论点时可跟踪单一来源变化，无观察权时不登记 |

**内部接口示意。**

```java
record Query(List<Subject> subjects, List<Field> fields, PeriodRange period,
             Instant asOf, KnowledgeView view, Freshness freshness, Adjustment adjustment) {}
record FactRef(UUID documentId, int rev, String factKey, String mappingVersion) {}
record CalcInput(String method, String version, List<Operand> operands, List<Assumption> scenario) {}

interface SourceReader {
    Capabilities capabilities(Access access);
    ReadResult read(Query query, Access access, Budget budget);
}
interface Calculation {
    CalcResult evaluate(CalcInput input, VerifiedFacts facts);
}
interface ResultProvider {
    Projection project(ResultRef ref, ReaderContext reader);
    Projection preview(ResultRef ref, InputChange change, ReaderContext reader);
    CommandResult execute(ResultRef ref, Command command, ReaderContext reader);
}
```

`Access / ReaderContext / Budget` 从服务端可信上下文构造，模型请求不能指定 owner、授权 scope、授权版本或目的地主机。稳定的参数和返回可用 Java record，实际只有一个实现时直接用函数。不要为每个指标造接口。`VerifiedFacts` 表示已核输入资格，内部仍区分已验证原件、字面量、用户假设与有争议事实。`CalcResult` 每项携带类型、精度、输入引用、公式版本、质量和不可用原因。计算器没有网络、数据库、时钟、模型与隐式汇率。

### 从源到研究记录

1. **发现。** 只提供当前协议可调用的精简定义及可用市场。研究方法按需载入短说明、适用与不适用案例、反证问题和复算样本。可按 Agent Skills 格式管理文档，不引入通用脚本执行器或全量常驻提示词。证券格式解析只用于规范化参数。意图、是否追问、用什么方法或是否只答一句由模型判断。
2. **派发。** 既有 `ToolRegistry` 冻结定义、`ToolDispatcher` 预留预算、`InputGuard` 核输入。显式预算含时间、费用、并发、文档大小、网络次数和上下文 token。用同一 `operationId` 记录一次实际动作。可并行的独立只读批次按提议次序组装，部分失败保留成功项。扣减实际成本，未知费用不默认为免费。换模型不重开相同来源。
3. **读取。** 本地有界纯读可用 LocalReadTool，不向其加入业务写入。`Policy.DIRECT` 计作读，只在独占成功后跳过模型 continuation，仍执行 `ReplyCommand → TurnCompletion → DreamingJobs`。失败、多工具冲突等仍可能进 `RequestContext.continuation`。成功与失败的通用回执均只含允许的状态和句柄。保存、刷新、持久情景变更经有写校验的独立 Provider 或同一受权命令，不能靠 DIRECT 免检。网络任务用现有外部执行方短事务登记 → 事务外取数 → 短事务核撤权、改口、版本、额度和送达。不要把网络、PDF 解析或模型调用放进 executeLocal 的事务。`RETURNED` 只表示服务响应。已拿到足够证据不额外验证同一来源，关键矛盾才有针对性补查。
4. **归一。** 按[证据规则](data.md#怎样保存当时能知道的事实)形成有类型的结果。按需要在内存组装一次紧凑上下文，构造器零取数、零副作用。分别记录「取得哪些字段」「模型这一步实际获得哪些允许字段」「结论使用哪些」「读者能看到哪些」。模型输入按真实序列化后生成字段清单与许可内的版本指纹，不能用报告概览倒推。指纹也受保留权约束。
5. **计算。** 将现有 FinancialAnalysis 中独立数学部分抽成无状态 Java 函数，工具仅处理权限、解析、绑定与投影。BigDecimal 保持原精度，计算 DECIMAL128，显示按单位 HALF_EVEN，JSON 金额和率用十进制字符串。旧 v1 保持数值输出，除法 8 位和 DCF 金额 6 位分别 HALF_EVEN，不改为 v2 的字符串协议。原件、估计和字面输入混用须标记。财年模型按真实起讫日和周数，明确等距年末或实际日距折现约定。缺企业到股权桥就停在 EV。公式与反例见[研究方法](README.md#怎样从报表推到估值)。
6. **研究。** 论点关联支持、反驳、缺口和下一观察。系统可建可删草稿，不凭生成文风写为本人确认。用户修正追加版本，旧版保留当时知识，不将今天的解释重写成当年想法。保存时重验所有引用、期限、来源、期望头版本和明确变更。本人两个设备或标签并发写发生冲突则展示差异，允许基于新头重提。
7. **交付。** 将结论与获准的确定性结果绑定。状态发生变化时丢弃过期展示，保留实际已执行操作记录。能恢复靠证据与版本，不能依赖模型隐式记忆、缓存中碰巧还在的聊天内容或第二套对话代理。

**语言与进程取舍。** Java 21 足以完成现金流、敏感性、股本桥、分摊、收益和一维求根。PDF 可评估 [PDFBox](https://github.com/apache/pdfbox/blob/trunk/LICENSE.txt) 加页表复核。复杂 XBRL 若需 taxonomy、维度、单位校验可评估 [Arelle](https://github.com/Arelle/Arelle/blob/master/pyproject.toml)，与 PDFBox 均声明 Apache-2.0。只有对照金样证明正确性或维护收益，才把预编译解析器置于禁网、无凭据、受限输入的独立进程。以版本化文件或窄 JSON 交流，解析失败不能影响主服务。研究回测或独立复算可用离线 Python，运行时不引入整套 Python 应用或任意模型代码。

## 数据库契约

**基线。** Spring Boot 4.1.2、Java 21、MyBatis、PostgreSQL、Flyway，见 [pom](../../backend/pom.xml) 与 [迁移目录](../../backend/src/main/resources/db/migration)。`V1` 会话消息，`V2` 工具账本，`V6` delegated_work，`V60_2` 连接器，`V82` 周期，`V111` 助手重置，`V122` 共享凭据。核查时最新文件 V126。实施合并时分配未占用的迁移号，不能修改已有迁移。业务只经 Mapper 存取，网络与重计算不持锁。

**建议的逻辑关系。** 以下是可评审的最小持久概念。仅对有留存权的资料落库。`owner_id text` 与既有 owner 同型，所有私有主外键都带 owner，ID 用 UUID，时间用 timestamptz，经济日用 date，金额与比例用 numeric，币种、单位与版本必填或有明确不适用状态。只在真正可变的维度和版本化参数用 JSONB。短期数据按更短的授权期限回收，可在无留存权时完全不建行。

| 关系 | 主键、内容与约束 |
| --- | --- |
| `finance_instrument`、`finance_relation` | instrumentId、kind、namespace、externalId、venue、currency、validFrom/To、sourceVersion。关系保存 from/to、classOf、lists、represents、ratio 和生效区间，比例为正。符号按场所与适用时间查询。以稳定 instrumentId 关联各版，不用代码当 ID。经济有效区间左闭右开，结束日必须晚于起日；另记信息时间与来源，防止今天的映射进入旧样本。更名、合并和比例变化保留旧映射。只有权利允许的公共标识可共享 |
| `connector` 用途记录 | 复用 `app_connection`、共享凭据及操作账本。S 补 `rightsRef` 指向[逐用途条款、授权与代次](data.md#一次查询为什么被允许)，反查受影响的来源、读者和到期时间。连接 READY 不代表用途已允许。独立公共原件或导入也要记录出处与可用范围 |
| `finance_document` | owner、id、rev、sourceFamily、externalDocId、issuer、原件与修订指向、信息时间、权限引用和 policyVersion、映射/解析版、许可内的对象引用或摘要、expiresAt。同一来源版本重入幂等。实体不可变，`finance_document_event` 按目标文档版、事件序号记补充、撤回、替代及其各信息时间。原报保留，同一原件重新提取增加内部 rev 并区分发布修订与解析纠错。条件许可时保存原始字节校验摘要 |
| `finance_fact` | owner、documentId、rev、factKey、主体、指标、期间、口径、维度、来源定位、原值与规范值、单位、质量。主键精确到文档版和字段定位。索引按 owner、主体、指标、期末。价格、FX 和行动也带观察时点及有效日，禁止混入会计期间 |
| `finance_research`、`finance_revision` | 头键 (owner, id)，id 即 researchId，另存 subject、headRev、state。版本键 owner、researchId、rev，带 parent、作者类别、原授权消息、asOf、知识视角、论点/反证/复查条件、结果引用、变化说明、方法版本。用户判断和助手草稿分开，写入需 expectedHead。明细可版本化 JSON，常查字段单列 |
| `finance_evidence` | owner、researchId、rev、claimId、evidenceId、role、factRef 或用户/假设出处、计算依赖。role 分 support、challenge、gap、input。依赖以成员行建立反向索引，贯穿事实、计算、论据、快照、结果、消息、导出和观察。每条事实可反查所有派生记录，删除或撤权能使全部失效。未知项不假造事实引用 |
| `finance_snapshot` | owner、id、knowledgeCutoff、capturedAt、scope、来源与事实版清单、组合只读版本、价格/汇率/行动/单位和各自时点、rightsVersion、expiresAt。已冻结版本只读，刷新新建。同一私有组合的隐藏代次存于私有输入的可变访问记录，各结果引用它，禁止复制成独立开关。对限制原数据仅存指针，绝不从未来补值 |
| `conversation_result`、`conversation_result_binding` | 头键 `(owner, resultId)`，存 originConversation、provider、headRev、隐私策略引用、活动消息位置、到期和创建操作键。绑定键 `(owner, messageId, messageRevision, resultId)`，记录 turnId、boundRev、该位置最后已提交的显示版 rev 与 operationId。消息修订是原文本摘要。创建幂等键只在头上，撤回消息立即使对应绑定失效 |
| `finance_result`、`conversation_result_command` | 业务版键 `(owner, resultId, rev)`，绑定 snapshot、覆盖值、calcVersion、证据与输出引用、schema/rendererVersion、到期。V 管头与命令，H/R 写各自载荷。命令键 `(owner,resultId,commandId)`，关联请求指纹、状态、操作引用、产出版号，禁止存受限正文。同事务判断当前版、追加不可变版和移动头 |
| `work_scope_grant`、`finance_followup`、`finance_event` | W 管 D15 范围授权版本，跟进按 `owner, workId` 绑定观察目标、可选研究版、授权、日历、游标和条件状态。事件保留规范事件键、订正版、证据、转变序号与交付关联。复用 `delegated_work_input / delegated_work_message` 和通知状态，见[跟踪规则](#持续跟进与交付) |

### 私密输入与读版

**入口。** 原对话附件菜单提供「仅在本机处理」，上传前展示处理范围、有效期和能否保存。`POST /api/conversations/{id}/private-inputs` 仅限登录本人，接收 `kind=filing / portfolio / quote / action / fx`、受限文件或结构化行、允许用途与留存选择。S 按实际条款求交，E/H 禁网验证类型、大小、单位、日期、合计与重复项。响应仅含会话绑定的随机 `privateInputRef, inputRev, kind, state, expiresAt` 及本人获准的校验提示。核对或撤销用同资源 `/{ref}` 的 GET / DELETE，明确确认用 `POST /{ref}/confirm` 附期望输入版，冻结只读版本后才能用。隐藏时校验提示也不回显金额。导入与确认均以本人、会话和客户端 operationId 去重，同键异参拒绝。取消或过期释放未绑定材料。不能持久化时只用受限内存，禁止框架先写 multipart 临时文件、代理日志或备份。无法做到则在上传前拒绝该用途。

**绑定。** `Session.Submission` 补可选 `privateInputRefs[]` 和 `resultSelection{resultId,rev,cellId?}`，用原 `clientMessageId` 幂等。`SessionService.submit` 在同一事务校验归属与修订并绑定，区分即时选择和私密输入。将新字段计入规范指纹，防止不同材料重用旧发送键，不与无关排队尾轮合并。已提交重试只返原回执，不重复消耗输入。受限材料和跨基准改动不进原生 STEER，使用排队或打断后新轮。标题、编辑、撤回、分支和重试不复制材料。不能以 `requiredToolResult` 代替。`MediaController` 的普通上传、`RequestContext` 的附件名与预览、`MediaMapper.copy`、`read_material / run_python / create_document / create_image`、普通文件下载和语音均不能解析该引用。

**存储。** 允许保留时以 `(owner, inputId, inputRev)` 记类型、会话、授权、期限和获准的解析对象引用。E 写原件与事实，H 写 `portfolioVersion` 和不可变行，V 管理通用绑定，不重复放入消息。仅内存输入或输出按最短期限和原登录会话隔离，结束、过期或进程重启即不可恢复，只留下许可内的中性占位。不得默许持久化来实现跨设备。未设长期保留时限制在本人核准的会话期内，明确展示到期时间。

**私有组合的输入。** 只接受已获授权的本机记录、本人导入且确认单位和时点的快照，或明确有权使用的只读连接。没有来源就说缺资料。最小读取是 `portfolioVersion, positionId, kind, instrument?, quantity?, cash?, currency, asOf, corporateActionBasis`，证券数量与现金行互斥，另核报价单位、每单位乘数、负债和多空符号，按需增加成本与现金流。同一证券同柜台的独立批次累加，托管镜像凭同一来源行去重。账户版本相同还需核除权基准、分红和份额，不能直接用拆股前股数乘拆股后价。组合净资产为同截点各资产折算额加现金减负债，空头计负且不重复减。净资产非正或缺重要项时不给净权重或整体变动率。穿透基金时只替换该层贡献并保留未知暴露。成本未知不能算历史盈亏。保存记录要有独立意愿和留存权。查询、试算、刷新、导出都不持有改变原记录或交易的能力。取价只传获准的最少证券标识，连标识组合也可能暴露偏好。未允许发送标识时使用获准本地数据或退出，不向第三方发送数量、成本、完整清单或个人资料。

**关键约束示意。** SQL 用 snake_case，`revision` 对应版字段 `rev`，`owner_id` 对应 owner。下列约束分别作用于事实、有效期、结果头、事件和档案，不是完整迁移。

```sql
-- 字段名与最终迁移一并核对
PRIMARY KEY (owner_id, document_id, revision, fact_key)
FOREIGN KEY (owner_id, document_id, revision)
  REFERENCES finance_document(owner_id, id, revision)
CHECK (to_date IS NULL OR from_date < to_date)
CHECK (presence <> 'available' OR num_nonnulls(value_numeric, value_text) = 1)

UNIQUE (owner_id, initiating_operation_id, output_slot)
UNIQUE (owner_id, work_id, logical_event, event_revision, destination_id, transition)
UPDATE finance_research SET head_rev = :next
 WHERE owner_id = :owner AND id = :id AND head_rev = :expected
```

CAS 更新与版本插入同事务，未命中回滚。结果发起幂等键设在结果头或命令账本，不能挡住后续版本。按钮命令走 `owner + result + commandId` 唯一键，保存规范化请求指纹和结果版本。相同命令同参数返回原效果并重验当前可见性，不同参数拒绝。`available` 的类型值只允许与指标匹配的一种，原件页码、文本和候选值不能替代已核数值。对现有会话表没有复合唯一键的关系，使用既有外键加受权 join 或增加匹配唯一约束，不能假设全局 UUID 等于权限。快照与事实用成员关系或不可变清单加反向依赖索引，避免一个 JSON Blob 使精确撤回变得不可能。

**一致性与运维。** 扩展 `InputGuard.lockToolScope` 的锁序。先核账号和所需资源锁，再锁 MAIN、来源 CHAT、Worker，涉及多行时组内按稳定 ID 顺序，最后锁业务头。单 CHAT 纯读不抢 MAIN。暂停、删除、后台派发和结算都在必要锁范围内重验 owner、scope、授权版本、用户新输入与目标消息。不要一边持有 CHAT 锁一边反向争用 MAIN。采用先登记、事务外读取、按统一顺序重锁结算，冲突返回可解释状态。异步清理前先立即阻止访问，回收临时对象、无引用快照和受限派生物。重置、删除、撤销及备份恢复传播同一失效代次，旧操作不可复活。迁移用新增关系、可选响应字段和旧客户端空值兼容，关闭新能力仍能读旧消息，不能为回退丢失研究或改动原持仓。迁移、并发和恢复在隔离测试库验证。

### 一条论据如何从原件追到答案

合成公司 X 的合并经营现金流，一季度累计 8 万元，半年累计 12 万元。以下是服务端研究版的简化摘录，示例短 ID 指向私有复合键。只示意一条派生链，真实文档行还须满足[证据字段](data.md#怎样保存当时能知道的事实)。前端和模型不直接获得该对象。

```json
{
  "research": "x-cash",
  "rev": 2,
  "parent": 1,
  "knowledge": {"asOf":"2026-09-01T00:00:00Z","view":"system"},
  "facts": [
    {"id":"a","doc":"q1@1","location":"p9/table1/row8/col2","from":"2026-01-01","end":"2026-03-31","raw":"8","scale":10000,"value":"80000"},
    {"id":"b","doc":"h1@1","location":"p16/table3/row8/col2","from":"2026-01-01","end":"2026-06-30","raw":"12","scale":10000,"value":"120000"}
  ],
  "common": {"issuer":"X","currency":"CNY","field":"operatingCash","scope":"consolidated","basis":"ytd","comparabilityId":"original-1"},
  "derived": [{"id":"q2","method":"adjacent-flow/1","inputs":["b","a"],"value":"40000","unit":"CNY"}],
  "claims": [
    {"id":"c1","kind":"derived","evidence":["q2"],"author":"system"},
    {"id":"c2","kind":"hypothesis","author":"assistant","state":"untested","support":["c1"],"gaps":["receivable-aging","supplier-prepayments"]}
  ]
}
```

`c1` 对应「第二季经营现金流为 4 万元」。`c2` 对应「客户回款放缓可能是原因之一」。点击 4 万元可看 `q2 → b − a → 两份原表`。点击推断显示缺口，不出现已核实标签。若半年报更正为 11 万元，且已确认一季度基线仍可比，新版本算 3 万元并标影响 c1、c2。原版仍为 4 万元。无法确认兼容时不算 3。若 q1 来源被撤回，所有依赖该来源的读者投影先失效，后按剩余证据重建，不能仅删掉脚注。该例同时检验「证据真实」与「因果判断仍未知」可以并存。

## 结果与交互接口

下列路径相对 `/api`，使用 `AccountWebConfiguration` 对写请求核 Origin，`AccountAccess.requireWorkspace` 解析登录本人。`X-LinkMind-Owner` 只防账号切换。所有读写按账户、会话、Web 来源、可见消息修订、结果绑定、受众、授权期限与代次重验。读接口不触发上游调用。未知或不可见统一 404，已核本人且可知到期返回 410，未登录 401，来源不符 403，版本冲突 409，非法值 422。错误体只返安全原因、是否可重试和允许的下一动作。下表 `R` 代表 `/turns/{turn}/results/{result}`。

| 请求 | 输入与输出 | 拒绝与重放 |
| --- | --- | --- |
| `GET /conversations/{id}/messages` 与 `GET /turns/{id}` | `Session.History`、`Turn.TurnView` 顶层可选 `results: ResultLink[]`，按消息组装，空集表示该快照无结果 | 保持旧客户端和 SSE 格式，不在普通事件内写计划、原数和凭据 |
| `GET R?revision=n`、`GET R/evidence/{item}?revision=n` | 仅返回当前有权的指定版 `Projection` 或已绑定单元的来源与算式。`item` 为投影内的不透明定位 | 必须有关联消息，不按任意路径、URL 或引用跨版查询。历史只读。原站仅显式打开 |
| `POST R/preview` | `expectedRev, baseRef, privacyEpoch, requestSeq, inputs`。只接受当前投影公布的变量、域和单位，回 `Projection + requestSeq` | 只调纯函数，不更新基准、消息、正式版、Work、记忆或持仓。不缓存预览，不承诺恢复 |
| `POST R/commands` | `commandId, expectedRev, baseRef, privacyEpoch, kind, inputs`。`kind=apply / end / refresh / hide / reveal / save / deleteResearch`。返回 `commandId, state, rev?`，新投影按版本读。异步 202 后由 `GET R/commands/{commandId}` 查状态 | 同键同参先查原效果再查头版本，同键异参 409。读取原效果仍需当前许可。`registered / running / succeeded / failed / superseded / unknown` 分开。未知先核回执，禁盲重试或重复扣费 |
| `POST /conversations/{id}/results/check` | 批量携带当前可见 `resultId, rev, messageId, messageRevision, privacyEpoch, rightsEpoch`，只返可见定位与有效期，缺失即卸载 | 只复核权限与版本，无外部调用。普通会话无结果不轮询，不依赖已终止的 SSE 保活 |
| `POST R/projections` | `revision, privacyEpoch, purpose=copy / print / export / sharePreview / speech, format, destinationRef?`。从指定版和当前权限重新排版，输出文本、获准文件或预览 | 出口逐次核权。分享目标由已有目录重新解析并固定受众，预览不发消息。真实发送独立走通知与审批，并重验投影、内容版和读者。隐私收紧后旧预览及待发内容失效 |

- `ResultLink = {messageId, messageRevision, turnId, resultId, boundRev, rev, headRev, status, active, privacyEpoch, rightsEpoch, expiresAt, validUntil}`。`boundRev` 冻结该次回答，`rev` 为这个位置当前呈现版，`headRev` 仅供当前活动绑定做 CAS。`status=base / scenario / ended / expired`，过期可只给合规提示。`active` 表示能否提交新情景或刷新，与当前是否存在模拟分开。历史仍能收紧隐私。`validUntil` 是客户端短时可见期限，不能超过真实到期。权利代次可用不含来源信息的版本摘要。
- `Projection = {schemaVersion:1, link, baseRef, asOf, freshness, hidden, sourceLabels, summaryMarkdown, copyText?, datasets, controls, evidence, plan?}`。`datasets` 按 datasetId 取 `columns[{id,kind,unit,format}], rows[{id,cells}]`，cells 以 columnId 映射获准的字符串值或空缺及质量原因，不下发可逆明细。`controls` 为服务端核准的 `{id,kind,unit?,value?,min?,max?,step?,choices?,enabled,reason?}` 列表。`evidence` 仅含可见定位和标签，`plan` 按[生成契约](../frontend/generative-ui.md#模型能组合什么)。静态表、摘要和复制同版。隐私、错误、依据、结束及必要提交动作由宿主保底，模型不能删除或扩大。业务内部 ID 均映射为投影局部标识。
- **时序。** 预览不改任何版。点击提交只更新当前活动位置，新的自然语言回答提交时，将旧位置冻结在其最后一次已提交显示版，原始 `boundRev` 可追溯，新消息成为同一 resultId 的活动位置，旧消息标明后来已更新或结束。禁止用旧消息直接操纵新头。本人指定历史版本另起假设时显式建立独立结果，沿用相同或更严的隐私限制。`Session.Message.revision` 仍为服务端原文摘要。按钮与模型调用同一命令实现，工具命令键从原操作稳定派生，消费后改口不抹已发生的效果。
- **提交边界。** 受信结果先为本轮暂存，`TurnCompletion.finishLocked` 在 `STOP`、无更新输入/后续轮、当前授权与可见性成立时，原子提交非空安全概述、绑定和本轮情景 CAS，再发终态。被纠正的步骤不得抢占活动头。用户控件命令自身有真实 Web 操作来源，不伪造模型提案。`save / deleteResearch` 另含档案引用与 `expectedHead`，走 R 的同一实现，写档案不改变组合或基准。直接从档案视图发起时使用该视图自己的当前绑定，不能仅凭研究 ID 删除。慢刷新登记原操作后在事务外读取，重锁校验时若已结束、改口、撤权、切版或改隐私即标过时，保留实际派发证据。轮次已结束的控件刷新以命令状态恢复，不复开旧轮。
- **隐藏优先。** 组合默认隐藏。`hide` 收紧同一私有组合及关联结果的所有版本，提升共享 `privacyEpoch`，即使头已前进也要收紧，禁止旧重试重新显示。`reveal` 只接受当前已授权本人 Web 明确操作，校验最新版本，仅给本设备当前短期显示，历史、另一设备与分享不自动放开。权限收紧立即拒绝新读取，设备同步上限见[恢复规则](../frontend/generative-ui.md#谁负责复算与恢复)。隐藏与解除不改变任何经济输入。

**交互不变量。** `B` 是不变的原始组合读版与同一截点的行情、汇率等事实集，`S` 是作用于特定维度的覆盖，`V` 是当前读者和隐私投影，`R = project(V, calculate(B, S, formulaVersion))`。模型只选受权引用与假设。Markdown、语义表、图、可复制内容来自同一 R。模拟金额在可信计算内存在，隐藏投影只输出允许的比例。交互输入规范化为十进制字符串，例如 `{"kind":"apply","inputs":{"hkPriceShock":"0.10"}}`，生产请求须附上表中的 ID 和版本。`hkPriceShock` 只作按标的范围生成的合成参数 ID，通用操作数为 `targetRef + factor(price / fx / quantity / cash) + change(relative / absolute) + value + unit`。隐藏时仅准无法反推本金的相对输入。相同的 +10% 连续提交按同一 B 重算，不累乘。明确要求「在上次基础上再加」才组合覆盖并解释有效冲击。

- 当前结果 B0 → 施加 S1 → 结束 S1 回 B0 → 显式刷新得到 B1。结束动作不能触发行情请求。活动模拟下刷新须有 `inputs.scenarioPolicy=keep / end / reapply`。keep 仅查看新快照，不移动原头；end 或 reapply 在成功时原子建立新基准并结束或重放，缺选择或无法重放返回冲突，失败保持旧版。基准持仓版本不随报价刷新改变，持仓已有 P8 时明确提示，更新仓位须另建基准。并发刷新完成时若修订失效，不切换当前基准。
- 逐资产报告时间、市场时区、时段、来源、实际延迟和 FX 方向。跨市场休市不能假装所有价格同一毫秒实时。基准时点指知识截止，列各组件实测时间。缺重要报价时只报有分母的覆盖（如 2/3 笔）和获准部分值，不报未知的市值覆盖率，不能把缺项当零或按已知部分冒充总体。供应商返回相同旧记录只更新「尝试检查时间」，不宣称获得了一笔新实时价。
- 任意消息的模型内容与原记录分离。`financial_analysis` 现有 `retainReceipt=false` 只控制重复回执保存，不保护模型输入。涉及私人组合或受限数据的结果优先采用本地受信直达回复，参考 `Policy.DIRECT` 的既有完成语义，同时适配直达与普通完成两条绑定路径。不把受限结果交给下一次模型调用，不把原始数值写进历史消息、引用文本、活动或模型摘要。图表与安全降级见[界面协议](../frontend/generative-ui.md#怎样接入现有消息)。

## 持续跟进与交付

**四种时态各有归属。** 模型本轮的短期问题留在当前上下文。跨轮的模拟有短期结果版本。长期判断进研究档案。需要未来行动或持续观察时用 Work，补齐 D15 的范围授权。仅连接、仅保存、仅询问一次均不构成订阅。已存在 D15 范围授权时不重复问。没有获准观察来源就不创建伪任务。

**两种可追的起点。** 显式事项走正常接单。D15 可在现有来源授权处或对话中选择来源、字段、对象、触发边界、期限、成本及本人提醒，形成 `work_scope_grant(owner,id,rev,originAction,scope,expiresAt,revokedAt)`。复用已有授权，一份授权对应一个受限的只读观察事项，无需每次发现变化再接单。扩展 `delegated_work` 的来源约束，旧记录保留操作与消息，新范围观察改由带 owner 的授权版外键指向真实确认，两组字段完整且互斥。授权尚无具体论点时 `researchId, rev` 同为空。禁止伪造工具调用、本人发言、Worker 读写权或普通持续执行权。入口和活动均能查看、修正和停止。变更版本先使旧派发失效，再启用当前范围。

1. 受理时冻结主体、论点版本、反证条件原文、可核指标、数据来源和用途、检查窗口、时区、成本、私下交付目标及撤权代次。数值条件写成指标、操作符、阈值、持续期与缺失规则。定性变化以事件候选和引证交给模型分析，可返回「待确认」。模型不能仅靠关键词判定风险事实。
2. 有受权事件源用既有 watch，查询型来源在允许的频率内按市场日历检查。无原生订阅的月、季复盘可在 Work 调度内增加按本地年月和交易日算出的 nextDue，禁止另开调度服务。基线周期以每周为主，晚到两分钟标 MISSED，不能假设已支持按财报触发。时区、夏令时、节假日、重复时刻、月底和无新材料均有回放。
3. 后台不直接调用当前 `financial_analysis`，不读个人历史或私人组合。优先由受限的来源观察者获取已获准的公开变化，Worker 只收到该事项允许的依据和必要摘要。确需后台重算时，新增按 workId、已准字段、固定计算版本和用途逐次授权的纯函数执行路径，与 Web 工具权限分离。该能力未批准或资料不允许时只通知有新文件，私人复算待本人 Web 继续。
4. 在同一短事务内追加已验证事件和 `delegated_work_input`，以既有 `(work_id, source, source_id)` 幂等，source_id 由来源事件、订正版和条件转变确定，进度只推进到已可靠登记的位置。按发行人、事件类别、报告期、原件号和订正关系合并新闻镜像。订正保留独立版本，不能因标题重复而漏报。多个论点共享同一来源检查，仅在同 owner、同私有目的地、读者、许可和时间窗内合并一次有实质差异的提醒。合并交付键由目的地、规范事件版和转变批次确定，关联各 work 的输入，不能只靠包含 workId 的唯一键跨事项去重。冷却只限噪声，不能吞掉订正或越界转变。
5. 通知只包含「改变的事实、影响的判断、还缺什么、出处和下次检查」。条件从未满足到满足只提醒一次，恢复后再次触发另记 transition 序号。长期为真、刷新时间变化和重复抓取不再通知。重试复用同一交付键。发出前重验目标、许可、任务及助手状态。平台结果未知先核已有回执，不承诺网络恰好一次，不盲目重发。
6. 暂停立即停止新派发。停机后的受权事实补收与过期动作补发分开。能查历史的来源从 watermark 带重叠窗口补读、去重、汇总当前仍重要的变化。仅快照的来源记录缺口，不能断言中间没有变化。用户改口、撤权、换密钥或删除时取消后续工作和未发通知，迟到回执仅作许可内的执行事实。助手重置清理相关记忆及访问关系，用户明确另存的文件按其独立归属处理，不从档案自动重建已删除记忆。

## 哪些约束不随模型变化

- **入口不能绕行。** 在 `ConnectorCapabilities` 发现、`ConnectorActions` 执行和实际网络派发前统一检查受限资源，覆盖 `connector_search / describe / call`、原生 `connector_op_*`、审批续接、分页、watch、下载与重试。来源声明只作提示，按服务、字段、真实目标与请求体白名单发出。禁止把用户提问、完整证券集合、组合、论点、来源文件或任意链接塞给搜索及报价接口。D13 关闭网页搜索时不得换工具模拟网页抓取，独立应用按实际授权；明确不联网时仅用本地。财务域不提供任何交易工具，其他连接器也不得代为交易。
- **先分级，再落盘。** `connector_operation.payload/result`、`connector_read`、工具账本、`TurnJournal`、`ConversationHistory`、`recoveryTools`、`StepContext`、分支继承和 `DreamingJobs` 只能持有可用于该目的的内容。`financial_analysis` v1 当轮 SQL 有效不代表来源允许分析。受限响应若不能走现有存储和模型流程，必须在拿到字节前选定受控适配器或拒绝。继续保护已获准的普通连接器能力。
- **流式与引用。** 在模型请求前按真实材料和允许输出决定保护方式。涉及本机受限输入、延续受保护结果或使用需核数值的输出时，禁止未校验内容写入 `ModelRequests` 的 delta、reasoning、错误或事件。普通步骤在发现敏感调用前也没有权获取受限数据。自由分析可用绑定的 claimId 与 nodeId，事实、数值和作者由服务端格式化。不能验证的分析不拼进数字摘要。无证据不作已核判断，无法安全给模型时用本地摘要和明确缺口。
- **资料出口。** 获取数据前就核实来源是否允许送模型、留存、跨境、非展示和派生。模型调用前按真实目标、实际序列化请求体和多模态附件复核。包括重试、压缩、记忆整理、向量化、分析日志、工具参数、搜索词与错误反馈。旧回执先做用途判断。现有通用 MCP 若会先持久化或回传原文，不得用来读不允许相关用途的资料。未知模型条款按不允许传该字段处理。`store=false` 不等于零留存，见 [OpenAI 数据控制](https://developers.openai.com/api/docs/guides/your-data)。DeepSeek 也须按具体服务合同和路由核对。
- **对话本身。** 聊天已经发送的用户原话不能靠结果投影撤回。禁止提示用户粘贴密钥或私人仓位到云模型对话。私人材料可走明确的本地输入和受限附件引用路径。已分类私密文本或来源不得进入外部请求。自由输入无法保证自动识别所有秘密，须明确告诉用户哪些数据会发到哪家模型，不用正则充当隐私保证。
- **提问与确认。** 已授权的本机读取、口径解释、可逆预览和已明确范围的工作直接做。可能改变证券身份、计量基础或读者的关键歧义才追问。新付费、连接、持续观察、长期保留、发送和高风险动作按 [D09、D11、D15、D18](../product-decisions.md#决策台账)核对已有授权和数据权利。禁止交易，不能用审批把它变成一个可开的动作。
- **替换能力。** 研究记录绑定事实、口径、模型与方法版本，不存供应商线程作为真源。更换模型时仅用授权的会话、已定版本和未决问题重组上下文。纯文本模型看不到工具时明确无法实时核验，不能从记忆报现价。新增市场只补交易日历、身份、指标、单位、许可和金样。特殊性确有必要才增加方法。旧计算版本需要保留兼容复算或明确标示不可重现。
- **可删除性。** 指标可直接从已授权事实重算的，不再维护缓存真源。新模型无需的提示、专家角色、视觉模板和冗余检索可以删。授权、时点、输入验证、确定性运算和执行证据不能随模型能力升级而删除。
