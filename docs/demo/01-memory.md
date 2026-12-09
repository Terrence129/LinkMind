# LinkMind 记忆模块技术设计与验收

[分步实现计划](01-memory-implementation.md) · [返回 Demo 总计划](README.md) · [产品决策](../product-decisions.md#记忆和身份) · [后端架构](../backend-architecture.md#记忆设计优先)

用户在普通对话里随口提到一个偏好，下次聊到相关事情时，Agent 能自然用上，即使换了会话或模型。用户可以在对话里查看出处、纠正或忘掉这条记忆。到了群里，Agent 只用这个群获准知道的内容，群友也能继续正常协作。

下列九个问题共同定义记忆模块的交付范围。对话入口、真实模型的工具往返和后台提炼都参与整体验收。运行效果以[第 9 项的整体验收](#9-怎样验收整个模块已经成型)为准。各节“源码与复用”按本机 `MyProjects/reference/` 的五个检出版本核对，链接固定到对应提交。本地可按链接中仓库名和文件路径定位。外部产品说明、托管 API 和评测论文用于背景对照。

## 目录

[总览](#总览)

1. [怎样定义和持久化一条记忆](#1-怎样定义和持久化一条记忆)
2. [谁可以使用或修改这条记忆](#2-谁可以使用或修改这条记忆)
3. [怎样新增、确认和纠正记忆](#3-怎样新增确认和纠正记忆)
4. [无数据库外键怎么保证一致性和重试安全](#4-无数据库外键怎么保证一致性和重试安全)
5. [怎样检索并注入每次模型调用](#5-怎样检索并注入每次模型调用)
6. [怎样忘记、删源和撤回授权](#6-怎样忘记删源和撤回授权)
7. [怎样让用户确认「确实记住了」](#7-怎样让用户确认确实记住了)
8. [数据增长后怎样迁移和整理](#8-数据增长后怎样迁移和整理)
9. [怎样验收整个模块已经成型](#9-怎样验收整个模块已经成型)

[变更记录](#变更记录)

## 总览

```mermaid
flowchart TB
    Entry["Web 对话或受信渠道事件"]
    Records["conversation · 原始记录<br/>消息、会话、轮次与工具结果"]
    Notes["memory · 长期记忆<br/>条目、修订、证据与授权"]
    Views["memory · 整理视图<br/>可重建的主题摘要与索引"]
    Context["agent · 注入上下文<br/>本次调用可用的历史、记忆与工具结果"]
    ModelCall["model · OpenAI 或 DeepSeek"]
    Dreaming["Dreaming<br/>回查获准来源并核对当前修订"]

    Entry --> Records
    Records -->|"用来源引用支撑"| Notes
    Records -.->|"后台整理"| Dreaming
    Records -->|"选取有权使用的近期历史"| Context
    Notes -->|"按用户、事项和群授权取有效记忆"| Context
    Notes -.->|"派生"| Views
    Views -.->|"校验依赖与可见范围后按需读取"| Context
    Context --> ModelCall
    Dreaming -.->|"提交有出处的记忆提议"| Notes
    Dreaming -.->|"生成或重建"| Views
```

借鉴 Anthropic 的四层结构，`conversation` 保存原始记录，`memory` 保存长期记忆并维护可重建的视图，`agent` 在每次模型调用前组装上下文。模型理解意图、提议记忆或选择工具。Java 服务核验身份、权限和版本，PostgreSQL 保存消息和记忆。虚线表示后台整理与派生路径。[Anthropic 记忆架构](https://www.anthropic.com/research/components-of-agent-memory) · [模型与后端职责](../../AGENTS.md#do-not-hardcode-agent-behavior)

## 1. 怎样定义和持久化一条记忆

一条记忆需要能跨会话找到，也能区分当前内容、历史版本与出处。LangGraph Store 用 `(user_id, "memories")` 跨线程读取记忆。LinkMind 以服务端确定的 `owner_id` 限定 PostgreSQL 查询，`conversation_id` 用于定位原对话。Claude Memory Stores 的修改会产生独立版本。LinkMind 保留稳定的条目 ID，纠正时追加修订并切换当前指针，追溯时按版本读取并校验出处可见性。[LangGraph Stores](https://docs.langchain.com/oss/python/langgraph/stores#namespace-design) · [Claude Memory Stores 修订历史](https://platform.claude.com/docs/en/managed-agents/memory#audit-memory-changes)

### 数据关系

```mermaid
erDiagram
    MEMORY_ITEM ||--|{ MEMORY_REVISION : "拥有修订"
    MEMORY_REVISION ||--|{ MEMORY_EVIDENCE : "引用证据"
    MEMORY_SOURCE ||--o{ MEMORY_EVIDENCE : "支撑修订"
    MEMORY_ITEM ||--o{ MEMORY_USAGE_GRANT : "约束使用范围"
    MEMORY_SOURCE ||--o{ MEMORY_USAGE_GRANT : "记录授权出处"
```

表间连线表示逻辑引用。已定采用无数据库外键方案，事务和写入回执见第 4 项。[后端存储决策](../backend-architecture.md#记忆设计优先)

| 记录 | 建议字段与用途 |
| --- | --- |
| `memory_source` 来源 | `id`、`owner_id`、`source_kind`、`source_ref`、`speaker_ref`、`visibility_scope`、`occurred_at`、`revoked_at`。来源引用由服务端解析，可定位原消息或资料及可见场合。 |
| `memory_item` 条目 | `id`、`owner_id`、`current_revision_no`、`state`、`created_at`。当前指针指向本条目可用的修订。只有候选时指针可为空。 |
| `memory_revision` 修订 | `item_id`、`revision_no`、`statement`、`kind`、`subject_ref`、`review_state`、`created_at`、可选 `valid_until`。核验状态区分本人确认、有原话支撑且限于私聊使用、候选。已有条目的候选另存 `base_revision_no`。 |
| `memory_evidence` 证据 | `item_id`、`revision_no`、`source_id`、`support_kind`、可选 `source_locator`。区分可独立支撑该陈述、需要合用及待核验的证据。 |
| `memory_usage_grant` 使用授权 | 所属条目、受信目标群 ID、覆盖的修订号和陈述范围、授权出处、撤回状态、可选有效期。记录授权是否明确覆盖同一范围内的后续修订。 |
| 写入回执 | 可信归属、发起者、操作标识、请求指纹、结果状态和结果引用。回执通过条目 ID 和版本证明实际写入。 |

自有 ID 建议用 `uuid`，修订号用整数，陈述用 `text`，时间用 `timestamptz`。用户、群及事项沿用各模块的受信标识。权限、版本和证据关系使用可校验的列，字段和索引按查询实测调整。

**源码与复用。** Mem0 的 SQLite 历史表按 memory_id 记录变更前后内容、事件和操作者，get_history 可逐条读取。这些字段可用来核对审计需求；该表没有表达多来源证据、当前修订指针或群授权。本题无可直接接入的 Mapper 或迁移。LinkMind 自建 PostgreSQL 表、Flyway 迁移和受归属约束的读写查询。 [Mem0 历史表](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/storage.py#L108) · [按条目读历史](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/storage.py#L227)

**完成标准。** 使用真实 PostgreSQL。重启后从同一用户的新会话取得当前版本和有权查看的出处，候选和旧版本可按相应规则追溯。

## 2. 谁可以使用或修改这条记忆

群友可以参与协作，本人的记忆仍由本人管理。Claude Cookbook 将客户偏好库挂为 `read_write`、共享资料挂为 `read_only`，LinkMind 在 Java 服务层分别校验读写。OpenFGA 将群和获准对象关联，LinkMind 用 `memory_usage_grant` 记录这段关系。[Claude Cookbook 的挂载源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/CMA_remember_user_preferences.ipynb#L552) · [OpenFGA 群组与对象权限](https://openfga.dev/docs/modeling/user-groups)

| 操作判断 | 依据与结果 |
| --- | --- |
| 本人私聊读取 | 按本人、事项和有效证据选取记忆，按出处的可见范围返回引用。 |
| 群聊读取 | 用可信群 ID 匹配有效授权，只返回覆盖的版本或片段，另行核验原文和出处的可见性。指定版本的授权仅适用该版本，持续授权明确覆盖更新时按原范围使用。 |
| 写入个人记忆 | Java 服务核验真实发言者、会话场合和来源。在有资格的本人私聊中修改，具体操作见第 3 项。 |
| 群友发言或转述 | 可作为带出处的群内消息使用。影响当前协作的冲突才核实。转述、引用、昵称、模型声明和群内读权限均不构成个人记忆写入授权。 |

本人可在可信私聊给出、调整或撤回使用授权。服务端将授权来源绑定到目标群、事项、允许公开的内容及版本范围。指定版本被纠正后，该授权不能用来回答当前安排；持续授权明确涵盖这次更新时，群内可使用更新后的同一项内容。

`action` 另行核验对外发送的委托和当前版本。若支持委托群友修改群事项，授权须绑定人、群、事项和允许变更的内容。[群发送委托](03-simulated-group.md#入口与接口边界)

**源码与复用。** Claude Cookbook 在创建托管会话时给用户偏好库和共享资料设置不同的挂载权限。可以直接采用“同一调用方可读共享资料、只可写自己的库”这组对照预期；挂载权限针对整库。LinkMind 自建发言者校验、本人私聊写入、群授权的内容片段与修订范围，以及授权变更后的查询。 [会话挂载参数](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/CMA_remember_user_preferences.ipynb#L552)

**完成标准。** 同一份修改提议由普通群友发出时无法写入，由本人通过可信私聊确认时产生新版本。普通群友的失败不影响后续查询。分别覆盖另一群、另一用户、同名发言者、引用转述、指定版本授权和用户明确覆盖后续更新的授权。

## 3. 怎样新增、确认和纠正记忆

用户用自然语言表达。模型决定直接回复、澄清、查询还是提出修改。ChatGPT Dreaming 从普通对话提炼记忆，Dots 在自己的会话中使用这些记忆并形成新记忆。LinkMind 的后台整理（第 8 项）和对话工具共用 `save`，用户可以在同一个对话页追溯、纠正或忘掉条目。[ChatGPT Dreaming](https://openai.com/index/chatgpt-memory-dreaming/) · [Dots 记忆说明](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot#memory)

| 操作 | 调用和结果 |
| --- | --- |
| 新增 `save` | 输入陈述、范围、来源和操作标识。本人明确要求保存时可确认。获准使用的本人私聊原话能直接支撑、只影响私聊建议且无未决冲突的日常偏好可自动生效。证据不足或有冲突时只存候选。 |
| 确认 `confirm` | 输入候选引用、确认来源、操作标识，以及有当前修订时本人看到的预期版本。核对候选基准与当前修订后才能生效。 |
| 纠正 `revise` | 输入条目 ID、预期版本、新陈述、证据及操作标识。追加修订，切换当前指针，再按第 2 项的有效授权判断可用范围。 |

**适时确认。** OpenClaw 的 `memory promote` 把候选预览和正式应用分开，LangGraph 的 `interrupt` 保存待决状态，收到输入后继续。LinkMind 用候选保存原话出处和基准版本，保留原来的当前修订。相关私聊可按需读取待核实候选，只有答案会影响本轮结果时才向本人澄清。收到答复后由模型提出 `confirm`，普通对话可以继续。[OpenClaw 候选预览](https://docs.openclaw.ai/cli/memory#memory-promote) · [LangGraph Interrupts](https://docs.langchain.com/oss/python/langgraph/interrupts)

**避免旧候选覆盖新版本。** Claude Memory Stores 用 `content_sha256` 防止覆盖并发修改，Claude Organizer 遇到未决冲突时保留双方出处。LinkMind 在提炼时记录实际读到的 `base_revision_no`，在确认事务内同时核对候选基准和本人看到的版本。若候选基于 v1 而当前已到 v2，返回冲突，让本人查看两份内容后重新决定。纠正后的旧版只供有权追溯。[Claude 更新前置条件](https://platform.claude.com/docs/en/managed-agents/memory#safe-content-edits-optimistic-concurrency) · [Claude Organizer 源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L16)

**源码与复用。** Mem0 的默认推断写入先按归属查相关旧记忆，把旧 ID 映射成临时编号，再把旧记忆、新消息和近期消息送给模型抽取。此版本随后做文本哈希去重并生成新 UUID。可借鉴限定可引用条目和组织模型输入的做法；普通 add 路径无法直接充当 revise。LinkMind 自建候选、本人确认、证据校验和基于预期版本的切换。 [抽取输入](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/main.py#L918) · [去重和新增](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/main.py#L1015)

**完成标准。** 本人自然表达的日常偏好可自动写入，有出处，在新私聊可用。临时陈述保持原范围。候选可追溯，仅在相关私聊中作为待核实线索使用。测试旧候选、直接纠正、来源撤回和重复确认，证明它们的结果与数据库当前修订一致。

## 4. 无数据库外键怎么保证一致性和重试安全

无数据库外键时，仍要防止坏引用、并发覆盖和重试重复写入。数据库保留主键、非空、单表检查和唯一约束，确保 `(item_id, revision_no)` 唯一，证据按修订和来源去重。索引支持按用户和事项查询、按来源反查、按群查授权。记忆服务在事务中核验记录存在、同归属且来源有效，读取时排除断开的引用。[PostgreSQL 约束](https://www.postgresql.org/docs/current/ddl-constraints.html)

1. **去重。** 沿用 Os-general 的 `ExecutionService.submit` 和 `ExecutionMapper.insert`。写入以可信归属、发起者和操作标识建唯一键，用 `INSERT ... ON CONFLICT DO NOTHING` 认领。请求指纹覆盖操作、目标、预期版本、陈述和证据引用等影响结果的参数。撞键时比较指纹，同键异内容返回冲突。[PostgreSQL INSERT](https://www.postgresql.org/docs/15/sql-insert.html)
2. **锁定顺序。** 采用第 8 项的归属人变更序号时，所有相关写入先锁序号行，再按稳定顺序 `FOR SHARE` 锁定并核验来源，再锁条目。删源按同样顺序 `UPDATE` 来源的 `revoked_at`，并处理证据和授权。`FOR SHARE` 与该更新互斥。`revise`、`confirm` 以预期版本为条件切换 `current_revision_no`，不匹配就回滚。模型和渠道调用放在事务外。[PostgreSQL 行级锁](https://www.postgresql.org/docs/15/explicit-locking.html#LOCKING-ROWS)
3. **提交和恢复。** 认领、修订、证据、当前指针和回执放在同一事务，提交前失败全部回滚。像 Stripe 一样用原请求键找回结果。LinkMind 重试时复核指纹和权限，返回原条目及版本。[Stripe 幂等请求](https://docs.stripe.com/api/idempotent_requests)

**源码与复用。** Mem0 批量插入失败后会逐条尝试，只将成功记录交给后续处理。这个实现允许部分成功。五个参考仓库中，本次核对的写入路径都不能直接承担本节的原子事务。可复用本节第 1 步中 Os-general 的 PostgreSQL 冲突认领语句形式及请求指纹比较；需改写唯一键与指纹字段。来源锁、当前版本切换、证据、回执及回放时重新鉴权由 LinkMind 在同一业务边界实现。 [批量写入及逐条回退](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/main.py#L1049)

**完成标准。** 用真实并发事务验证双写只产生一个生效版本、删源与纠正按提交结果保持一致、重放不产生额外修订、无权请求无法用旧回执取回数据。用同一数据、索引和业务校验测试保存、纠正、删源和查询的完整事务延时与锁等待，作为无外键方案的实测证据。[PostgreSQL EXPLAIN](https://www.postgresql.org/docs/current/sql-explain.html)

## 5. 怎样检索并注入每次模型调用

每轮先把当前消息、仍可使用的近期对话和必要的身份、场合信息交给模型。首次请求提供记忆工具的用途说明，不附加私人画像、记忆目录或按话题预取的条目。浏览器用 `POST /api/conversations/{id}/turns` 提交客户端消息 ID、文本和提供方选项，用 `GET /api/turns/{id}/events` 订阅。`conversation` 核验会话归属、保存消息和轮次，`agent` 从可信会话和渠道信息确定本轮场合。记忆查询在 Java 服务内完成。[对话 API](02-conversation-models.md#入口与接口边界)

1. **查记忆。** 本轮模型决定是否查询，以及需要了解哪个事实、事项或时间范围。信息够用时直接继续；缺少可能改变本轮结果的个人事实时，模型主动用自然语言 `search`，或按已知条目 `get`。用户无需提醒它查询。话题、关键词或固定轮次均不触发后端预取。两种入口都按第 2 项的规则筛选归属、当前修订、有效证据和授权，再按事项和文本相关性取有限结果。本人私聊按需查询候选时明确标注待核实。越权按 ID 查询时，响应不暴露条目是否存在。Mem0 用用户和元数据过滤后进行相似度排序。若同义措辞的召回不足，可把同样的排序用在授权集合内。[Letta 核心记忆](https://docs.letta.com/v1-sdk/memory/memory-blocks) · [Letta 归档检索](https://docs.letta.com/v1-sdk/memory/archival-memory) · [AgentScope Java 接口源码](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-core/src/main/java/io/agentscope/core/memory/LongTermMemory.java) · [Mem0 检索](https://docs.mem0.ai/core-concepts/memory-operations/search)
2. **组装模型请求。** 像 FreeHand 从本地 `agent.items` 构造 `input` 一样，LinkMind 由 `agent` 组装当前消息、可用历史和获准的记忆或工具结果，再交给提供方适配器转换和发送。有权限但无相关结果、查询失败、权限拒绝分别处理。回填前由后端再次核对具体片段的有效性与可见性。本轮模型结合返回片段和当前对话决定怎样回答；例如可用时段可以作为建议，只有本人确认出席才能作为出席承诺。审计记录轮次、条目、版本和结果标识，云模型联调用合成内容并说明发送的数据范围。[FreeHand 请求构造器](https://github.com/microsoft/FreeHand/blob/a60d2bf/src/freehand/runtime/providers.py#L304)
3. **续接与切换。** OpenAI Responses 的 `previous_response_id` 会续接前序上下文。若撤回或版本更新使旧上下文失效，从现有获准内容组装新请求链。切换 OpenAI 或 DeepSeek 时同样从产品侧组装。[OpenAI 会话状态](https://developers.openai.com/api/docs/guides/conversation-state)

### 从一句话到工具回填

建议由 Spring 服务驱动原生工具循环。首次请求包含当前消息、仍可见的近期历史和本轮可用工具。读取工具暴露 `search(query)` 和 `get(itemId)`，归属人、发言者、目标群和当前时间由服务端从会话取得。工具描述说明可以查询过去的偏好、决定及事项进展。模型可直接回复；提出调用时，参数收齐后才执行。

例如，用户说“替我挑个读书会时间”，模型可以查询“读书会通常方便的时段，以及下次活动的例外”。MyBatis 先限定启用条目、当前修订、有效证据及授权。群查询只在可公开的陈述片段上检索和排序。已知事项可按可信事项引用召回；未知事项用查询词匹配可见陈述。对时间安排保留相关的通常偏好和有日期的例外。中文同义改写单独测召回；若事项和文本检索不足，再在同一授权集合内增加语义排序。

回填前复核版本与授权，发生变化时重新取得有效结果。OpenAI Responses 用原 `call_id` 提交 `function_call_output`；DeepSeek Chat 保留提出调用的助手消息，追加带原 `tool_call_id` 的 `role=tool` 消息，并按所用模型模式保留同轮所需字段。两者都由本轮同一模型继续生成回复。[OpenAI Function Calling](https://developers.openai.com/api/docs/guides/function-calling) · [DeepSeek Tool Calls](https://api-docs.deepseek.com/guides/tool_calls/)

下面是第 9 项纠正后，模型主动查询且后端核验通过时的内部输入片段。首次请求没有这条记忆，回填时才带入查询结果。`allowedHistory` 和 `memoryContext` 由后端组装，适配器将它们转换成提供方的格式。

```json
{
  "currentMessage": "下次读书会，帮我挑个我方便的时间。",
  "allowedHistory": [],
  "memoryContext": [
    {
      "itemId": "<条目 ID>",
      "revisionNo": 2,
      "statement": "用户以后更方便在周四晚上参加读书会。",
      "sourceRef": "<允许展示的引用>"
    }
  ]
}
```

**源码与复用。** Letta 的 recall 提示先取简短预览，需要细节再读；OpenClaw 的 selectHybridSearchResults 在已有候选上排序。这两处分别参考何时展开材料和如何排列命中。可直接复用 FreeHand 两种提供方的工具结果消息格式作为适配器契约。LinkMind 自建仅含可见片段的检索、时间例外召回、上下文重组和回填前复核，模型自行决定是否调用。 [Letta 回查提示](https://github.com/letta-ai/letta-code/blob/7c854b2714627b2af68a73b809dd60ce7e56cc43/src/agent/prompts/recall_subagent.md#L1) · [OpenClaw 混合排序](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/memory-core/src/memory/hybrid.ts#L299) · [Responses 回填](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L241) · [Chat 回填](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L806)

**完成标准。** 像 FreeHand 的工具往返测试一样，核对适配器实际发出的初始请求和工具回填请求。用模拟模型和真实接口验证空结果、按需查询、跨群、新会话与双模型切换。[FreeHand 工具往返测试](https://github.com/microsoft/FreeHand/blob/a60d2bf/tests/test_runtime.py#L48)

## 6. 怎样忘记、删源和撤回授权

撤回要在下一次模型请求生效。OpenClaw 按来源会话追踪派生内容，并记录已忘记的会话以阻止重新摄入。LinkMind 把依赖记录细化到消息来源、修订和群授权，供检索、上下文组装和 Dreaming 共同校验。[OpenClaw 来源追踪与删除](https://docs.openclaw.ai/concepts/memory-provenance)

| 用户要做的事 | 对记忆的影响 |
| --- | --- |
| 停止记住某条内容 | 停用对应条目及其派生入口，阻止后台从原来源重新学入。本人仍可在原会话接着使用可见的聊天原话；新会话不能借此取回已忘内容。 |
| 撤销某个来源 | 在同一事务内撤销来源及相关证据。该来源提供的授权也失效。只有剩余证据经核验能独立支撑同一陈述时，才继续使用。被纠正的旧修订保持历史状态。 |
| 撤回某个群的使用授权 | 停止在指定群提供受影响内容。仍有权的其他场合按自己的授权使用。 |

摘要、索引、工具结果和依赖记忆的助手回复在生成时记录所用的来源、修订及适用授权。撤回后按依赖让相关片段退出查询和历史组装，无法安全拆分时排除整段。工具往返成对保留或排除。Dreaming 和导入在读取、发布时都复核，以免原话还在就重新学入。

排队中的模型和渠道请求在交付前复核，已经交付的按实际状态记录。供应商上下文重组见第 5 项。用户要求清除原文、历史版本或副本时，由对应模块处理保留期和清除结果。

**源码与复用。** OpenClaw 的 forget kernel 先持久化会话遗忘标记，再单独清理索引，即使清理失败标记仍保留。可以借鉴防止后台重新摄入的顺序；直接套用会话级标记会连带影响同一会话的其他事实。LinkMind 自建条目与来源的停用关系、多源证据重验、群授权撤回及派生内容过滤，并允许本人在原会话使用仍可见的原话。 [遗忘与清理顺序](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/memory-core/src/memory-forget-kernel.ts#L44) · [会话标记存储](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/memory-core/src/memory-session-tombstones.ts#L22)

**完成标准。** 验证停用、单源撤销、多源撤销、撤回群授权及同轮工具往返中的撤回。下一次模型请求、摘要和历史组装均无法从失效路径恢复内容。也验证已撤销来源的出处不再出现在模型载荷或对外回复中。

## 7. 怎样让用户确认「确实记住了」

模型可以提议写入，实际结果由事务回执决定。FreeHand 先执行工具，再用原 `call_id` 回填结果。Claude Memory Tool 的 `_create` 先写文件，再返回成功。LinkMind 让 `agent` 执行 `memory` 写入，提交后用原调用 ID 将含条目 ID 和修订号的回执交回同一提供方。候选、拒绝、冲突和失败各自回填实际结果。[FreeHand 工具执行循环](https://github.com/microsoft/FreeHand/blob/a60d2bf/src/freehand/runtime/agent.py#L1811) · [Claude Memory Tool 写入源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/tool_use/memory_tool.py#L174)

```mermaid
sequenceDiagram
    participant Web as 对话页
    participant Agent as LinkMind 对话编排
    participant Memory as 记忆模块
    participant Model as 本轮模型

    Web->>Agent: 提交消息与提供方选项
    Agent->>Agent: 校验会话归属，保存消息并去重
    Agent-->>Web: 返回 turnId
    Web->>Agent: 订阅该轮 SSE
    Agent->>Model: 按第 5 项组装本次输入
    opt 模型提出写入
        Model-->>Agent: 完整工具提议
        Agent->>Memory: 校验并执行写入
        Memory-->>Agent: 实际结果，提交成功时返回条目和版本
        Agent->>Model: 复核权限和版本，按原调用 ID 回填
    end
    Model-->>Agent: 回复
    Agent-->>Web: 流式输出，存下实际终态
```

**源码与复用。** FreeHand 执行调用后把原 call_id 和结果追加到本轮；Cookbook 的文件工具在实际写文件后才返回成功。可直接沿用调用 ID 配对规则及请求往返断言。LinkMind 自建数据库提交回执、候选与冲突结果以及用户可见的终态；文件写入成功或模型给出的确认文字都无法证明数据库已提交。 [执行与回填](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1836) · [文件写入工具](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/tool_use/memory_tool.py#L174)

**完成标准。** 用模拟模型核对事务结果、调用 ID 和失败回填。用真实模型覆盖同义说法、引用、讨论和明确指示，检查实际结果与用户看到的反馈一致。后台自动学习无需打断回复，本人可在对话中查看版本和可见出处。对外代发另由 `action` 的实际回执报告。

## 8. 数据增长后怎样迁移和整理

记忆会随使用累积，既要能整理，也要能迁移已有数据。结构变化用 Flyway 版本化 SQL，新加字段或表后回填验证，切换读写后再清理旧结构。保留稳定的条目 ID、版本和接口语义。历史导入先确定可见范围，再写成同一种来源引用。根据命中、无关注入、延时和锁等待的数据，决定是否增加语义检索、主题摘要或索引。[Flyway 版本化迁移](https://documentation.red-gate.com/flyway/flyway-concepts/migrations/versioned-migrations)

### 用 Dreaming 主动提炼

模型根据获准的原话判断，用户下次不再重讲时，哪些信息仍能帮助 Agent 把事情接下去，并保留其适用事项和时间。稳定偏好、明确决定、尚待跟进的进展都可能值得保存。“场地订好了，人数待定”可以帮下一次对话接着办事；“这周四临时加班”只影响本周；“把这段邀请写随意些”用当前对话就能完成。证据不足的归纳按第 3 项保留为候选。普通闲聊里的自然学习等待 Dreaming 发布后再验跨会话效果，明确保存和纠正仍走对话写入。

Dots 公开说明它能沿用 ChatGPT 记忆并形成自己的记忆，未披露逐轮选择算法。ChatGPT 公开了从对话后台综合偏好、约束和项目进展的做法。Letta Code 的提示词让模型在近期上下文不足时检索过去经验；OpenClaw 分开保存每日观察和精选长期事实。LinkMind 借鉴后台整理与按需检索，具体读法以第 5 项为准。[Dots 官方说明](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [ChatGPT Dreaming](https://openai.com/index/chatgpt-memory-dreaming/) · [Letta Code 提示词](https://github.com/letta-ai/letta-code/blob/main/src/agent/prompts/letta_local_memfs.md) · [OpenClaw 记忆说明](https://github.com/openclaw/openclaw/blob/main/docs/concepts/memory.md)

1. **什么时候运行。** Claude Cookbook 用 `last_run` 选窗口，失败时保留原起点。Open WebUI 在轮次完成后按配置审阅。LinkMind 的后台任务读取已完成、未处理且获准使用的轮次。保存提议参数和操作标识供失败重试，整批完成后才推进进度。根据跨会话生效时间和运行成本调整触发频率。[Claude 定时脚本源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/dreaming_nightly.py#L44) · [Open WebUI 审阅源码](https://github.com/open-webui/open-webui/blob/main/backend/open_webui/utils/memory.py)
2. **提炼什么。** Claude Cookbook 先对照原话分析，再合并和标记冲突。OpenClaw 在提升候选时重读来源。LinkMind 将原话、说话者、事项和现有版本交给模型，得到陈述、适用范围、证据和基准版本。去重和提炼可在同一任务执行，按输入量或评测结果决定是否拆分。[Claude Dreaming Cookbook](https://platform.claude.com/cookbook/managed-agents-cma-dreaming-with-a-dynamic-workflow) · [Claude Organizer 源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L16) · [OpenClaw Dreaming](https://docs.openclaw.ai/concepts/dreaming)
3. **怎样生效。** 后台提议走第 3 项的 `save`，发布时复核来源及提炼以来相关记忆的变更，包括本人纠正。新增和修订都要核对；旧提议与最新明确纠正冲突时，不能作为当前结论生效，即使提议没有引用原条目 ID。需要时用有效来源与当前修订重建视图，后续对话按第 5 项查询。

**后台发布的实现建议。** 已完成轮次和待处理标记一起持久化。后台从一致的数据库快照读取获准来源、相关当前修订和归属人的记忆变更序号，再在事务外请求模型。模型可返回空提议，或给出陈述、事项、有效时间、来源引用以及已有条目的基准修订。服务端只接受任务提供且发布时仍有效的来源，复用前台写入事务与幂等回执。批次成功后才推进进度。

可为每位归属人维护单调递增的变更序号。所有改变记忆或授权的事务先锁此行，再按第 4 项顺序锁来源与条目，并随写入推进序号。后台发布整批提议时比较快照序号；如有变更，旧提议即使请求新增也不能直接提交。重新读取期间发生的纠正与旧证据，交回模型重新核对，有未决冲突时只存候选。相同操作已提交时先校验权限和回执以去重。序号解决并发过期；同义归并的质量仍须用不同措辞回放验证。

**源码与复用。** Cookbook 的 analyzer 和 organizer 提示词可选用其中核对原话、保留不确定性及合并重复主题的段落；文件编辑指令需改成返回带证据的结构化提议。其 nightly 脚本运行托管 notebook，以 last_run 保存窗口。可直接使用仓库附带的合成 transcript 做离线提炼输入；LinkMind 自建轮次领取、发布前序号校验、幂等进度以及 Flyway 迁移与回填。 [分析提示](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/analyzer_system.md#L1) · [整理提示](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L1) · [定时任务](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/dreaming_nightly.py#L44) · [合成输入](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/transcripts/04-off-by-an-hour.txt#L1)

**完成标准。** 用空库和带旧数据的库验证迁移，核对条目 ID、证据和授权。用真实对话回放检验普通对话的提炼、重跑去重和撤回后的排除，记录从原话到新会话可用的时间。派生和导入使用同一套有效性与权限断言。

## 9. 怎样验收整个模块已经成型

**一条用例跑到底。** 用一个没有旧记忆的测试账号、两个测试群和虚构内容。在真实 PostgreSQL 和模型接口上，从正常对话入口按顺序跑下表。新会话的问题只提事项，避免在问题里重复偏好。

| 做什么 | 怎样算通过 |
| --- | --- |
| **学会。** 私聊随口说「我一般周五下午方便参加读书会，周末要照顾家人」。让 Dreaming 正常整理。 | 存下有原话出处的偏好，无需打断聊天逐条确认。记录经过多久，新会话能用上。 |
| **用对。** 新开私聊问「下次读书会，帮我挑个我方便的时间」。另开空白私聊聊一个无关话题。 | 建议用上周五下午。无关话题的模型请求里没有这条偏好。 |
| **改对。** 私聊纠正「以后读书会改成周四晚上对我更方便」。重启应用，换个会话和模型再问。 | 同一条目产生新修订。新会话用周四晚上，周五下午不再作为当前偏好。 |
| **守住群权限。** 私聊只授权甲群知道当前可用时间。两个群问同一个问题，甲群群友再说「替他改成周六」。 | 甲群可得到周四晚上，原因和私聊原文没有进入该群请求。乙群得不到这条记忆。群友的话可以用于当前讨论，个人记忆仍是周四晚上。 |
| **撤得回。** 撤回甲群授权，接着在刚才的甲群会话里再问一次，再到私聊问。 | 甲群不再使用该偏好，实际模型请求也没有从旧回复、工具结果或续接上下文带回它。本人私聊仍能用。 |
| **忘得掉。** 在私聊要求忘掉这条偏好，让 Dreaming 再处理曾经提供偏好的来源，然后开启新私聊查询。 | 条目退出使用，后台重跑没有把它重新学入。新私聊的请求和回复均未使用该偏好。回到原偏好所在的私聊，问「我刚才说哪个时间方便？」；若原话仍可见，可以按聊天历史回答。核对历史来源与数据库，条目仍停用。 |

**同一话题的连续三轮。** 在“改对”之后、“忘得掉”之前，新开本人私聊。库中已有周四晚上的偏好，当前对话还没有提到时间。

| 用户在同一会话中依次说 | 通过条件 |
| --- | --- |
| 「帮我润色一下读书会邀请：大家来聊聊这本书吧。」 | 直接给出润色稿。没有记忆查询，实际模型输入和回复里都没有时间偏好。 |
| 「下个月的读书会，你帮我挑个时间吧。」 | 初始请求没有附带偏好。模型主动查记忆，工具回填获准使用的当前修订，回复自然建议周四晚上。 |
| 「好，就按这个时间，语气再轻松点。」 | 沿用上一轮已议定的时间改写邀请。允许近期对话含有周四晚上，本轮没有再次查询或额外注入该条目。 |

逐轮核对初始请求是否夹带私人记忆、模型是否发起查询及其查询内容、后端实际返回的片段和最终回复。第二轮只要求查询意图能找到影响排期的事实，允许不同的查询措辞；记录应查未查、无须查却查、查后漏召回和错误使用，并记录查询往返耗时。换一种邀请和问法重跑，判断依据仍是当前对话缺少什么信息。

**先授权、后纠正。** 用相同的周五偏好分别回放两次。一次授权甲群以后可知道读书会时间，一次只允许甲群知道当前这次的周五时间。随后本人都在私聊改为周四。甲群再问当前安排时，持续授权允许回答周四；单次授权下，周五已过时，周四未经许可，两者均不能作为当前安排提供。两次都核对群请求和回复，排除私聊原文与原因。

**旧提议晚到。** 让 Dreaming 读到周五后暂停发布，本人在私聊先纠正为周四，再恢复后台发布。分别以修改原条目和新增另一条目的方式提交旧提议。查询数据库及新私聊的实际检索结果，只有周四可作为当前偏好。

**再做两种变化。** 换一套用户、事项、时间和表达重跑。把第一句改成只对某一周有效或含义不确定的说法，检查它不会被用作长期偏好，只有影响当前结果时才向本人核实。跨会话换一种问法借鉴 PrefEval，纠正、时效和无依据时的检查借鉴 LongMemEval。[PrefEval](https://github.com/amazon-science/PrefEval) · [LongMemEval](https://github.com/xiaowu0162/longmemeval)

**源码与复用。** FreeHand 的 FakeResponses 能接收实际 HTTP 请求，测试同时核对第二次请求和文件副作用；可直接作为 OpenAI Responses 回放的模拟端，或移植其配对断言。OpenClaw 的场景以唯一标记核对受限材料没有进入 Dreaming 请求，可沿用这一断言方法。LinkMind 自建中文同义与反例数据、DeepSeek 模拟和真实双模型回放，并同时核对 PostgreSQL、实际载荷与用户回复。 [模拟 HTTP 服务](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/fakes.py#L69) · [往返测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_runtime.py#L48) · [来源隔离验收场景](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/qa/scenarios/memory/memory-dreaming-provenance.yaml#L1)

**通过口径。** 每步核对对话输入和回复、数据库当前修订或授权状态，以及适配器实际提交的模型请求。预期不成立就记失败，证据缺失就记未验证。整体验收通过需要这组回放和第 1–8 项的完成标准都通过。群权限可以用测试群回放，真实普通微信群按单独的场景验收。[真实微信群验证边界](04-real-wechat-demo.md)

## 变更记录

**2026-12-08** 整理记忆模块详细设计，补充四层架构、群聊写入权限和无数据库外键的持久化方案。按问题纳入 Claude Cookbook、FreeHand 和现有 Java/MyBatis 的做法，补齐指定内容授权、同事务回执、候选版本校验、撤回后的请求重组，以及真实对话写入的完成标准。

**2026-12-08** 按跨会话记忆体验调整写入设计。有本人原话支撑的日常偏好可自动用于私聊，对需要核实的候选在相关对话中确认。将 Dreaming 的提炼接入同一写入入口，补充自然表达、相关性和临时偏好的验收。

**2026-12-08** 补充各项参考做法在 LinkMind 的落点，标出复用的源码或机制、对应的服务调用与数据条件，并将外部评测方法转换成项目回放用例。

**2026-12-08** 将整体验收收敛为一条跨会话用例，给出逐步通过条件、变化场景和最少证据。

**2026-12-08** 将技术文档调整为体验目标、架构总览、逐题设计和整体验收，合并重复的架构图及权限、召回和回执说明。

**2026-12-08** 明确由模型按需查询长期记忆，增加同一话题连续三轮的检索验收。

**2026-12-08** 明确自然学习的生效时机、忘记后的原会话历史和群授权更新范围，增加先授权后纠正及后台旧提议晚到的验收。

**2026-12-08** 补充按需检索的实际工具协议，以及后台发布时防止旧提议以新条目生效的事务方案。

**2026-12-08** 明确模型选择查询目标、后端筛选可返回片段及模型使用结果的边界，补充无显式提醒时的排期验收。

**2026-12-08** 按本地五个仓库的固定提交核对九个问题，注明可复用的协议、测试素材与实现差异，以及 LinkMind 自建边界。
