# 记忆数据库表结构

[记忆首页](README.md) · [渐进建档](entities.md#先认识再慢慢补全) · [验收总表](acceptance.md#构建和数据核验) · [迁移脚本](../../backend/src/main/resources/db/migration/)

**2026-12-16 · PostgreSQL 记忆迁移 V124**　按迁移和本机数据库目录核对。以下只统计名称以 `memory_` 开头的 27 张普通表、221 个字段和 13 个视图。会话原文、渠道目录、执行回执和 `conversation_background` 等由各自模块维护。

**查一个人，从哪里看起？** 档案按需组装。正文存在 `memory_revision`，文字中提到谁看 `memory_entity_ref`，谁说的话看 `memory_social_event.actor_id`，渠道账号看 `memory_social_actor`。主题和经历可以跨人共用。本人、助手有各自的工作区标识。没有为每个人建表，也没有额外保存一份整页评语。

## 身份与检索升级

[V124 迁移](../../backend/src/main/resources/db/migration/V124__source_group_profiles.sql)为已建档的来源群保留会话标识。回填只处理可核验的主来源中、类型与群一致、完整群名在陈述中只出现一次的引用，比较时忽略大小写与空白。优先复用引用全部属于这个群且没有发言人认领的旧 ID，否则按工作区和会话生成稳定 ID。逐个修订、逐个提及更新引用，保留其他归属、原文、修订、向量和权限。目录仍从当前有效的认识生成。

**[V120 迁移](../../backend/src/main/resources/db/migration/V120__linked_profiles.sql)已应用。** 沿用原有表。已确认账号本身提供档案入口，无需虚构消息、空白事实或向量。一个工作区内，手动确认以 `memory_social_actor.person_id` 为导航 ID。自动关联从 `memory_private_links` 的当前证据计算。账号唯一键包括工作区、应用、渠道账号和平台用户标识。同一人的账号可有不同昵称。未确认的人物不能按重名合并。

```mermaid
flowchart LR
    C[用户确认] --> A[memory_social_actor]
    L[可验证的自动关联] --> Q[本人可读的账号和别名]
    A --> Q
    Q --> P[档案头]
    E[有效的实体引用和角色] --> P
    E --> M[有依据的认识]
    M --> H[经历与原话]
    P --> S[搜索与档案详情]
    M --> S
    H --> S
    M --> G[独立的授权字段查询]
```

[档案查询](../../backend/src/main/resources/com/linkmind/memory/MemoryMapper.xml)用 `memory_linked_profiles(owner)` 与有依据的档案按 ID 合并。手工关联要求渠道仍启用且未解绑，或有当前可读、非本人且非助手的账号出处。自动关联使用当前双方账号 UUID 中较小者作为查询 ID，失去依据后重新计算。档案头保留以下信息。

| 返回字段 | 来源与含义 |
| --- | --- |
| `id`、`name`、`kind` | 档案标识、统一称呼或已有名称、对象类型。账号关联形成的人物使用 `person`，其他档案仍可有各自类型 |
| `basis` | `confirmed` 表示手工确认，`owner` 表示本人介绍，`reciprocal` 表示双方自述相互印证 |
| `accounts[]` | `actorId` 指向本工作区的账号，`application` 表示平台，`id` 是平台标识，`name` 有独立昵称时返回。没有公开账号名证据时不返回该字段 |
| `size`、`episodes` | 详情从可读修订与经历实时统计。仅有身份时可以都是零。身份不计入长期记忆条数 |

[V121 迁移](../../backend/src/main/resources/db/migration/V121__channel_account_identifiers.sql)仅替换 `memory_linked_profiles` 的账号投影，保留原账号、关联、档案和证据。平台信息放在响应的 `platforms[application]`，含 `label` 与 `idType`。工具只附返回档案涉及的平台，设置页可读取已注册渠道的说明。旧回执若含与当前投影不一致的字段，会在复核时失效，重新查询即可。

- 本人当前私聊沿用 `memory_search`、`memory_get`、`memory_list`。历史时间查询不自动附上今天的账号。群聊和对外查询保持受众与字段授权。
- 单次和批量回执复核沿用原证据检查，另外用 `memory_identity_receipt_current` 核对已返回的档案、账号集合、原话上的身份与依据。失效回执不再沿用。
- 发布时先写来源、角色与依赖，再复核可读性。无效结果在保存点回滚。当前整理排除已结束的适用期，明确的历史查询仍按请求时间取证。
- 同一查询批量计算称呼。向量按相似度和稳定次序取通过证据检查的前 12 项，移除固定截取 48 个近邻的 `memory_nearest`。本地补索引先找缺项再查依据，写入时复核。详见[验证结果](acceptance.md#档案与查询升级)。

## 核心关系

箭头表示查找方向。V124 的这 27 张表没有声明外键。跨表查询需核对工作区，读取修订时要同时匹配 `item_id` 和 `revision`。虚线表示读取时组合。

```mermaid
flowchart TD
    I[memory_item] -->|id| R[memory_revision]
    R --> A[memory_applicability]
    R --> E[memory_evidence]
    R --> T[memory_topic_member]
    R --> X[memory_entity_ref]
    X -->|owner_id + entity_id| O[memory_entity]
    R -->|basis_source_id| S[memory_social_event]
    S -.->|直接群消息| G[memory_group_source]
    E -.->|可见引文| G
    G -.->|owner_id + conversation_id| O
    S -->|feed_id| F[memory_social_feed]
    S -->|actor_id| C[memory_social_actor]
    R --> P[memory_social_participant]
    P -->|已核实的 actor_id| C
    D[memory_identity_evidence] -.-> L["memory_private_links()"]
    C -.-> V["memory_entity_members()"]
    L -.-> V
    T -.->|经历和自述| V
    X -.-> V
    V --> H[按当前有效依据组装私人档案]
```

### 从群里提到一个人，到后来认识他

1. 群友说“阿澄负责灯光”。消息作者记在渠道事件里。若值得长期保留，形成条目、修订和证据。整理时可只记“阿澄”和这次分工，类型可以留空。阿澄与说话者分开记录。
2. 后来“落雨”说“我就是负责灯光的阿澄”。整理器可从候选中选出旧对象，写入当前修订的 `memory_topic_member.speaker_entity_id`。这一步不会改写旧原话、绑定平台账号或授予分享权限。
3. 读取时，[V110](../../backend/src/main/resources/db/migration/V110__progressive_profiles.sql) 引入的 `memory_profile_speaker` 按 V114 核对第三方主来源引文，再核对来源、发布状态和有效期。指向同一旧对象的有效认领只归到一个人时，才将文字资料连到该人。两人认领时保留独立资料。
4. 再知道他的抖音账号，手动确认用 `person_id`。自动关联按 [V104](../../backend/src/main/resources/db/migration/V104__private_identity_latest_evidence.sql) 的当前证据计算有效配对。解绑或撤源后按剩余依据重新组装，显示用的档案 ID 可能变化。详见[认人与授权边界](identity.md)。

## 全部表与字段

字段按库内顺序列出，`?` 表示可空，`timestamptz` 表示带时区的时间戳。键列出主键及表级唯一约束，条件唯一索引另列。默认值、检查约束与函数正文以迁移脚本为准。

### 认识、版本与证据

| 表与用途 | 键 | 字段及类型 |
| --- | --- | --- |
| `memory_owner`<br>工作区版本，供写入加锁、并发检查和失效判断 | 主键 `owner_id` | `owner_id text`、`version bigint`、`cleared_at timestamptz?` |
| `memory_item`<br>一项可独立纠正的认识。指向最新修订，可标记遗忘和所属事项 | 主键 `id`<br>唯一 `owner_id, id` | `id uuid`、`owner_id text`、`current_revision integer`、`forgotten boolean`、`matter_id uuid?` |
| `memory_revision`<br>一个版本的正文、状态、适用期、协作依据和归并去向 | 主键 `item_id, revision` | `item_id uuid`、`revision integer`、`base_revision integer`、`state text`、`statement text`、`fields jsonb`、`valid_from timestamptz`、`valid_until timestamptz?`、`created_at timestamptz`、`basis_source_id uuid?`、`collaboration_basis text?`、`merged_into_item uuid?`、`merged_into_revision integer?` |
| `memory_applicability`<br>条目实际采用某个修订的时间段，按起点定位，结束时刻不含在内 | 主键 `item_id, starts` | `item_id uuid`、`revision integer`、`starts timestamptz`、`ends timestamptz?` |
| `memory_evidence`<br>支持修订的原话、来源版本、用户确认及主体限定 | 主键 `item_id, revision, source_id, source_version, quote_hash` | `item_id uuid`、`revision integer`、`source_id uuid`、`source_version text`、`quote text`、`quote_hash text`、`confirmation boolean`、`subject_scope text?`、`subject_mention text?` |
| `memory_context_passage`<br>提炼时见过的原文片段。cited 区分实际引用 | 主键 `item_id, revision, source_id, source_version, quote_hash` | `item_id uuid`、`revision integer`、`source_id uuid`、`source_version text`、`quote text`、`quote_hash bytea`、`cited boolean` |
| `memory_citation_range`<br>引文在指定来源版本中的区间，可跨检索分段 | 主键 `owner_id, source_id, source_version, start_offset, end_offset` | `owner_id text`、`source_id uuid`、`source_version text`、`start_offset integer`、`end_offset integer`、`crosses_fragments boolean` |
| `memory_source_exclusion`<br>被排除的整份来源或片段。按范围去重，见下文 | 无主键 | `owner_id text`、`source_id uuid`、`scope text`、`source_version text?`、`quote text?`、`quote_hash text?`、`operation_id uuid?`、`revoked_at timestamptz?` |

### 对象、经历与检索

| 表与用途 | 键 | 字段及类型 |
| --- | --- | --- |
| `memory_entity`<br>工作区内的对象标识。姓名、类型和关系随引用保存 | 主键 `owner_id, entity_id` | `owner_id text`、`entity_id uuid`、`conversation_id uuid?` |
| `memory_entity_ref`<br>修订中一次对象提及，含称呼、多标签、角色和依据类别 | 主键 `item_id, revision, mention` | `owner_id text`、`item_id uuid`、`revision integer`、`mention integer`、`entity_id uuid`、`label text`、`kinds text[]`、`role text`、`basis text` |
| `memory_topic_member`<br>每版至多一条整理结果，包含主题、检索提示、背景级别、经历、对象处理状态和发言人引用 | 主键 `item_id, revision` | `owner_id text`、`item_id uuid`、`revision integer`、`topic text`、`cues text`、`prominence smallint`、`organized_at timestamptz`、`topic_id uuid`、`experience text?`、`related jsonb`、`episode_id uuid?`、`entities_reviewed boolean`、`speaker_entity_id uuid?` |
| `memory_topic_move`<br>修订从一个主题移到另一主题的历史 | 主键 `id` | `id bigint`、`owner_id text`、`item_id uuid`、`revision integer`、`previous_topic uuid`、`next_topic uuid`、`moved_at timestamptz` |
| `memory_embedding`<br>该版的本地 E5 检索向量 | 主键 `item_id, revision` | `owner_id text`、`item_id uuid`、`revision integer`、`e5_small_v1 vector(384)` |

### 渠道、人物和关系

| 表与用途 | 键 | 字段及类型 |
| --- | --- | --- |
| `memory_social_feed`<br>一个获准的渠道会话及对应事项、模型入口与启用状态 | 主键 `id`<br>唯一 `owner_id, application, account_key, channel_key` | `id uuid`、`owner_id text`、`application text`、`account_key text`、`channel_key text`、`matter_id uuid`、`matter_label text`、`model_turn uuid?`、`active boolean` |
| `memory_social_actor`<br>当前接入账号下的渠道身份。speaker_key 标识对方，person_id 用于手动关联 | 唯一 `owner_id, application, account_key, speaker_key`<br>主键 `id` | `id uuid`、`owner_id text`、`application text`、`account_key text`、`speaker_key text`、`source_name text`、`person_id uuid?`、`person_name text?`、`mapping_version bigint`、`dismissed_before timestamptz?` |
| `memory_social_event`<br>一条渠道消息，保留渠道消息键、作者、时间、正文与来源线索 | 唯一 `feed_id, external_message`<br>主键 `id` | `id uuid`、`feed_id uuid`、`external_message text`、`actor_id uuid`、`occurred_at timestamptz`、`body text`、`origin_id uuid?`、`channel_input jsonb?` |
| `memory_social_participant`<br>修订中按位置记录的参与者，可只有称呼和角色，核实后才引用账号 | 主键 `item_id, revision, position` | `item_id uuid`、`revision integer`、`position integer`、`role text`、`mention text`、`actor_id uuid?`、`mapping_version bigint?` |
| `memory_identity_evidence`<br>一份支持或否定同人关系的来源证据，可暂时只有另一端的账号线索 | 主键 `owner_id, source_id, actor` | `owner_id text`、`source_id uuid`、`source_version text`、`actor uuid`、`peer uuid?`、`other_key text?`、`same_person boolean` |
| `memory_social_context_dependency`<br>修订对其他修订的依赖，premise 区分实际前提与参考上下文 | 主键 `item_id, revision, context_item, context_revision` | `item_id uuid`、`revision integer`、`context_item uuid`、`context_revision integer`、`premise boolean` |
| `memory_social_group_reply`<br>群聊回复及使用的依赖，按来源定位 | 主键 `source_id` | `source_id uuid`、`feed_id uuid`、`answer text`、`dependencies jsonb`、`created_at timestamptz` |

### 授权与草稿

| 表与用途 | 键 | 字段及类型 |
| --- | --- | --- |
| `memory_audience`<br>本人管理的草稿受众及启用状态 | 唯一 `owner_id, label`<br>主键 `id` | `id uuid`、`owner_id text`、`label text`、`active boolean` |
| `memory_grant`<br>对指定受众、条目字段和用途的授权，含版本、持续性、期限与撤销状态 | 主键 `id` | `id uuid`、`owner_id text`、`item_id uuid`、`audience_id uuid`、`field_name text`、`revision integer`、`continuous boolean`、`source_id uuid`、`source_version text`、`revoked boolean`、`purpose text`、`expires_at timestamptz?` |
| `memory_draft_selection`<br>某条消息为指定受众选用的草稿片段和来源摘要 | 主键 `message_id` | `message_id uuid`、`audience_id uuid`、`source_hash text`、`passage text` |

### 操作与后台整理

| 表与用途 | 键 | 字段及类型 |
| --- | --- | --- |
| `memory_operation`<br>按工作区和操作 ID 去重，记录请求指纹、处理结果及对应修订 | 主键 `owner_id, operation_id` | `owner_id text`、`operation_id uuid`、`fingerprint text?`、`result jsonb?`、`analysis_turn_id uuid?`、`source_id uuid?`、`outcome text?`、`reason text?`、`item_id uuid?`、`revision integer?` |
| `memory_job`<br>提炼和整理共用的持久任务，保留认领、分页、重试、停止、完成和用量 | 主键 `id`<br>唯一 `import_id` | `turn_id uuid`、`owner_id text`、`queued_at timestamptz`、`available_at timestamptz`、`attempt integer`、`claim_id uuid?`、`last_failure text?`、`completed_at timestamptz?`、`source_count integer?`、`proposal_count integer?`、`usage jsonb?`、`review_key uuid?`、`next_source integer`、`next_offset integer`、`reviewed_pages integer`、`limited_context_pages integer`、`import_id uuid?`、`import_source uuid?`、`stopped_at timestamptz?`、`failed_at timestamptz?`、`page_failures integer`、`prepared_page uuid?`、`prepared_version bigint?`、`prepared_analysis jsonb?`、`retry_count integer`、`last_retry_reason text?`、`kind text`、`id uuid`、`item_id uuid?`、`item_revision integer?`、`topic_only boolean`、`reflecting boolean`、`first_failure text?`、`covered_by uuid?`、`reviewed_version text?` |
| `memory_import_range`<br>一次导入中每个材料区间的版本、进度和失败原因 | 主键 `turn_id, start_offset, end_offset` | `turn_id uuid`、`start_offset integer`、`end_offset integer`、`source_version text`、`state text`、`failures integer`、`reason text?` |
| `memory_topic_review`<br>本人配置的历史复查计划、模型、每日上限、剩余额度和下次运行时间 | 主键 `owner_id` | `owner_id text`、`turn_id uuid`、`provider text`、`model text`、`daily_limit integer`、`remaining integer`、`next_batch timestamptz` |

## 唯一性和常用索引

- `memory_entity` 的条件唯一索引 `memory_group_identity` 只约束已绑定来源群的 `(owner_id, conversation_id)`。同名群可独立存在。
- `memory_job` 的两个条件唯一索引分别约束 ANALYZE 的 `turn_id` 与 ORGANIZE 的 `(item_id, item_revision)`。任务领取从 `memory_job_ready` 查未完成的工作。
- `memory_source_exclusion` 无主键。两个条件唯一索引分别对 SOURCE 的 `(owner_id, source_id)` 和 PASSAGE 的 `(owner_id, source_id, source_version, quote_hash)` 去重。
- 从对象找修订走 `memory_entity_lookup(owner_id, entity_id, item_id, revision)`。反向按修订和提及位置走主键。正的 `mention` 是陈述内从 1 开始的字符位置，隐含或旧数据可用负值。它与来源原文的引文区间分开。
- `memory_topic_membership` 按工作区和主题找成员，`memory_social_participant_actor` 按参与账号找修订，`memory_grant_lookup` 只索引尚未撤销的授权。到期、用途等仍需核验。

## 同源和同人的核查口径

[同源复用与批量维护](organization.md#按一件事维护资料)沿用现有任务和修订。档案通过同一修订的各处引用连接成[关系图](entities.md#档案之间怎么连接)。不增加整页档案副本、图数据库或第二套队列。

| 核查问题 | 依据与缺口 |
| --- | --- |
| 两个入口是否来自同一事件 | 本人入口 `memory_user_source.turn_id → channel_owner_origin.turn_id`，只取初始关联，通过 `event_id → channel_event.id` 核对本人、工作区、连接、会话、消息。经 `channel_resource` 定位相应 `memory_social_feed`，用 `(feed_id, external_message)` 定位社交事件，再查可见来源与作者。真实映射见[只读脚本](../../scripts/audit-memory-quality.sql)。文字相等只做对照。后续复核动作、补充输入和同文不同事件要分开。 |
| 哪些内容真正支撑了认识 | 按 `(item_id, revision)` 合并 `memory_evidence` 的非确认引文与 `memory_context_passage.cited` 为真的片段，核对来源版本、区间与当前可见性。另查 `confirmation`、`memory_social_context_dependency.premise` 和工具回执。主来源不等于全部依据，见过不等于引用，引用也不自动证明推断成立。 |
| 被说的人如何对回账号 | `memory_social_presence` 已能区分发言和渠道提供的提及。`memory_social_participant` 可保存经核实的参与者。`memory_entity_ref.mention` 定位整理后的陈述，不能当作原消息里的 @ 位置。`memory_profile_speaker` 与 `memory_entity_members` 负责投影，不可反过来证明原话。 |

**处理回执。** `memory_job.reviewed_version` 记录已完整检查的本人渠道来源版本。`covered_by` 指向覆盖这条 MAIN 回声的渠道任务，或同批整理的主任务。已有条件唯一索引仍分别约束两类任务。任务覆盖不转授证据读取权。来源变化、正文不同、额外材料或未完成的处理不能当成成功覆盖。旧任务保持空。

**计量。** 提炼与整理都在模型返回用量后追加 `usage`，包括有返回用量的失败尝试。复用已准备的结果不再记一次。按实际请求所在的任务求和，勿按合批成员复制。供应商未返回或进程在保存前中断仍可能缺失。旧任务未知用量不补零。[只读审计](../../scripts/audit-memory-quality.sql)从 V117 起可用。

## 读取视图

| 视图 | 查询用途 |
| --- | --- |
| `memory_user_source` | 本人消息原文、轮次、会话和来源版本。引用回复只取用户输入的正文 |
| `memory_social_context` | 渠道原话、原作者、身份与会话范围 |
| `memory_social_presence` | 从可见发言或提及定位参与账号 |
| `memory_reference_source` | 可定位引文的来源及原始依据 |
| `memory_search_fragment` | 按段检索原话 |
| `memory_visible_reference` | 按来源版本和区间还原当前可见的引文 |
| `memory_fragment` | 汇合可检索片段与跨分段引文 |
| `memory_supported_revision` | 找到仍有依据的修订。查询当前认识还需检查发布状态和适用期 |
| `memory_organizable` | 提供可整理的修订及范围 |
| `memory_current_background` | 从有效认识中取有背景级别的候选 |
| `memory_group_source` | 按修订核对直接消息、可见原文、来源版本、群会话与当前授权，提供可复用的来源群标识 |
| `memory_profile_speaker` | 提供有原始依据的第三方自述或特定修订的作者引用。认领冲突由档案函数判断 |
| `memory_profile_mention` | 按当前来源版本和实际引文查询被引用的发言人及渠道元数据支持的提及。角色不授予操作权限 |

[档案查询](../../backend/src/main/resources/com/linkmind/memory/MemoryMapper.xml)使用的 `memory_entity_members()` 和 `memory_private_links()` 是 SQL 函数，不计入表或视图数量。档案访问与对外分享分别核验。

## 迁移和复核

[V108](../../backend/src/main/resources/db/migration/V108__stable_entity_mentions.sql) 把主题里的对象数组迁到独立引用，保留“未分析”和“已分析但没有对象”的区别。[V109](../../backend/src/main/resources/db/migration/V109__transactional_entity_references.sql) 删除 V108 的三个外键，由[整理事务](../../backend/src/main/java/com/linkmind/memory/dreaming/MemoryOrganizer.java)核对归属、版本与写入结果。[V110](../../backend/src/main/resources/db/migration/V110__progressive_profiles.sql) 只增加可空的发言人引用、发言人视图并更新对象查询函数。旧记录不会自动认领账号。

[V111](../../backend/src/main/resources/db/migration/V111__assistant_memory_reset.sql) 的 `memory_clear_shared` 按工作区清理长期资料、证据、授权、排队任务与派生索引。保留 `memory_owner` 并递增版本。两个来源视图排除清空时刻及更早的原话，普通聊天原件仍可见。原 MAIN 会话软删除，唯一索引只约束当前会话。助手偏好以 `deleted` 标记删除并保留版本，防止旧请求重复清理。

[V112](../../backend/src/main/resources/db/migration/V112__snapshot_learning.sql) 在渠道表 `social_exploration` 加入默认关闭的 `learn_snapshots`。开启后新快照沿用普通社交提炼队列。两次迁移后记忆表总数不变，字段从 217 增至 218。

[V113](../../backend/src/main/resources/db/migration/V113__profile_evidence_lookup.sql) 保留全部证据与适用期条件。按候选逐条核验，避免一个档案触发无关修订的证据检查。见[目录和档案实测](entities.md#目录和档案实测)。

[V114](../../backend/src/main/resources/db/migration/V114__profile_self_introduction.sql) 仅替换发言人视图。核对同一工作区、主来源、版本和仍可见的非确认引文，排除转引及观察快照。整条笔记的陈述分类继续保留。关联只影响私人档案展示，账号绑定、动作授权、分享权限和原文都不变。

[V115](../../backend/src/main/resources/db/migration/V115__quoted_reply_evidence.sql) 仅更新 `memory_user_source`。引用回复的选区单独存在 `conversation_quote`，可作为本人证据的内容来自 `conversation_message.text`。仍检查工作区、消息角色、已进入模型的轮次、分支、委托、清空时间和后续来源撤回。视图覆盖仍可见的历史正文，升级不自动重跑旧写入。

[V117](../../backend/src/main/resources/db/migration/V117__review_evidence.sql) 给任务增加两列，增加提及视图并调整档案函数。[V119](../../backend/src/main/resources/db/migration/V119__cited_author.sql) 把作者候选限定到具体修订。未把旧账号的合成标识回填为新的作者依据。

下面的只读查询可在对应数据库复核结构。若回放使用隔离 schema，把 `public` 换成该名称。表和字段按系统目录列出，可另查 `pg_indexes` 获取完整索引定义。

```sql
SELECT c.relname, c.relkind, a.attname,
       format_type(a.atttypid, a.atttypmod) AS data_type,
       a.attnotnull AS required
FROM pg_class c
JOIN pg_attribute a ON a.attrelid = c.oid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relkind IN ('r', 'v')
  AND starts_with(c.relname, 'memory_')
  AND a.attnum > 0 AND NOT a.attisdropped
ORDER BY c.relname, a.attnum;
```
