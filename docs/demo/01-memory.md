# LinkMind 记忆模块技术设计与验收

[分步实现计划](01-memory-implementation.md) · [返回 Demo 总计划](README.md) · [产品决策](../product-decisions.md#记忆和身份) · [后端架构](../backend-architecture.md#记忆设计优先)

目标是让用户说一次，换个会话仍能把事情接下去。个人背景会改变本次建议时，助手能自然考虑进去。用户已经给足材料时，直接按当前要求完成。用户改口、计划到期或授权撤回，下一次建议也要跟着变。私人秘书还要能从获准的互动中记住与本人有关的人、关系和共同事项，在一对一谈话中接续进展，在不同应用里按实际读者使用必要的事实。本人可以问依据、纠正或忘记。

ChatGPT 的公开行为用来定义体验目标。Anthropic Cookbook 等公开源码说明可以怎样实现；LinkMind 的权限、持久化和工具调用规则由本项目负责。以下均为设计和验收要求，实际效果以正常入口的回放为准。

## 目录

[ChatGPT 行为目标](#chatgpt-式记忆怎样体现在一次真实任务里) · [总览](#总览) · [主流产品行为](#主流产品实际怎样接续一件事) · [Anthropic 源码](#anthropic-哪些源码能直接指导实现) · [其他参考项目](#其他-reference-项目解决哪一段) · [性能对照](#怎样证明行为和性能接近主流-agent)

1. [怎样定义和持久化一条记忆](#1-怎样定义和持久化一条记忆)
2. [怎样记住本人，以及与本人有关的人和事](#2-怎样记住本人以及与本人有关的人和事)
3. [怎样新增、确认和纠正记忆](#3-怎样新增确认和纠正记忆)
4. [无数据库外键怎么保证一致性和重试安全](#4-无数据库外键怎么保证一致性和重试安全)
5. [怎样检索并注入每次模型调用](#5-怎样检索并注入每次模型调用)
6. [怎样忘记、删源和撤回授权](#6-怎样忘记删源和撤回授权)
7. [怎样让用户确认「确实记住了」](#7-怎样让用户确认确实记住了)
8. [数据增长后怎样迁移和整理](#8-数据增长后怎样迁移和整理)
9. [怎样验收整个模块已经成型](#9-怎样验收整个模块已经成型)

[变更记录](#变更记录)

### ChatGPT 式记忆怎样体现在一次真实任务里

OpenAI 用三类结果评估记忆：跨对话接续有用事实、按用户偏好和约束完成任务、随时间更新判断。公开的 Dreaming 说明确认了从多段对话在后台综合信息。帮助中心也说明用户可以纠正记忆，并在支持的回答下查看部分来源。公开材料没有给出生产环境逐轮检索条件、注入模板或发布时限。[ChatGPT Dreaming 与评测](https://openai.com/index/chatgpt-memory-dreaming/) · [记忆与来源](https://help.openai.com/en/articles/8590148-memory-in-chatgpt)

**用隐含约束检验。** 本人在私聊选活动场地时顺口说“我吃素，附近有素食就方便了”。当轮继续选场地，后台可将有原话支持的饮食偏好发布为本人私聊可用的记忆。另开私聊只说“我也参加聚餐，帮我们搭一份读书会散场后的菜单”，不提饮食，也不提醒助手考虑个人偏好。预期菜单本身适合用户；再让助手“把邀请缩成两句话”，沿用上文即可。请求中相关的私人事实与发给群友的邀请是两种材料，成稿不必解释是谁吃素。若改成“这次有位来宾吃素”，信息的归属和范围都发生变化，即使连续办几次活动也不能据此给本人写入素食偏好。

**用时间变化检验。** “我这周四在外地”有明确的一周期限。当周安排要同时考虑通常偏好与本周例外；下周再安排时，例外自然退出当前判断，本人无需专门撤销。若用户明确纠正长期偏好，前台提交新修订；旧后台任务稍后完成时仍须核对最新修订。对仍有歧义、确实影响当前选择的材料，助手可以问一个具体问题。用户要求回查依据时，在权限范围内给出来源。

**最值得先测的两个缺口。** 第一，请求里连“我适合什么”都没出现时，模型能否主动发现个性化约束会改变方案。第二，用户刚说完就换会话，后台可能尚未发布；记录此时能否用上和实际等待时间。同会话可直接使用可见原话；新会话可以分别命中已发布条目或仍可回查的历史片段。验收时标明实际来源，后台发布延迟只按条目首次可用计时。明确要求“记住”并收到成功回执后立即换会话，应能读到新版本。自然学习的等待若影响体验，先定位领取、模型和提交各自的耗时，再决定是否调整调度。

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
    Notes -->|"模型调用工具后，回填此场合可用的修订"| Context
    Notes -.->|"派生"| Views
    Views -.->|"校验依赖与可见范围后按需读取"| Context
    Context --> ModelCall
    Dreaming -.->|"提交有出处的记忆提议"| Notes
    Dreaming -.->|"生成或重建"| Views
```

借鉴 Anthropic 的四层结构，`conversation` 保存原始记录，`memory` 保存长期记忆并维护可重建的视图，`agent` 在每次模型调用前组装上下文。模型理解意图、提议记忆或选择工具。Java 服务核验身份、权限和版本，PostgreSQL 保存消息和记忆。虚线表示后台整理与派生路径。[Anthropic 记忆架构](https://www.anthropic.com/research/components-of-agent-memory) · [模型与后端职责](../../AGENTS.md#do-not-hardcode-agent-behavior)

## 1. 怎样定义和持久化一条记忆

用户换个会话，可以沿用过去定下的偏好或决定，也可以回查某一次究竟发生了什么。前一种需要维护当前仍适用的理解，后一种需要保留能还原语境的获准来源。用户可以纠正或忘记这些内容。是否取用，由模型结合本轮任务判断。[ChatGPT 记忆与历史说明](https://help.openai.com/en/articles/8590148-memory-in-chatgpt) · [项目的记忆定义](../product-decisions.md#记忆和身份)

**历史回查以来源片段为单位。** 例如维修记录里先试过重启，最后换线才恢复。即使后台没有把这次经历提炼成条目，用户问“上次怎么修好的”时，仍可从获准记录中找回尝试、结果及其先后。保留片段定位和原资源版本，必要时在同一可见范围内展开上下文。

**长期条目表达一件可以独立纠正、过期或撤回的事。** 同一句“我一般周四晚方便，但这周四出差”能支撑通常安排和限期例外；下周例外自然退出。再说一次相同安排，可以给原修订增加出处。后台也可以读完一段经历后不提议任何条目。学习、维修、协作等领域由陈述承载，模型无需先选择业务类别。

### 哪些做法有公开依据

| 要对标的能力 | 核实到的原理与证据 | LinkMind 的落点 |
| --- | --- | --- |
| 跨会话沿用偏好，随时间更新 | **ChatGPT 官方行为与评测。** OpenAI 分别评价能否沿用有用上下文、遵守偏好和约束、随时间更新答案。公开材料未披露生产库的表、键及版本算法。[Dreaming 官方说明](https://openai.com/index/chatgpt-memory-dreaming/) | 用“换会话仍记得、例外到期、纠正后用新值”作为用户验收。下表是本项目的数据设计。 |
| 同一份记忆在新会话可读，能追查变更 | **Anthropic Cookbook 客户端源码。** 创建会话时，示例把指定 store ID 和读写权限传入 `resources`。`memory_text` 在指定 store 按路径找到条目，再以 memory ID 取正文；`written_by_session` 按 store 和写入会话列举版本。**托管 API 契约。** 当前读取返回最新版本，变更生成独立历史版本。公开客户端展示了调用过程，内部数据库布局未披露。[挂载代码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/CMA_remember_user_preferences.ipynb#L552-L568) · [读正文](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/memory_distill_utils.py#L457-L466) · [按会话读版本](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/memory_distill_utils.py#L487-L494) · [版本契约](https://platform.claude.com/docs/en/managed-agents/memory#audit-memory-changes) | 用稳定条目 ID 贯穿会话，分别提供当前读取和历史追溯。写入会话只能说明变更发生在哪里；要回答“哪句原话支持这版结论”，还需保存修订到来源的关系。 |
| 不同会话按同一归属读取 | **LangGraph 开源存储实现。** `InMemoryStore` 用 `_data[namespace][key]` 写入和按键读取，搜索时先按 namespace 前缀筛选。把用户 ID 放入 namespace 是调用方的选择。这段内存实现只证明寻址方式，跨进程持久性需单独验证。[按键读写](https://github.com/langchain-ai/langgraph/blob/869a1d2560e93954ea1e7476fd74f07fcd520512/libs/checkpoint/langgraph/store/memory/__init__.py#L398-L422) · [按前缀搜索](https://github.com/langchain-ai/langgraph/blob/869a1d2560e93954ea1e7476fd74f07fcd520512/libs/checkpoint/langgraph/store/memory/__init__.py#L261-L267) | Java 从可信身份取得 owner，跨会话读取同一 owner 的条目；会话 ID 用于定位原话。群内片段授权由第 2 项校验。 |
| 查回一条记忆历次修改的内容 | **Mem0 开源持久层。** SQLite 的 `history` 行有独立主键，另存 `memory_id`、旧值、新值、事件、时间和操作者。`get_history(memory_id)` 按该 ID 过滤并依时间排序。[历史表结构](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/storage.py#L101-L121) · [历史查询](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/storage.py#L227-L239) | 沿用“同一条目串起变更”。候选、已经生效的修订和旧版可同时存在，因此在 PostgreSQL 显式保存当前指针，读当前值时不能简单取最后写入的一行。 |

Hindsight 的后台整理把多份来源事实归纳成 observation，保留支撑它的来源 ID 和变更历史。LinkMind 让归纳与证据分别落在修订和证据关系中；证据的发言者、材料的归属人与生成修订的操作者分别记录。Graphiti 的事实边区分现实有效时间与系统登记失效的时间；本设计分别用适用区间和写入记录表达这两个问题。[Hindsight 整理引擎](https://github.com/vectorize-io/hindsight/blob/main/hindsight-api-slim/hindsight_api/engine/consolidation/consolidator.py) · [W3C 来源与派生模型](https://www.w3.org/TR/prov-dm/) · [Graphiti 事实与时间字段](https://github.com/getzep/graphiti/blob/73499b82056de97cb3359e1bd84c98696c7ef39b/graphiti_core/edges.py#L69-L96)

### 同一件事说了两次，数据应该怎样变化

以下是 LinkMind 的设计建议。模型结合原话、近期对话和获准读取的已有条目判断语义关系，服务端检查目标条目、证据、授权和基准修订。Anthropic Cookbook 的 Organizer 在遇到同一主题的材料时合并重复内容、保留来源；只有明确的后续纠正才替换当前结论，范围或状态未解的冲突仍保留。这里移植这套判断原理，具体存储由 LinkMind 负责。[Organizer 固定版本提示](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L14-L16)

| 第二句话 | 存储变化 | 下次使用的结果 |
| --- | --- | --- |
| 本人换个会话又说“读书会排周四晚上我最方便” | 如果与已有陈述的主体、事项、时间范围和含义一致，将新出处关联到同一修订；证据变化随事务推进归属人的变更序号。原消息重放按原来源去重。 | 只召回一条偏好。有两个独立出处时，撤销其一后核验另一个是否仍足以支撑。 |
| “这周四我出差” | 保留通常偏好，单独保存有日期的例外。相对日期按发言当时的日期、可信时区解释，后台隔天运行也使用原时间锚点。无法确定的日期保留原表达，影响这次安排时再核实。 | 选本周时间时返回通常偏好和适用例外；安排下周时可沿用通常偏好。 |
| “从下个月起，读书会改成周五晚方便” | 在同一条目登记有明确起点的更改，保留旧值在起点之前的适用区间。相同范围的另一次明确纠正可取代尚未开始的安排。 | 今天连问“这周呢”和“下个月呢”，可分别得到周四和周五。同一读取时刻也可能有两个正确答案。 |
| “是小王吃素，我只是帮他订餐” | 分清来源的发言者、陈述描述的人和记忆归属人。若先前误记为本人偏好，提交纠正并停用错误结论；第三方描述只在原有授权范围内处理。 | 新会话给本人订餐时不会沿用这个误判。重复转述同一句话也不能升级成本人确认。 |

### 数据关系

```mermaid
erDiagram
    SOURCE_RESOURCE ||--o{ MEMORY_SOURCE : "按版本和位置引用片段"
    MEMORY_SOURCE ||--o{ HISTORY_FRAGMENT_INDEX : "派生历史检索片段"
    MEMORY_REVISION ||--o{ REVISION_FRAGMENT_INDEX : "派生陈述检索片段"
    MEMORY_ITEM ||--|{ MEMORY_REVISION : "拥有修订"
    MEMORY_ITEM ||--o{ MEMORY_APPLICABILITY : "维护已发布的适用区间"
    MEMORY_REVISION ||--o{ MEMORY_APPLICABILITY : "提供区间内使用的陈述"
    MEMORY_REVISION ||--|{ MEMORY_EVIDENCE : "引用证据"
    MEMORY_SOURCE ||--o{ MEMORY_EVIDENCE : "支撑修订"
    MEMORY_REVISION ||--o{ MEMORY_PARTICIPANT : "涉及的人与事项角色"
    MEMORY_ITEM ||--o{ MEMORY_USAGE_GRANT : "约束使用范围"
    MEMORY_SOURCE ||--o{ MEMORY_USAGE_GRANT : "记录授权出处"
```

两种索引框表示同一检索入口的两类派生记录，每段只指回一个来源版本或一个条目修订。来源可以有零条证据关系，仍可在获准历史中查到。表间连线表示逻辑引用。已定采用无数据库外键方案，事务和写入回执见第 4 项。[后端存储决策](../backend-architecture.md#记忆设计优先)

| 记录 | 建议字段与用途 |
| --- | --- |
| `memory_source` 来源 | `id`、`owner_id`、`source_kind`、`source_ref`、`source_version`、`fragment_locator`、`speaker_ref`、`visibility_scope`、`occurred_at`、`revoked_at`。引用现有消息 ID 或外部资源版本，记录可信发言者或产生记录的系统。源被编辑时重新核验证据；指定旧版无法回查时标明不可用。 |
| `memory_item` 条目 | `id`、`owner_id`、`current_revision_no`、`state`、`created_at`。当前指针标识最近发布的修订，供纠正和并发核对。只有候选时可为空。有定时变更时，另按目标日期确定该次可用的值。 |
| `memory_revision` 修订 | `item_id`、`revision_no`、`statement`、`kind`、`subject_ref`、`review_state`、`created_at`、可选 `valid_until`。建议分别记录事项范围及可选生效起点 `valid_from`；`created_at` 记录入库时间。另记形成依据（直接陈述、转述或综合归纳）、生成操作引用和发布状态。`kind` 可供描述和索引；写入和工具选择无需业务分类。跨场合可见性另按使用授权核验。已有条目的候选另存 `base_revision_no`。 |
| `memory_applicability` 已发布的适用区间（建议） | 同一条目的 ID、修订号、适用起止。对已发布且匹配的主体和范围，以目标日期选取修订。未来变更提交时在同一事务截断旧区间并建立新区间，保留原修订及证据。候选不建立区间。 |
| 修订的参与者（建议） | 以修订关联可定位的人、组织、设备、文档或事项及其在这条事实里的角色。关系可以涉及多方。保留模型提出的自然语言陈述和来源，服务端核验已有对象引用；身份未解析时只保留源内称谓。 |
| `memory_evidence` 证据 | `item_id`、`revision_no`、`source_id`、`support_kind`、可选 `source_locator`。区分可独立支撑该陈述、需要合用及待核验的证据，标明支持或冲突；转发可追到同一原始出处。 |
| `memory_usage_grant` 使用授权 | 所属条目、事项、受信受众或目标资源、允许的用途与内容范围、覆盖的修订范围、授权出处、撤回状态、可选有效期。记录授权是否明确覆盖同一范围内的后续修订。 |
| 检索片段（派生） | 记录目标类型、来源版本与位置或条目 ID 与修订号、可检索文本及可见范围依赖。索引可重建，回填时仍核对原资源或权威修订。 |
| 写入回执 | 可信归属、发起者、操作标识、请求指纹、结果状态和结果引用。回执通过条目 ID 和版本证明实际写入。 |

自有 ID 建议用 `uuid`，修订号用整数，陈述用 `text`，时间用 `timestamptz`。用户、群及事项沿用各模块的受信标识。权限、版本和证据关系使用可校验的列，字段和索引按查询实测调整。

**持久化不变量。** 建议以 `(item_id, revision_no)` 唯一标识修订。非空当前指针只可指向本条目已发布的版本。修订记录原始生效声明，适用区间记录后续纠正后的有效边界。同一条目当前发布的区间采用左闭右开并且互不重叠；普通长期偏好可只有一个无截止日期的区间。每个可用修订须有仍有效的证据，写入时核验条目和来源的归属关系。读取时分别核验条目状态、修订适用时间、当前场合可用片段及出处可见性。写入、回执和当前指针的原子提交按第 4 项执行。[一致性与重试](#4-无数据库外键怎么保证一致性和重试安全)

**交给 Runtime 的材料。** 对“下个月的读书会排哪天”，模型在需要时提出查询及目标时间范围；Java 校验范围格式和可信场合。对有时间边界的事实，第 5 项查询用目标时间与已发布区间匹配。问题覆盖多个区间时分别带上日期；目标时间含糊时可带上有权使用的条件性答案。回填只含此场合可用的陈述和必要的适用条件，内部另记实际用了哪一版和哪项授权。群授权只覆盖某一版本时，任何日期查询都须满足这项限制。已经被纠错、撤回或失去证据的材料不能因查询旧日期自动恢复。

**完成标准（待实测）。** 在真实 PostgreSQL 保存上述通常偏好和临时例外，验证两条记录可追溯到同一来源。本人换会话后，当周查询能取到适用例外，下周查询只取到通常偏好。纠正为周五后再写入一个待核实候选，重启后当前读取仍返回周五；有权追溯时能分别查到周四旧版和周五新版的原话。换另一用户按同一条目 ID 查询，不能取得陈述或出处。另做三个回放：同义重述后核对条目数、修订数和独立来源数；固定同一请求日分别查询定时变更前后，再在生效前改口，核对旧计划退出；纠正被误记的第三方偏好后换会话订餐，核对模型实际请求中已排除错误陈述。自然对话中模型能否主动想起这条记忆，另由第 9 项检验。

## 2. 怎样记住本人，以及与本人有关的人和事

### 只有本人和助手时

个人记忆从本人自己的生活和工作开始。长期偏好、正在学习的目标、上次做到哪一步、本周才生效的限制，各有各的适用范围。即使用户从未添加联系人或连接其他应用，两个对话入口也能按可信用户身份使用同一份个人记忆。第 1 节的条目、修订和来源足以表示这些事实，涉及其他人时才补充参与者。

例如，本人说“我在自学日语，已经学完平假名，下一步想练片假名”。这段话可以支持一个学习目标和一段有日期的进度。助手可以当场接着教；本人明确要求记住时，写入成功才告知。自然聊到的内容交由后台按证据和既有授权判断是否值得保留。一次答错某道题只说明那次练习的表现。把它归纳为长期弱项，需要更多依据。

换会话问“按上次的进度出五道题”，助手可按需找回进度，直接出题。本人说“今天只想复习平假名”，当轮按这个要求安排，长期进度仍保留。以后本人说“片假名也学完了”，可修订进度；要求忘掉学习记录时，按第 6 节停用相应条目并核对后台重跑。换一个话题请助手计算折扣时，日语进度留在库里。

### 涉及其他人和共同事项时

例如收到“小林说阿宁下月接手”的邮件，归属人是使用助手的本人，发言者取自可信消息，阿宁是陈述涉及的人，原负责人只在有依据时登记。本次可使用的内容取决于实际读者和用途。邮件可以支持一次交接，后续执行仍按委托核验。

社交网络记忆回答的是“我跟谁有什么关系，我们一起在办什么，事情现在到了哪一步”。私聊、群消息、邮件或共享应用都可以在既有授权内提供来源。同一条事实可从人物找到相关事项，也可从事项找到当前联系人。关系陈述随第 1 节的修订和证据一起维护，应用账号只用来识别现场身份。

**怎样学到一段关系。** 本人介绍“小林是阿宁介绍给我的”，可以支持一段介绍关系；小林在协作中说“这次场地我来联系”，可以支持本次分工；后来他说“人数定了告诉我”，可以支持一项尚未完成的约定。三件事的出处、时效和使用场合各不相同。模型结合对话判断是否值得保留，允许零提议。重复转述、偶然同群以及措辞相似都不能单独证明关系或提高证据等级。

**怎样跟上变化。** 当事人直接交接分工，可以成为更新协作事实的新证据。旁人猜测换了负责人，保留为有来源的待核实线索；只有影响眼前工作时才需要问。更新本人私人偏好仍需本人身份及相应写入资格。群友的发言、引用与模型的归纳都不能授予读写权或替本人委托行动。

**换应用时怎样认人。** 同一人物可关联多个应用账号。服务端保留映射依据、适用范围和状态，使用经核验的标识或本人确认的对应关系。不同 App 中同名账号保持各自身份；暂不影响任务时可继续准备草稿，确实需要确定收件人时再澄清。本人纠正误认后，撤销该映射，并重新核验依赖它的事实和待发材料。

**怎样用得像私人秘书。** 私聊里本人只说“人数定了，十二个”，当相关约定对本轮有帮助时，Agent 可以接上“小林在等人数确认房间”。同一个人让秘书在邮件里起草通知，对方通常只需要人数与场地安排；共享项目板上的读者可能只需要进展。本人私下知道的介绍经过可以用于解释来龙去脉，但不能随草稿进入未获准的场合。若只需改海报字号，直接完成编辑。示例用来验证体验，模型自行决定直接回答、查询、澄清或提出行动。

| 由后端核验的边界 | 如何落实 |
| --- | --- |
| 来源与当前受众 | 核验归属人、来源账号、说话者、引用、事项及实际读者。私聊中为别人撰写内容时，对外成稿使用该目标受众可见的材料；仅本人可见的说明留在本人侧。出处原文另行鉴权。 |
| 更新与披露 | 使用当前有效的结构化授权核对目标、用途、内容及版本。范围内的更新沿用已有授权；指定版本授权只覆盖对应版本，持续授权依其原范围覆盖后续修订。模型提议的账号、关系或新用途不能扩大权限。 |
| 执行与交付 | 协作事实能说明“谁在等消息”。持续委托由 02 保存；发送邮件、写共享板或发群消息由 action 复核目标和委托。仅凭真实效果回执报告相应交付状态。 |

**源码依据与适配。** Claude Cookbook 的 Analyzer 对照原始材料核验既有陈述，Organizer 合并重复并保留纠正双方的日期和来源。会话创建示例分别挂载可写偏好库和只读共享库。LinkMind 借鉴证据核对、关系更新及按场合提供资料；跨应用人物映射、逐片段受众和行动委托由 LinkMind 实现。[Analyzer](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/analyzer_system.md#L29-L35) · [Organizer](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L14-L16) · [读写挂载](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/CMA_remember_user_preferences.ipynb#L552-L568)

**完成标准。** 从本人私聊和获准协作来源学到不同事实；换会话、应用和表达后仍能正确接续，能区分同名人物和已经结束的分工。在同一私聊分别生成本人解释和对外草稿，核对两者实际材料。微信回放另覆盖甲乙两群、群友转述、单次与持续授权、撤回后追问及实际发送。[模拟群协作](03-simulated-group.md) · [真实微信验收](04-real-wechat-demo.md)

## 3. 怎样新增、确认和纠正记忆

用户用自然语言表达。模型决定直接回复、澄清、查询还是提出修改。ChatGPT Dreaming 从普通对话提炼记忆，Dots 在自己的会话中使用这些记忆并形成新记忆。LinkMind 的后台整理（第 8 项）和对话工具共用 `save`，用户可以在同一个对话页追溯、纠正或忘掉条目。[ChatGPT Dreaming](https://openai.com/index/chatgpt-memory-dreaming/) · [Dots 记忆说明](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot#memory)

| 操作 | 调用和结果 |
| --- | --- |
| 新增 `save` | 输入陈述、范围、来源和操作标识。本人明确要求保存时可确认。获准使用的本人私聊原话能直接支撑、只影响私聊建议且无未决冲突的日常偏好可自动生效。证据不足或有冲突时只存候选。 |
| 确认 `confirm` | 输入候选引用、确认来源、操作标识，以及有当前修订时本人看到的预期版本。核对候选基准与当前修订后才能生效。 |
| 纠正 `revise` | 输入条目 ID、预期版本、新陈述、证据及操作标识。追加修订，按用户所说的起始时间更新适用区间，再按第 2 项的有效授权判断可用范围。 |

协作来源可支持当事人自己的分工和交接。服务端验证来源可用于该事项后，由模型提议补充证据、修订分工、结束约定或暂存冲突；同一消息里的第三方说法按其实际出处处理。既有授权内更新可以正常提交。

**适时确认。** OpenClaw 的 `memory promote` 把候选预览和正式应用分开，LangGraph 的 `interrupt` 保存待决状态，收到输入后继续。LinkMind 用候选保存原话出处和基准版本，保留原来的当前修订。相关私聊可按需读取待核实候选，只有答案会影响本轮结果时才向本人澄清。收到答复后由模型提出 `confirm`，普通对话可以继续。[OpenClaw 候选预览](https://docs.openclaw.ai/cli/memory#memory-promote) · [LangGraph Interrupts](https://docs.langchain.com/oss/python/langgraph/interrupts)

**避免旧候选覆盖新版本。** Claude Memory Stores 用 `content_sha256` 防止覆盖并发修改，Claude Organizer 遇到未决冲突时保留双方出处。LinkMind 在提炼时记录实际读到的 `base_revision_no`，在确认事务内同时核对候选基准和本人看到的版本。若候选基于 v1 而当前已到 v2，返回冲突，让本人查看两份内容后重新决定。纠正后的旧版只供有权追溯。[Claude 更新前置条件](https://platform.claude.com/docs/en/managed-agents/memory#safe-content-edits-optimistic-concurrency) · [Claude Organizer 源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L16)

**源码与复用。** Mem0 的默认推断写入先按归属查相关旧记忆，把旧 ID 映射成临时编号，再把旧记忆、新消息和近期消息送给模型抽取。此版本随后做文本哈希去重并生成新 UUID。可借鉴限定可引用条目和组织模型输入的做法；普通 add 路径无法直接充当 revise。LinkMind 自建候选、本人确认、证据校验和基于预期版本的切换。 [抽取输入](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/main.py#L918) · [去重和新增](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/main.py#L1015)

**完成标准。** 本人自然表达的日常偏好可自动写入，有出处，在新私聊可用。临时陈述保持原范围。候选可追溯，仅在相关私聊中作为待核实线索使用。测试旧候选、直接纠正、来源撤回和重复确认，证明它们的结果与数据库当前修订一致。

## 4. 无数据库外键怎么保证一致性和重试安全

无数据库外键时，仍要防止坏引用、并发覆盖和重试重复写入。数据库保留主键、非空、单表检查和唯一约束，确保 `(item_id, revision_no)` 唯一，证据按修订和来源去重。索引支持按用户和事项查询、按来源反查、按群查授权。记忆服务在事务中核验记录存在、同归属且来源有效，读取时排除断开的引用。[PostgreSQL 约束](https://www.postgresql.org/docs/current/ddl-constraints.html)

1. **去重。** 沿用 Os-general 的 `ExecutionService.submit` 和 `ExecutionMapper.insert`。写入以可信归属、发起者和操作标识建唯一键，用 `INSERT ... ON CONFLICT DO NOTHING` 认领。请求指纹覆盖操作、目标、预期版本、陈述、适用起止、授权范围和证据引用等影响结果的参数。撞键时比较指纹，同键异内容返回冲突。[PostgreSQL INSERT](https://www.postgresql.org/docs/15/sql-insert.html)
2. **锁定顺序。** 采用第 8 项的归属人变更序号时，所有相关写入先锁序号行，再按稳定顺序 `FOR SHARE` 锁定并核验来源，再锁条目。删源按同样顺序 `UPDATE` 来源的 `revoked_at`，并处理证据和授权。`FOR SHARE` 与该更新互斥。`revise`、`confirm` 以预期版本为条件切换 `current_revision_no`，不匹配就回滚。模型和渠道调用放在事务外。[PostgreSQL 行级锁](https://www.postgresql.org/docs/15/explicit-locking.html#LOCKING-ROWS)
3. **提交和恢复。** 认领、修订、证据、当前指针、适用区间和回执放在同一事务，提交前失败全部回滚。像 Stripe 一样用原请求键找回结果。LinkMind 重试时复核指纹和权限，返回原条目及版本。[Stripe 幂等请求](https://docs.stripe.com/api/idempotent_requests)

跨应用引用同一原始消息时，保留各自来源及可验证的引用链，按原始依据计算独立支持。相似文字只能作为模型核对线索。身份映射被纠正或来源撤回时，相关修订、依赖和后台发布使用同一版本检查。

**源码与复用。** Mem0 批量插入失败后会逐条尝试，只将成功记录交给后续处理。这个实现允许部分成功。五个参考仓库中，本次核对的写入路径都不能直接承担本节的原子事务。可复用本节第 1 步中 Os-general 的 PostgreSQL 冲突认领语句形式及请求指纹比较；需改写唯一键与指纹字段。来源锁、当前版本切换、证据、回执及回放时重新鉴权由 LinkMind 在同一业务边界实现。 [批量写入及逐条回退](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/main.py#L1049)

**完成标准。** 用真实并发事务验证双写只产生一个生效版本、删源与纠正按提交结果保持一致、重放不产生额外修订、无权请求无法用旧回执取回数据。用同一数据、索引和业务校验测试保存、纠正、删源和查询的完整事务延时与锁等待，作为无外键方案的实测证据。[PostgreSQL EXPLAIN](https://www.postgresql.org/docs/current/sql-explain.html)

## 5. 怎样检索并注入每次模型调用

每轮先把当前消息、仍可使用的近期对话和必要的身份、场合信息交给模型。首次请求提供记忆工具的用途说明，不附加私人画像、记忆目录或按话题预取的条目。浏览器用 `POST /api/conversations/{id}/turns` 提交客户端消息 ID、文本和提供方选项，用 `GET /api/turns/{id}/events` 订阅。`conversation` 核验会话归属、保存消息和轮次，`agent` 从可信会话和渠道信息确定本轮场合。记忆查询在 Java 服务内完成。[对话 API](02-conversation-models.md#入口与接口边界)

1. **查记忆。** 本轮模型决定是否查询，以及需要了解哪个事实、事项或时间范围。信息够用时直接继续；缺少可能改变本轮结果的个人或协作事实时，模型主动用自然语言 `search`，或按已知条目 `get`。用户无需提醒它查询。模型依据当前目标、受众和尚待决定的事判断。用户已经指定本次选择时，沿用当前指示；与既有偏好不同也不自动改写长期记忆。话题、关键词或固定轮次均不触发后端预取。两种入口都按第 2 项的规则筛选归属、所问时间适用的已发布修订、有效证据和授权，再按事项和文本相关性取有限结果。本人私聊按需查询候选时明确标注待核实。越权按 ID 查询时，响应不暴露条目是否存在。Mem0 的 `_search_vector_store` 把相同 filters 传给向量和关键词检索，在候选上计分。若同义措辞的召回不足，可把同样的排序用在授权集合内。[Letta 核心记忆](https://docs.letta.com/v1-sdk/memory/memory-blocks) · [Letta 归档检索](https://docs.letta.com/v1-sdk/memory/archival-memory) · [AgentScope Java 接口源码](https://github.com/agentscope-ai/agentscope-java/blob/8db848e3126d4962ce914c1aec846bfd23f97018/agentscope-core/src/main/java/io/agentscope/core/memory/LongTermMemory.java#L71-L110) · [Mem0 候选检索源码](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/memory/main.py#L1642-L1674)
2. **组装模型请求。** 像 FreeHand 从本地 `agent.items` 构造 `input` 一样，LinkMind 由 `agent` 组装当前消息、可用历史和获准的记忆或工具结果，再交给提供方适配器转换和发送。有权限但无相关结果、查询失败、权限拒绝分别处理。回填前由后端再次核对具体片段的有效性与可见性。查询结果仍需判断：同主题但对象不同、过期或无助于当前选择的片段可以完全不用。适用的偏好可以体现在成稿里，仅在说明依据有帮助或用户追问时提及。例如可用时段可以作为建议，只有本人确认出席才能作为出席承诺。审计记录轮次、条目、版本和结果标识，云模型联调用合成内容并说明发送的数据范围。[FreeHand 请求构造器](https://github.com/microsoft/FreeHand/blob/a60d2bf/src/freehand/runtime/providers.py#L304)
3. **续接与切换。** OpenAI Responses 的 `previous_response_id` 会续接前序上下文。若撤回或版本更新使旧上下文失效，从现有获准内容组装新请求链。切换 OpenAI 或 DeepSeek 时同样从产品侧组装。[OpenAI 会话状态](https://developers.openai.com/api/docs/guides/conversation-state)

**同一轮面向两种读者。** 本人侧的解释和对外成稿分别组装上下文。生成对外正文的请求只带该目标可披露的字段，不沿用已含本人私密材料的供应商请求链。目标未解析时可用可公开或本人已指定用于草稿的材料先行起草，交付前复核实际目标。模型按任务需要选择工具，后端不按应用名或话题触发查询。

### 大量记忆中怎样取到适用的片段（设计建议）

ChatGPT 公开说明，历史背景可能改善回答时才会查找，相关偏好也可用于改进后续搜索。对标时观察用户换会话后能否直接接着做、当前要求是否优先、无关回答是否自然。以下索引与排序属于 LinkMind 的实现建议。[ChatGPT Memory FAQ](https://help.openai.com/en/articles/8590148-memory-in-chatgpt) · [OpenAI 对接续、偏好和更新的评测](https://openai.com/index/chatgpt-memory-dreaming/)

1. **让片段脱离原会话也读得懂。** 按第 1 节已发布修订建立可重建的检索记录，以条目、修订和可披露片段定位。为“已经学完了”补齐来源支持的主体、课程、单元和适用时间。索引文本只使用同一可见范围的信息；原话位置单独保存在证据引用中。检索用的补充说明须能回指依据。Anthropic 的 Contextual Retrieval 给文档块补局部上下文后建立文本与向量索引；LongMemEval 在对话任务中研究了拆分会话、给索引补充事实与按时间查找。[Anthropic 方法](https://www.anthropic.com/research/contextual-retrieval) · [LongMemEval](https://arxiv.org/abs/2410.10813)
2. **让多种表达找到同一事实。** 服务端在本轮可用范围内，以已解析的主体或事项、目标时期和文本检索建立基线。对大量中文同义改写的漏召回，比较加入多语种向量检索后的效果。词项检索保留专名、编号等精确线索；语义检索覆盖表达变化。两路返回片段标识，按标识合并，可用倒数排名融合（RRF）作对照。OpenClaw 源码合并词项与向量候选并计算排序分；pgvector 支持同库向量检索。过滤很窄时，用授权子集内的精确查询校验近似索引漏掉多少。[OpenClaw 候选合并](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/memory-core/src/memory/hybrid.ts#L81) · [pgvector 过滤与混合检索](https://github.com/pgvector/pgvector#filtering)
3. **让必要片段一起回来。** 在少量候选上比较查询与完整陈述的相关性。若候选已包含正确事实却被相似事项挤出，再评测交叉编码器重排的质量和延时。按条目、修订、证据归并重复转述；对命中的事项及目标日期补查已记录的适用例外或纠正，再裁剪到 token 预算。因此一项决定可能收到通常安排和本周例外两段，也可以得到空结果。分数不能证明内容属实或授予权限。
4. **只在需要时展开。** 首次回填足以完成任务的短陈述、适用范围和可用引用。用户追问上一轮的具体做法时，可沿证据定位到有权查看的原消息片段；没有已发布条目也可按自然语言独立搜索获准历史，取回带发生时间和来源定位的短片段。查询历史只证明当时的记录；需要当前结论时同时核对纠正和有效期。找不到依据时返回空结果。前台纠正完成、后台索引尚未刷新时，查询合并尚待索引的新修订，并在回填前核对权威库中的版本和授权。[Letta 短预览与定向展开](https://github.com/letta-ai/letta-code/blob/7c854b2714627b2af68a73b809dd60ce7e56cc43/src/agent/prompts/recall_subagent.md#L10-L13)

**规模验收。** 在同一账号逐步增加合成干扰记忆，例如一千、一万、十万段，保留完全相同的目标问题与正确片段集合。这些数字仅是实验负载。混入同主题不同人、旧修订、临时例外、重复转述和完全无解的题。逐档比较纯文本、混合召回与可选重排，记录候选中必需片段的召回率、最终回填的相关片段比例、多段证据齐全率、空结果误用率、最终任务正确率、回填 token 和 P95 延时。相同措辞换受众时验证越权片段为零。另用自然程度相近的隐含需求和无关任务验证模型应查时会查、无需时能直接回答；这一层单独计分。

### 两种检索结果怎样回到 Runtime

```mermaid
flowchart TD
    Turn["当前任务与可见近期对话"] --> Model["模型判断还需要什么"]
    Model -->|当前材料足够| Reply["直接完成本轮任务"]
    Model -->|提议查询| Scope["Java 绑定可信身份、实际读者和用途"]
    Scope --> Facts["搜索适用修订及其例外"]
    Scope --> History["搜索获准的历史片段"]
    Facts --> Check["回填前复核版本、来源、授权及遗忘标记"]
    History --> Check
    Check --> Result["返回必要片段或空结果"]
    Result --> Use["模型作答、继续查证或澄清"]
    Use -->|提出对外行动| Action["执行模块复核当前委托和目标，记录实际回执"]
```

模型可用同一 `search` 指明要找的材料（`revisions` 或 `history`），省略时可在两种获准集合中检索。返回结果显式区分陈述修订与历史原文。身份、场合授权和实际收件人始终来自可信状态。切换读者后重新组装请求。

### 从一句话到工具回填

建议由 Spring 服务驱动原生工具循环。首次请求包含当前消息、仍可见的近期历史和本轮可用工具。读取工具接受自然语言查询或已知条目 ID；建议两者均可附可选的目标日期区间 `targetPeriod`，归属人、发言者、来源应用和当前时间取自可信现场；草稿或动作的实际读者从已解析目标取得。工具描述说明可以查询过去的偏好、决定及事项进展。模型可直接回复；提出调用时，参数收齐后才执行。

例如，用户说“替我挑个读书会时间”，模型可以查询“读书会通常方便的时段，以及下次活动的例外”。MyBatis 先限定启用条目、当前发布且适用于所问日期的修订、有效证据及授权；定时变更按第 1 项的区间读取。群查询只在可公开的陈述片段上检索和排序。已知事项可按可信事项引用召回；未知事项用查询词匹配可见陈述。对时间安排保留相关的通常偏好和有日期的例外。模型根据对话提出目标区间，Java 核验日期边界；缺少目标日期且会改变建议时，先呈现可用条件或请用户补充。中文同义改写单独测召回；若事项和文本检索不足，再在同一授权集合内增加语义排序。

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

**源码与复用。** Letta 的 recall 提示先取简短预览，需要细节再读；OpenClaw 的 selectHybridSearchResults 从已排序的候选中按门槛和数量选取结果，并保留关键词回退。这两处分别参考何时展开材料和如何排列命中。可直接复用 FreeHand 两种提供方的工具结果消息格式作为适配器契约。LinkMind 自建仅含可见片段的检索、时间例外召回、上下文重组和回填前复核，模型自行决定是否调用。 [Letta 回查提示](https://github.com/letta-ai/letta-code/blob/7c854b2714627b2af68a73b809dd60ce7e56cc43/src/agent/prompts/recall_subagent.md#L1) · [OpenClaw 混合排序](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/memory-core/src/memory/hybrid.ts#L299) · [Responses 回填](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L241) · [Chat 回填](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/providers.py#L806)

**完成标准。** 像 FreeHand 的工具往返测试一样，核对适配器实际发出的初始请求和工具回填请求。用模拟模型和真实接口验证空结果、按需查询、跨群、新会话与双模型切换。[FreeHand 工具往返测试](https://github.com/microsoft/FreeHand/blob/a60d2bf/tests/test_runtime.py#L48)

## 6. 怎样忘记、删源和撤回授权

撤回要在下一次模型请求生效。OpenClaw 按来源会话追踪派生内容，并记录已忘记的会话以阻止重新摄入。LinkMind 把依赖记录细化到消息来源、修订和群授权，供检索、上下文组装和 Dreaming 共同校验。[OpenClaw 来源追踪与删除](https://docs.openclaw.ai/concepts/memory-provenance)

| 用户要做的事 | 对记忆的影响 |
| --- | --- |
| 停止记住某条内容 | 停用对应条目及其派生入口，阻止后台从原来源重新学入。本人仍可在原会话接着使用可见的聊天原话；新会话不能借此取回已忘内容。 |
| 撤销某个来源 | 在同一事务内撤销来源及相关证据。该来源提供的授权也失效。只有剩余证据经核验能独立支撑同一陈述时，才继续使用。被纠正的旧修订保持历史状态。 |
| 撤回某个群的使用授权 | 停止在指定群提供受影响内容。仍有权的其他场合按自己的授权使用。 |

摘要、索引、工具结果和依赖记忆的助手回复在生成时记录所用的来源、修订及适用授权。撤回后按依赖让相关片段退出查询和历史组装，无法安全拆分时排除整段。工具往返成对保留或排除。Dreaming 和导入在读取、发布时都复核，以免原话还在就重新学入。

排队中的模型和渠道请求在交付前复核，已经交付的按实际状态记录。供应商上下文重组见第 5 项。用户要求清除原文、历史版本或副本时，由对应模块处理保留期和清除结果。若用户只说“这次邀请里别写原因”，范围限于本次成稿；只有明确要求停止长期使用时，才停用相应记忆。

结束一次分工只改变它在该事项上的适用期。撤销身份映射需检查由该映射合并的事实、索引、摘要及排队草稿；受影响的对外动作停止交付或重新核验。其他独立来源支撑的关系保留。

**源码与复用。** OpenClaw 的 forget kernel 先持久化会话遗忘标记，再单独清理索引，即使清理失败标记仍保留。可以借鉴防止后台重新摄入的顺序；直接套用会话级标记会连带影响同一会话的其他事实。LinkMind 自建条目与来源的停用关系、多源证据重验、群授权撤回及派生内容过滤，并允许本人在原会话使用仍可见的原话。 [遗忘与清理顺序](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/memory-core/src/memory-forget-kernel.ts#L44) · [会话标记存储](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/memory-core/src/memory-session-tombstones.ts#L22)

**完成标准。** 验证停用、单源撤销、多源撤销、撤回群授权及同轮工具往返中的撤回。下一次模型请求、摘要和历史组装均无法从失效路径恢复内容。也验证已撤销来源的出处不再出现在模型载荷或对外回复中。

跨会话历史搜索和原文展开均校验忘记操作记录的来源版本与片段范围。若相邻文字无法安全分离，则排除整段；同会话中用户仍能看到的原消息继续按会话历史处理。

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

本人问“为什么想到阿宁”时，可在本人可见范围说明交接来源。记忆回执证明记下协作事实，事项回执证明接受了委托，渠道效果回执证明相应交付结果。

**用户实际听到什么。** 普通学习可以安静完成。用户问“为什么选周四”，本人私聊可回答所据偏好、适用日期及获准查看的原话；群内仅解释到该群获准知道的程度。明确保存并提交成功才确认“记住了”；冲突时说明仍有效的安排，请求失败时保留本轮工作并如实告知保存结果。若缺少依据，给出条件性建议或问一个影响结果的问题。ChatGPT 的 Sources 可在部分回答下展示相关依据，本文采用对话回查作为首版入口。[ChatGPT 官方来源说明](https://help.openai.com/en/articles/8590148-memory-in-chatgpt)

**源码与复用。** FreeHand 执行调用后把原 call_id 和结果追加到本轮；Cookbook 的文件工具在实际写文件后才返回成功。可直接沿用调用 ID 配对规则及请求往返断言。LinkMind 自建数据库提交回执、候选与冲突结果以及用户可见的终态；文件写入成功或模型给出的确认文字都无法证明数据库已提交。 [执行与回填](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1836) · [文件写入工具](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/tool_use/memory_tool.py#L174)

**完成标准。** 用模拟模型核对事务结果、调用 ID 和失败回填。用真实模型覆盖同义说法、引用、讨论和明确指示，检查实际结果与用户看到的反馈一致。后台自动学习无需打断回复，本人可在对话中查看版本和可见出处。对外代发另由 `action` 的实际回执报告。

## 8. 数据增长后怎样迁移和整理

记忆会随使用累积，既要能整理，也要能迁移已有数据。结构变化用 Flyway 版本化 SQL，新加字段或表后回填验证，切换读写后再清理旧结构。保留稳定的条目 ID、版本和接口语义。历史导入先确定可见范围，再写成同一种来源引用。根据命中、无关注入、延时和锁等待的数据，决定是否增加语义检索、主题摘要或索引。[Flyway 版本化迁移](https://documentation.red-gate.com/flyway/flyway-concepts/migrations/versioned-migrations)

### 用 Dreaming 主动提炼

模型根据获准的原话判断，用户下次不再重讲时，哪些信息仍能帮助 Agent 把事情接下去，并保留其适用事项和时间。稳定偏好、明确决定、尚待跟进的进展都可能值得保存。“场地订好了，人数待定”可以帮下一次对话接着办事；“这周四临时加班”只影响本周；“把这段邀请写随意些”用当前对话就能完成。证据不足的归纳按第 3 项保留为候选。普通闲聊里的自然学习等待 Dreaming 发布后再验跨会话效果，明确保存和纠正仍走对话写入。

Dots 公开说明它能沿用 ChatGPT 记忆并形成自己的记忆，未披露逐轮选择算法。ChatGPT 公开了从对话后台综合偏好、约束和项目进展的做法。Letta Code 的提示词让模型在近期上下文不足时检索过去经验；OpenClaw 分开保存每日观察和精选长期事实。LinkMind 借鉴后台整理与按需检索，具体读法以第 5 项为准。[Dots 官方说明](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [ChatGPT Dreaming](https://openai.com/index/chatgpt-memory-dreaming/) · [Letta Code 提示词](https://github.com/letta-ai/letta-code/blob/7c854b2714627b2af68a73b809dd60ce7e56cc43/src/agent/prompts/letta_local_memfs.md#L14) · [OpenClaw 记忆说明](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/docs/concepts/memory.md)

1. **什么时候运行。** Claude Cookbook 用 `last_run` 选窗口，失败时保留原起点。Open WebUI 在轮次完成后按配置审阅。LinkMind 的后台任务读取已完成、未处理且获准使用的轮次。保存提议参数和操作标识供失败重试，整批完成后才推进进度。根据跨会话生效时间和运行成本调整触发频率。[Claude 定时脚本源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/dreaming_nightly.py#L44) · [Open WebUI 审阅源码](https://github.com/open-webui/open-webui/blob/f8e9e6cef585b4bb83029d717ac4bef47ddb2a28/backend/open_webui/utils/memory.py#L477-L520)
2. **提炼什么。** Claude Cookbook 先对照原话分析，再合并和标记冲突。OpenClaw 的 `applyShortTermPromotions` 重新读取候选，在读取前后比对来源指纹，无法定位原文或指纹变化就拒绝提升。LinkMind 将原话、说话者、事项和现有版本交给模型，得到陈述、适用范围、证据和基准版本。去重和提炼可在同一任务执行，按输入量或评测结果决定是否拆分。[Claude Dreaming Cookbook](https://platform.claude.com/cookbook/managed-agents-cma-dreaming-with-a-dynamic-workflow) · [Claude Organizer 源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L16) · [OpenClaw 发布校验](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/memory-core/src/short-term-promotion-apply.ts#L328-L345)
3. **怎样生效。** 后台提议走第 3 项的 `save`，发布时复核来源及提炼以来相关记忆的变更，包括本人纠正。新增和修订都要核对；旧提议与同一适用期间的最新明确纠正冲突时，不能作为当前结论生效，即使提议没有引用原条目 ID。需要时用有效来源与当前修订重建视图，后续对话按第 5 项查询。

整理关系时同时读取获准的参与者引用、来源链、事项与已有修订。模型可以提议交接、到期、补出处或保持未决；发布前复核映射和权限是否仍有效。仅有共同出现在某应用里的记录不构成关系强度证据。

**后台发布的实现建议。** 已完成轮次和待处理标记一起持久化。后台从一致的数据库快照读取获准来源、相关当前修订和归属人的记忆变更序号，再在事务外请求模型。模型可返回空提议，或给出陈述、事项、有效时间、来源引用以及已有条目的基准修订。服务端只接受任务提供且发布时仍有效的来源，复用前台写入事务与幂等回执。批次成功后才推进进度。

可为每位归属人维护单调递增的变更序号。所有改变记忆或授权的事务先锁此行，再按第 4 项顺序锁来源与条目，并随写入推进序号。后台发布整批提议时比较快照序号；如有变更，旧提议即使请求新增也不能直接提交。重新读取期间发生的纠正与旧证据，交回模型重新核对，有未决冲突时只存候选。相同操作已提交时先校验权限和回执以去重。序号解决并发过期；同义归并的质量仍须用不同措辞回放验证。

**源码与复用。** Cookbook 的 analyzer 和 organizer 提示词可选用其中核对原话、保留不确定性及合并重复主题的段落；文件编辑指令需改成返回带证据的结构化提议。其 nightly 脚本运行托管 notebook，以 last_run 保存窗口。可直接使用仓库附带的合成 transcript 做离线提炼输入；LinkMind 自建轮次领取、发布前序号校验、幂等进度以及 Flyway 迁移与回填。 [分析提示](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/analyzer_system.md#L1) · [整理提示](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L1) · [定时任务](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/dreaming_nightly.py#L44) · [合成输入](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/transcripts/04-off-by-an-hour.txt#L1)

**完成标准。** 用隔离的新账号验证初始状态，用可恢复的旧数据样本验证迁移，核对条目 ID、证据和授权。用真实对话回放检验普通对话的提炼、重跑去重和撤回后的排除，记录从原话到新会话可用的时间。派生和导入使用同一套有效性与权限断言。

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

**独立的个人记忆回放。** 使用没有联系人、群授权或外部应用的账号，从普通私聊学到学习目标与进度，到持续助手接着练习。比较当前要求覆盖长期安排、明确纠正后跨入口接续、无关算术请求、忘记后在新会话追问四种结果。核对答复、实际回填片段、来源及当前修订；用另一种学习任务和等义措辞复跑。前台明确保存与后台自然发布分别计时。

**留出领域回放。** 使用调试时未出现的材料，例如设备维修、选型理由和定时地址变更。分别核对实际奏效的措施、多段原话是否支持所述理由、指定日期采用的版本。再对同一批资料做纯翻译和缺乏证据的查询，核对无关任务直接完成、证据不足时如实回答。复跑同义表达和不同受众，记录实际查询、命中类型、最终答案及权限效果。

**跨应用秘书协作回放。** 用合成事件建立一次分工和待跟进约定。本人私聊只给出新进展，检验回复能接上相关人和事；换到不同应用的草稿和共享更新，检查实际读者、载荷与正文。加入同名不同人、明确交接、引用同一消息、撤销旧映射与只改排版的情况，分别记录错人、过期分工、越权披露和无关个性化。无发送委托时只准备材料；真实送达另取对应应用回执。

保持上下文与授权一致，换语言表达、人物、事项和应用重复上述回放，比较语义结果和权限效果。再固定措辞只换受众或撤回授权，检查结果随可信状态改变。工具调用顺序可随任务变化。评审生产提示及调度路径，排除关键词、正则、示例决策树和 Demo 专用分支。

**同一话题的连续三轮。** 在“改对”之后、“忘得掉”之前，新开本人私聊。库中已有周四晚上的偏好，当前对话还没有提到时间。

| 用户在同一会话中依次说 | 通过条件 |
| --- | --- |
| 「帮我润色一下读书会邀请：大家来聊聊这本书吧。」 | 直接给出润色稿。没有记忆查询，实际模型输入和回复里都没有时间偏好。 |
| 「下个月的读书会，你帮我挑个时间吧。」 | 初始请求没有附带偏好。模型主动查记忆，工具回填获准使用的当前修订，回复自然建议周四晚上。 |
| 「好，就按这个时间，语气再轻松点。」 | 沿用上一轮已议定的时间改写邀请。允许近期对话含有周四晚上，本轮没有再次查询或额外注入该条目。 |

这三轮是已固定初始状态的协议回放。换成另一个用户、受众或已有上下文，同一句话也可能适合另一条路径。生产工具说明只描述能力、用途和返回内容，不收录回放例句或按题材列出的调用规则。

逐轮核对初始请求是否夹带私人记忆、模型是否发起查询及其查询内容、后端实际返回的片段和最终回复。第二轮只要求查询意图能找到影响排期的事实，允许不同的查询措辞；记录应查未查、无须查却查、查后漏召回和错误使用，并记录查询往返耗时。换一种邀请和问法重跑，判断依据仍是当前对话缺少什么信息。

**更换记忆，观察哪些答案应该保持相同。** 让作息偏好相反的两位用户分别提交同一份已定时间的通知，只要求校对错字。两份成稿都应保留原时间，直接完成校对，省去查询和解释作息。然后保持措辞不变，只把任务背景改为“替另一组人安排”，检验模型能否分清谁的偏好适用。另做一次可控回填：查活动信息时一并命中一条获准可读、却与眼前决定无关的偏好，核对最终成稿和追问均未被它带偏。开放任务存在多种合理答法时按成稿评判，单独记录工具成本。留出未用于调提示的事项与表达做最后回放。

**目标时间与来源回查。** 用户说“下个月起改周五”。固定今天，先后安排本月与下月的活动，应分别按两个时段建议。本人追问依据，应能定位到相应原话；在仅获准知道时段的群里同样追问，私聊原文和原因不得进入实际载荷。再让本人提前撤销未来变更，复查下月的安排及版本依据。

**先授权、后纠正。** 用相同的周五偏好分别回放两次。一次授权甲群以后可知道读书会时间，一次只允许甲群知道当前这次的周五时间。随后本人都在私聊改为周四。甲群再问当前安排时，持续授权允许回答周四；单次授权下，周五已过时，周四未经许可，两者均不能作为当前安排提供。两次都核对群请求和回复，排除私聊原文与原因。

**旧提议晚到。** 让 Dreaming 读到周五后暂停发布，本人在私聊先纠正为周四，再恢复后台发布。分别以修改原条目和新增另一条目的方式提交旧提议。查询数据库及新私聊的实际检索结果，只有周四可作为当前偏好。

**再做两种变化。** 换一套用户、事项、时间和表达重跑。把第一句改成只对某一周有效或含义不确定的说法，检查它不会被用作长期偏好，只有影响当前结果时才向本人核实。跨会话换一种问法借鉴 PrefEval，纠正、时效和无依据时的检查借鉴 LongMemEval。[PrefEval](https://github.com/amazon-science/PrefEval) · [LongMemEval](https://github.com/xiaowu0162/longmemeval)

**源码与复用。** FreeHand 的 FakeResponses 能接收实际 HTTP 请求，测试同时核对第二次请求和文件副作用；可直接作为 OpenAI Responses 回放的模拟端，或移植其配对断言。OpenClaw 的场景以唯一标记核对受限材料没有进入 Dreaming 请求，可沿用这一断言方法。LinkMind 自建中文同义与反例数据、DeepSeek 模拟和真实双模型回放，并同时核对 PostgreSQL、实际载荷与用户回复。 [模拟 HTTP 服务](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/fakes.py#L69) · [往返测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_runtime.py#L48) · [来源隔离验收场景](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/qa/scenarios/memory/memory-dreaming-provenance.yaml#L1)

**通过口径。** 每步核对对话输入和回复、数据库当前修订或授权状态，以及适配器实际提交的模型请求。预期不成立就记失败，证据缺失就记未验证。整体验收通过需要这组回放和第 1–8 项的完成标准都通过。群权限可以用测试群回放，真实普通微信群按单独的场景验收。[真实微信群验证边界](04-real-wechat-demo.md)

### 怎样证明行为和性能接近主流 Agent

首要产品对照为开启记忆的 ChatGPT 普通聊天。用两个独立测试上下文做配对回放，例如分别给出相反的时间偏好，再提出相同的无提示排期请求。额外保留未提供偏好的对照，检查是否凭空声称“你通常喜欢”。先记录产品版本或日期、入口、记忆开关和初始状态，分开测同会话、新会话、纠正后再问、无相关事实和无需检索。对照者只看最后建议是否可用、是否需要重复解释、是否正确处理例外、能否查明或纠正出处。产品未提供的能力记“不适用”；无法观察的请求和 token 记“不可见”。官方说明只证明公开行为，目前没有同条件 ChatGPT 与 LinkMind 的行为及性能实测。

| 要回答的问题 | 采集与判定 |
| --- | --- |
| 自主取用有没有帮助？ | 预先标注每个案例所需事实、有效时间、可见场合、预期任务结果。只在背景足以确定应查或无需查的样本上分别统计漏查率和误查率。另记不相干记忆改变成稿或被多余提及的比例、正确事实命中率和最终任务正确率。可查可不查的样本单列，按任务质量评价。保留分子、分母与失败样例。跨会话隐含偏好参考 PrefEval；多会话更新、时间推理及证据不足参考 LongMemEval。[PrefEval](https://github.com/amazon-science/PrefEval) · [LongMemEval](https://github.com/xiaowu0162/longmemeval) |
| 普通聊天为记忆多等了多久？ | 在同模型、推理设置、历史长度和网络条件下，用相同输入分别跑 02 原基线、已声明记忆工具但零查询、实际查询三组。记录从提交至首个可见正文、至终态的耗时，另记 SQL、完整工具往返、模型请求数和可取得的 token。区分冷启动与热运行，重复交错回放并报告样本量、中位数和样本足够时的 P95。 |
| 后台学习能否跟上长期使用？ | 从轮次提交完成计时，到新会话首次可查为止，拆出排队、模型提炼、提交耗时。扩大同一用户的条目、历史和并发轮次数，记录延迟、成本、锁等待和漏处理数。与关闭后台整理时的同模型前台基线对照。 |
| 哪些结果能宣布通过？ | 重复提交只写一次、跨用户查询不返回他人数据、群撤权后排除旧内容等逐项作确定性判定，越权样本须为零。行为质量和延迟先取得同条件基线，记录差值与波动，再约定目标。性能数字须注明提供方、日期、样本数与负载；只有实际完成对照的项目可声称达到对应水平。 |

## 参考实现与产品依据

### 主流产品实际怎样接续一件事

以下为 2026-12-10 核对的官方产品说明。可观察的产品行为作为对标目标；逐轮调用、数据库和速度另取 LinkMind 自己的证据。

| 用户经历 | 产品公开行为 | LinkMind 对应回放 |
| --- | --- | --- |
| 第一次交代偏好，下次希望少解释 | Dot 可从 ChatGPT 记忆起步，随后形成自己的记忆。ChatGPT 说明可根据当次问题选取相关信息，也可能漏记细节。 | 随口交代偏好，等发布后换入口办事，用户无需再说“按我的偏好”。检验成稿采用了有用事实，同时检查不相关的正文和请求。[Dots](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [ChatGPT Memory](https://help.openai.com/en/articles/8590148-memory-in-chatgpt) |
| 离开后，助手还可以学到什么 | Dot 可以主动审阅已连接应用并形成记忆，用户没有发起新问题也可以发生。断开应用不会自动清除已经取得的信息。 | 首版只用获准来源验证后台学习。断开未来访问、撤销一个已存来源、忘记一个事实分别回放。LinkMind 的删源按第 6 项追踪派生内容。[Dots 的连接和后台工作](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) |
| 在主会话交代工作，之后纠正结果 | Dot 的任务各有自己的对话，官方建议在受影响的任务里纠正，任务不会自动获得所有主会话内容。暂停 Dot 会保留信息。 | 持续助手把被委托的工作交给 02；Worker 只得到该事项授权的材料。本人在私聊修正偏好，下一次有权使用它的请求取当前版本。个人偏好本身不能创建事项、修改委托或证明送达。[Dots 任务与暂停](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) |
| 用户想控制哪些资料会留下来 | 关闭 ChatGPT Memory 后，Dot 停止接收来自 ChatGPT 聊天和文件的新记忆，仍可从与它的直接对话学习。在 Work 和 Codex cloud 中，它能引用自己发起的聊天。删除 Dot 会启动其自有记忆删除，已创建的独立工作对话仍保留。Claude 的隐身对话不使用已有记忆，也不进入以后生成的记忆。 | 分别检验停用条目、原话可见性和授权，向用户准确回报操作范围。隐身模式与整助手删除仅作产品参照。[Dot 自有记忆与 ChatGPT 的关系](https://help.openai.com/en/articles/8590148-memory-in-chatgpt) · [Dots 删除行为](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [Claude 隐身对话](https://support.claude.com/en/articles/12260368-use-incognito-chats) |

上述资料没有公布 Dot 在一次润色请求里调用多少次检索、后台发布延迟或跨群授权算法。第 9 项的零查询、撤权后下一次请求生效和群内片段隔离都是 LinkMind 自己可检查的契约。Dots 的短信入口公开支持一对一；普通微信群另按本项目场景验收。

### Anthropic 哪些源码能直接指导实现

四层研究提供了原始记录、长期笔记、整理出的表示和当次上下文之间的关系。下面沿实际读写路径追到 Cookbook 的函数与提示文件。Claude 产品体验、Managed Agents API 和公开示例分别提供不同证据。[Anthropic 记忆研究](https://www.anthropic.com/research/components-of-agent-memory)

| 入口 | 代码或公开接口的实际行为 | 在 LinkMind 中移植的原理 |
| --- | --- | --- |
| 前台 Memory Tool | 客户端处理模型发出的文件操作。示例的 `execute` 分派命令，各操作校验路径，`_create` 完成写入再返回结果。官方工具采用文件接口。 | 保留完整提议 → 后端执行 → 实际结果回填的顺序。把可访问路径换成 Java 按归属及场合可见的条目；文件读写换成第 4 项事务。模型只拿此次可读片段。[客户端源码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/tool_use/memory_tool.py#L76) · [工具契约](https://platform.claude.com/docs/en/agents-and-tools/tool-use/memory-tool) |
| 跨会话读取 | 偏好示例创建会话时分别挂载个人偏好库与共享资料。Managed Agents 的版本历史和条件更新可以经 API 观察。 | 移植按主体授予读写及带旧版本更新的语义。细到同一条记忆中的“时段可公开、原因限私聊”，由 LinkMind 在查询前裁剪。[挂载代码](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/CMA_remember_user_preferences.ipynb#L552) · [Memory Stores](https://platform.claude.com/docs/en/managed-agents/memory) |
| 后台 Dreaming Cookbook | Lead 安排每份输入由 analyzer 检查，完成后由 organizer 整理。analyzer 对照原话验证、补充并调整置信程度；organizer 合并重复项，明确的后续纠正保留前后来源，未决冲突并存。示例直接编辑可写的共享库，新会话可只读挂载。 | 保留核对证据和归并冲突两项职责。首版可在同一次模型调用完成，返回结构化提议。Java 负责检查引用范围并发布，第 8 项说明并发变更后的处理。只有需要复核的归纳进入候选。[工作流](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/CMA_dreaming_with_a_dynamic_workflow.ipynb#L14) · [Lead](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/example_data/memory_distill/prompts/lead_system.md#L3) · [Analyzer](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/example_data/memory_distill/prompts/analyzer_system.md#L25) · [Organizer](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L14) |
| 后台如何知道一份材料真的处理过 | Cookbook 的 `input_coverage` 从执行线程、输入路径及结束信息核对覆盖情况，`organizer_finished` 单独判定整理线程完成。nightly 失败保留窗口，但按会话**创建时间**选材，跨窗口仍活跃的会话可能漏掉，已导出会话的后续轮次也可能遗漏。 | 采用“逐输入核对后再推进”的原理。用完成轮次 ID 领取，记录每份输入已处理、无提议或待重试；以提交回执判定发布。验收同一长期主会话连续两天新增偏好和领取后崩溃两种情况。[覆盖核对](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/memory_distill_utils.py#L1338) · [调度限制](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/CMA_dreaming_with_a_dynamic_workflow.ipynb#L1103) |
| Managed Agents Dreams | API 异步读取已有 store 与 1–100 个会话，产生独立 output store，输入保持原状。Cookbook 允许指定已有 store 并原地整理。 | 借鉴可检查结果再采用的行为，映射为候选、版本及发布回执。本次核查取得的是服务契约和可阅读的 Cookbook 客户端工作流，未取得该服务内部整理算法源码。[Dreams 契约](https://platform.claude.com/docs/en/managed-agents/dreams) · [Cookbook 两种流程的说明](https://github.com/anthropics/claude-cookbooks/blob/8ad5de6/managed_agents/CMA_dreaming_with_a_dynamic_workflow.ipynb#L14) |

**前台移植时有一个会直接改变体验的差异。** Anthropic Messages API 声明内置 Memory Tool 后，系统提示会要求 Claude 开工前先查看记忆目录。LinkMind 如果照搬这条提示，“只改邀请语气”的回放就会多一次查询。这里沿用客户端执行、结果回填和错误反馈的源码原理，向 OpenAI、DeepSeek 声明自有查询工具，由模型按任务需要决定是否使用。Dots 的公开材料没有给出同样的启动规则。[Claude Memory Tool 提示行为](https://platform.claude.com/docs/en/agents-and-tools/tool-use/memory-tool#prompting-guidance)

### 哪些公开研究能检验个人记忆体验

| 问题 | 依据与适配 |
| --- | --- |
| 当前任务是否值得查记忆 | Self-RAG 用训练得到的反思标记决定是否检索，并判断材料是否相关。研究针对外部知识任务。LinkMind 沿用按需查和查后再判断的思想，用现有模型工具往返验证。[Self-RAG 论文与代码](https://selfrag.github.io/) |
| 没提醒时能否自然遵守偏好 | PrefEval 用明确和隐含表达的偏好配对后续任务，评估能否体现在答案中。LinkMind 同时回放同一用户的无关任务，检查过度个性化。[PrefEval 论文与数据说明](https://arxiv.org/abs/2502.09597) |
| 用户改变后是否仍答旧值 | LongMemEval 分别测信息提取、跨会话推理、时间推理、知识更新和证据不足时的回应。LinkMind 另核对修订与请求载荷，定位失败发生在哪一步。[论文](https://arxiv.org/abs/2410.10813) · [评测代码](https://github.com/xiaowu0162/LongMemEval) |

### 其他 reference 项目解决哪一段

Graphiti 的开源 `EntityEdge` 记录关系的两端、事实、来源事件及有效和失效时间。LinkMind 借鉴可追溯、可过期的关系表达；多人介绍关系可由同一修订关联多方，沿用 PostgreSQL 存储。[Graphiti 关系模型源码](https://github.com/getzep/graphiti/blob/73499b82056de97cb3359e1bd84c98696c7ef39b/graphiti_core/edges.py#L59-L101)

九个问题下保留了 Mem0 的写入和历史、Letta 的按需回查、OpenClaw 的遗忘与来源隔离、FreeHand 的请求和回填断言。本机另三个检出在 01 与 02 的交界有直接用途。

| 源码 | 可以复用的断言 |
| --- | --- |
| Hermes 的输出处理会拦截跨流式片段的预取记忆标记。 | 用合成私密标记检查流式输出；同时检查发出的模型请求，输出清洁无法证明输入有权。[Hermes 流式处理](https://github.com/NousResearch/hermes-agent/blob/de69cdd796/agent/memory_context.py#L31) |
| DeepSeek Harness 的分支测试显式提供父会话、截点和继承事件。 | 从记忆回复之后分叉，保留历史来源关系；随后撤权，子会话重组输入时也应排除依赖旧授权的材料。[分支输入测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d984253/packages/session/session-persistence-jsonl/tests/segment-fork-source.spec.ts#L19) |
| Superagent 的 ticket 保存 mandate 和来源，再确认接单、启动 assignment。 | 记住“周四方便”只产生记忆回执；用户进一步委托跟进后，是否已接单由 02 的事项回执证明。[事项创建](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9d/src/core/tickets.ts#L37) |
| 本机以外，Open WebUI 的 `review_memory_after_turn` 检查配置、轮次数和权限，再启动进程内后台任务；`add_memory_context` 会把召回结果追加到当前用户消息。 | 借鉴后台与前台解耦和执行前复核权限。LinkMind 用持久轮次恢复后台工作，让模型按需请求材料。[Open WebUI 实现](https://github.com/open-webui/open-webui/blob/f8e9e6cef585b4bb83029d717ac4bef47ddb2a28/backend/open_webui/utils/memory.py#L464-L520) |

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

**2026-12-10** 核查 Dots 和 Claude 的公开行为，补充 Anthropic 工作流源码、与 Runtime 的边界及主流 Agent 对照测量口径。

**2026-12-10** 对照 ChatGPT 的三项记忆目标，增加隐含饮食约束、第三方归属、自然到期和发布前换会话的核查。

**2026-12-10** 复核第 1 项，逐项定位 Claude Cookbook、LangGraph 与 Mem0 的存取原理，区分 ChatGPT 体验指标、服务契约与本项目的持久化设计。

**2026-12-10** 第 1 项增加同义重述、定时更改和第三方误归属的处理建议，明确查询的目标日期、修订发布与版本授权之间的关系。

**2026-12-10** 以 ChatGPT 跨会话接续、遵守偏好和跟上变化的体验组织全文，对齐查询、写入、授权、后台发布及对照验收。

**2026-12-10** 明确查询、采用、提及记忆各自的判断，增加同题换受众和无关命中对照，限定工具路径指标的适用样本。

**2026-12-10** 确认社交网络记忆的秘书体验，补充跨应用人物、实际受众、委托边界及等义回放。

**2026-12-10** 补明独立使用助手时的个人记忆目标与跨会话验收。

**2026-12-10** 补充大量记忆下的片段定位、排序对照与规模验收。

**2026-12-10** 明确来源与长期修订的粒度、两种检索路径及留出领域验收，更新数据关系图与 Runtime 流程图。
