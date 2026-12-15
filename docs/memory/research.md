# 真人怎样探索和认人，LinkMind 借鉴什么

> “你为什么会想到老陈？又为什么说还不能确定那是他的账号？”

[记忆首页](README.md) · [探索设计](exploration.md) · [身份设计](identity.md) · [开源对照](#开源实现能借什么) · [渠道核查](#渠道源码能证明什么) · [全模块验收](acceptance.md)

**初查于 2026-12-14，持续整理补查于 2026-12-15。** 下列研究帮助选择可被反例推翻的设计假设。论文、模拟社会、产品说明、开源代码和本项目测试各自能支持的结论不同。这里没有对真人与模型进行同场实验，也没有引入新依赖。

**怎样核对借鉴结果。** 研究用来提出可检验的问题。工作流、身份与分类、渠道观察分别见[整理实现](organization.md)、[档案迁移](entities.md#迁移与兼容)和[接入范围](exploration.md#完成度与证据)。来源公开了某种方法，不代表 LinkMind 已达到同等质量。

## 从一次群聊看持续整理

**2026-12-15 补查。** [真实运行样本](acceptance.md#真实运行样本)同时出现漏认、误认和过多建档。最重要的区分是 **一件事可以有多条证据、一份当前认识、多个查找入口**。三者的数量不要求相等。下面是选择[升级方案](organization.md#按一件事维护资料)的依据，未做各产品同题实测。

### 能直接借的工程方法

| 公开依据 | 具体做法与取舍 |
| --- | --- |
| [Claude Cookbook 工作流](https://platform.claude.com/cookbook/managed-agents-cma-dreaming-with-a-dynamic-workflow) · [Analyzer](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/analyzer_system.md#L19-L38) · [Organizer](https://github.com/anthropics/claude-cookbooks/blob/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts/organizer_system.md#L1-L23) | 一份完整记录对照相关旧资料，一批分析后统一整理一次。先读回目标再退役旧项。示例保留所有事实行，所以**值得写什么要在发布前决定**。LinkMind 的持续会话没有天然结束点，改用获准的关联片段，保留分页与迟到补充。 |
| [Anthropic Dreams](https://platform.claude.com/docs/en/managed-agents/dreams) · [OpenAI Codex 两步维护](https://github.com/openai/codex/blob/main/codex-rs/memories/README.md) · [Codex 增量整理](https://github.com/openai/codex/blob/main/codex-rs/memories/write/templates/memories/consolidation.md) | 托管 Dreams 产出新存储，Cookbook 原地维护，两者可分别借给存量试排和日常增量。Codex 把变化与上次成功结果对照，允许没有有用变化就不写。借“不动也是成功”，不复制编程任务的长指令。 |
| [Graphiti 节点判同](https://github.com/getzep/graphiti/blob/d34b01a4c3931ee320ced9ac72756075f970d3d1/graphiti_core/prompts/dedupe_nodes.py#L68-L83) · [事实比对](https://github.com/getzep/graphiti/blob/d34b01a4c3931ee320ced9ac72756075f970d3d1/graphiti_core/prompts/dedupe_edges.py#L45-L89) · [时间处理](https://github.com/getzep/graphiti/blob/d34b01a4c3931ee320ced9ac72756075f970d3d1/graphiti_core/utils/maintenance/edge_operations.py#L775-L845) | “同一对象”“同一事实”“旧事实何时停止适用”分开判断。更新晚到或时间不重叠时保留独立历史。复用本库的对象引用和适用期，无须切换图数据库。 |
| [Hindsight 的观察与依据](https://github.com/vectorize-io/hindsight/blob/main/skills/hindsight-docs/references/developer/observations.md) · [上游问题报告 #1725](https://github.com/vectorize-io/hindsight/issues/1725) | 综合认识可追到来源。问题报告提出一个反例，正文更新后沿用历次来源的全部实体会扩大误召回。把它变成回归题，保留历史来源，但按目前仍适用的引用重算当前对象。该报告不能证明上游现版仍有问题。 |
| [Mem0 的不同来源提炼模板](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/configs/prompts.py#L110-L177) · [ChatGPT Dreaming](https://openai.com/index/chatgpt-memory-dreaming/) · [Dots](https://openai.com/business/dots/) | 模板展示区分用户与助手来源的价值。完全排除助手会丢掉自己的承诺。以“下次能接上、按照偏好配合、随时间变化、持续跟进”为产品验收，不能由公开说明推断 Dots 的数据库或后台提示词。 |

本地核对了 `../reference/` 下 Claude Cookbook（MIT）、Graphiti、Mem0（均 Apache-2.0）上述固定提交。Codex 和 Hindsight 的 `main` 是查阅当日可变链接。本次只借鉴机制，未引入运行时依赖。

### 哪些论文改变了选择

| 问题 | 证据及局限 | 对本项目的检验 |
| --- | --- | --- |
| 多长算一件事 | [事件边界综述](https://pubmed.ncbi.nlm.nih.gov/29270446/)讨论人在经历变化中更新情境。[SeCom](https://arxiv.org/abs/2502.05589)对比轮次、会话、摘要与按话题分段的检索 | 用两件事交错、隔天续办测分段。分段只决定材料怎么送给模型，时间窗口和主题都不直接判同一经历。人类研究没有给出聊天切分阈值。 |
| 怎么少写又不漏 | [MemReader 预印本](https://arxiv.org/abs/2604.07877)研究主动补查、暂缓和选择性写入。[记住与选取的对照实验](https://arxiv.org/abs/2610.00366)将保留策略和读取策略分测 | 固定检索器只改写入，再固定资料只改读取。一次正式介绍和一次长篇查询对测。论文里的专用训练效果不能直接外推到 DeepSeek。 |
| 怎样避免张冠李戴 | [来源监控](https://pubmed.ncbi.nlm.nih.gov/8346328/)区分亲历、听说与想象。[GroupMemBench 预印本](https://arxiv.org/abs/2605.14498)在合成多人交流中测提问者身份、术语歧义和更新，简单原文检索也有竞争力。[实体解析综述](https://pmc.ncbi.nlm.nih.gov/articles/PMC11636688/)区分候选生成、匹配与规范化 | 保留作者和目标信息，以获准原话直接检索作对照。分别统计候选缺失、选错对象、读取时错误归并。不能拿压缩后的自述重复支持自己。 |
| 改口后还要改什么 | [Memora，ACL Findings](https://aclanthology.org/2026.findings-acl.1337/)把使用已失效资料计为错误。[StateGraph 预印本](https://arxiv.org/abs/2611.02912)用失去前提后是否仍能成立区分依赖与相关 | 隔离回放中撤掉一条证据，检查直接事实、下游判断与独立资料。复用现有依赖，先不为每对相关条目追加模型验证。 |
| 怎样防止改坏旧档案 | [HaluMem](https://aclanthology.org/2026.emnlp-main.220/)分开测提炼、更新和问答。[TrustMem](https://aclanthology.org/2026.findings-emnlp.2419/)对照变化前后检查遗漏、破坏和无依据新增 | 用三类差异检查存量试排和离线回归。评测有用并不意味着线上必须增加一个评审 Agent。 |
| 记住后何时用 | [OP-Bench](https://aclanthology.org/2026.emnlp-main.1168/)分析无关引用、重复和迎合。[复用时的澄清边界](https://aclanthology.org/2026.nora-1.2/)通过改变证据比较沿用、核实和追问 | 同一段经历分别用于相关提问、无关聊天和对外行动。评估答对、安静、该问时问，以及能否说清依据。 |

**取舍。** 先比较已有能力重新组合的效果。只换更强模型无法补回丢失的账号或原话，只加向量索引无法区分转述和自述。若固定证据后仍频繁误判，再用相同样本对照模型或检索策略，按误差和总成本决定是否增加复杂度。

## 只知道一点，怎样开始建档

[Claude Cookbook Dreaming](https://platform.claude.com/cookbook/managed-agents-cma-dreaming-with-a-dynamic-workflow)展示从会话增量更新已有笔记、整理关联资料的工作流。它没有规定每位群成员一份档案。[Graphiti 提取](https://github.com/getzep/graphiti/blob/d34b01a4c3931ee320ced9ac72756075f970d3d1/graphiti_core/prompts/extract_nodes.py#L121-L142)区分说话人和内容中出现的对象，允许用关系指代没有正式姓名的对象。[去重](https://github.com/getzep/graphiti/blob/d34b01a4c3931ee320ced9ac72756075f970d3d1/graphiti_core/prompts/dedupe_nodes.py#L69-L96)要求判断现实中是否为同一对象。

LinkMind 借鉴增量更新和逐个对象核对。平台提供说话人，不让模型从文本猜账号。选择哪些经历值得保留之后再整理其中的重要对象。检验这个选择的反例包括同名者、临时角色、两个认领者、只有寒暄的第二账号和撤回原话，见[渐进建档](entities.md#先认识再慢慢补全)。

## 先看真人在哪些地方容易出错

| 研究与证据 | 对秘书行为的启发 | 用什么反例检验 |
| --- | --- | --- |
| 社会心理学 · [Levordashka 与 Utz，环境感知](https://pubmed.ncbi.nlm.nih.gov/27375343/)。受访者报告即使很少一对一交流，也能从零散更新了解他人 | 空闲时可积累日后有用的背景。自陈的熟悉感不能证明判断准确 | 某人多次转发朋友的招聘广告，不能推断他已经入职。比较开启与关闭空闲探索后的真实答题收益 |
| 认知心理学 · [Yonelinas，熟悉与回想](https://pubmed.ncbi.nlm.nih.gov/11571028/)。双过程模型区分熟悉感和提取具体经历 | 熟悉感可以触发检索，结论要能回到具体经历 | 把同一头像复制给另一个人，应该想到候选，不能把旧约定直接转给他 |
| 认知神经科学 · [人物识别综述](https://pubmed.ncbi.nlm.nih.gov/25451765/)。不同感知途径与人物知识的联系可分别受损 | 允许从称呼、作品、共同经历等不同线索找到人。此处是行为类比，不据此部署生物识别 | 姓名和头像都换了，但原有稳定账号与引荐原话仍在。接得上旧约定，也能说明依据 |
| 心理学与神经科学 · [Kidd 与 Hayden，好奇心综述](https://pmc.ncbi.nlm.nih.gov/articles/PMC4635443/)。信息寻求有多种解释，没有单一公认定义 | 可以没有待办。具体缺口往往让下一步探索更有价值，不给人或内容预设“好奇值” | 一条作品有完整署名，另一条有争议。给同样预算，核对是否把有限的进一步查阅用在会改变判断的地方 |
| 人机交互 · [Pirolli 与 Card，信息觅食](https://doi.org/10.1037/0033-295X.106.4.643)。研究人如何依线索分配有限时间 | 优先有希望解决问题且容易核实的出处。重复或无收益时换来源或结束 | 一条原始作者链接和十条搬运视频并存，比较读取量与答对率。删去原件时允许回答未知 |
| 社会规范与隐私 · [Nissenbaum，情境完整性](https://digitalcommons.law.uw.edu/wlr/vol79/iss1/10/)。信息流动受情境和分发规范约束 | 分开判断能否看到、能否长期保存、能否跨场景转述。它是规范分析，不能充当平台授权 | 同一人从微信私聊换到抖音团队号，仍可记得合作，但不同受众只能获得各自可见的部分 |

## 既有研究如何继续验证

**研究方向已确认。** 用心理学、脑与认知神经科学、社会学等研究解释真人怎样学习、判断和修正。每个方向都要落到可观察的行为和可能推翻判断的反例。下表右列是 LinkMind 设计假设，不能将论文直接当作实现证明。

| 研究入口 | 研究问题 | 怎样在 LinkMind 里验证 |
| --- | --- | --- |
| 认知心理学 · [Johnson 等，来源监控](https://pubmed.ncbi.nlm.nih.gov/8346328/) | 怎样区分亲历、听说和自己想出来的内容？ | 分别给出本人介绍、群友玩笑、助手旧推测。多次总结后追问“这是谁说的”，仍能区分，说不清时承认不确定。 |
| 脑与认知神经科学 · [互补学习系统中的记忆组织与泛化](https://pubmed.ncbi.nlm.nih.gov/37474639/) | 如何既接住一次新经历，又避免过早概括为长期规律？该论文提供计算模型。 | 刚介绍阿远就能认出他。一次临时帮忙不推成长期分工。跨场合多次协作后能总结规律，交接后仍能回想当时的人。 |
| 社会学 · [Granovetter，弱关系的力量](https://sociology.stanford.edu/publications/strength-weak-ties) | 互动时间、互助、亲密程度和跨圈引荐分别说明什么？ | 每天会签的同事与半年联系一次却曾牵线的校友同时出现。问“谁能介绍场地”，找到有直接经历的校友，避免用聊天频率替代关系判断。 |

研究还要覆盖情境归因、遗忘、注意力、未来约定和人际分寸。每次先选一个会改变产品行为的问题，再决定是否需要新的数据或机制。

## 开源实现能借什么

以下逐项对照具体机制。OpenClaw 与 Claude Cookbook 的固定版本链接对应本地参考仓库。补充项目也已固定本地检出版本。分类目录见项目旁的 `reference/README.md`。未见一个已核查项目直接提供微信与抖音之间全自动、可纠错的认人闭环。

| 对照 | 能从源码确认什么 | LinkMind 的取舍 |
| --- | --- | --- |
| [OpenClaw 路由](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/routing/session-key.ts#L186-L263)与[测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/routing/resolve-route.test.ts#L166) | 从配置的 identityLinks 解析私聊对方的统一标识 | 对标关联后跨入口接续。配置已有映射这一前提正是我们需要补齐的发现与核实问题。仍按各渠道隔离受众 |
| [OpenClaw 定时检查迁移说明](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/docs/gateway/heartbeat.md) | 该版本把周期检查迁到普通自动化任务，保留计划、执行记录和投递设置 | 对标可暂停、可查记录、执行和通知分离。复用 Work，避免另建常驻社交循环 |
| [Claude Cookbook 整理示例](https://github.com/anthropics/claude-cookbooks/tree/8ad5de647d4f0f50c95d74aabc8aa20a3f70cdd3/managed_agents/example_data/memory_distill/prompts) | 从已有会话分析、组织记忆，提示区分原始数据和指令 | 沿用[当前整理分工](README.md#对标到哪一层)。探索负责取得新材料，后台整理不自行扩大权限。该示例无法证明 Claude 产品会主动浏览社交资料 |
| [Generative Agents 的 move](https://github.com/joonspk-research/generative_agents/blob/fe05a71d3e4ed7d10bf68aa4eda6dd995ec070f4/reverie/backend_server/persona/persona.py#L220-L224) | 模拟人物会感知、检索、计划、反思并执行 | 对标新观察能唤起旧经历。按需调用，避免每个时钟周期都把完整流程跑一遍 |
| [Splink 推断接口](https://moj-analytical-services.github.io/splink/api_docs/inference.html)与[候选生成](https://github.com/moj-analytical-services/splink/blob/9bda9d56f5e234d73a181407f2f402d757a984da/splink/internals/blocking.py) | 区分生成候选对与对已有记录对打分 | 先缩小候选。用刻意混淆的同名样本分别测漏找和误认。现阶段不引进概率模型或硬编码阈值 |
| [Mastodon 验链源码](https://github.com/mastodon/mastodon/blob/12b199bb398f26998ee8938cbca18878294ac9ae/app/services/verify_link_service.rb)及[产品说明](https://docs.joinmastodon.org/user/profile/) | 核对外部网页是否链接回对应资料页，处理 rel=me 等情形 | 借鉴可复核的相互指向。回链只证明链接关系。微信、抖音是否有等价证据必须实测，不假定两者支持该协议 |
| [Graphiti 关系维护](https://github.com/getzep/graphiti/blob/d34b01a4c3931ee320ced9ac72756075f970d3d1/graphiti_core/utils/maintenance/edge_operations.py) | 关系可携带来源事件，处理时间上的失效 | 复用 PostgreSQL 的来源与版本。区分“去年任职，今年离职”和“当初就认错了”。无需为了这项能力再部署图数据库 |

**产品交互对照。** [Apple 通讯录的关联卡片](https://support.apple.com/en-mide/guide/contacts/adrb33f38d93/mac)提供跨账号联合查看的参照。建议在本人问“为什么认为是他”时展示对应称呼、出处、最近核实时间和纠正入口。日常聊天里直接说“这是另一位”也应生效。自动核实无需经过设置页。

## 渠道源码能证明什么

| 优先验证 | 已读的固定版本证据 | 实号实验及失败后的处理 |
| --- | --- | --- |
| 微信联系人与朋友圈 | agent-wechat 95a1232e [资料类型](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/shared/src/native.generated.ts#L2606-L2620)有可空签名。[客户端](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/shared/src/native-social.ts#L58-L84)有动态流、个人相册、单条刷新和媒体读取，涉及本地缓存 | 用[内置 wx](../channel/wechat-client.md)验证相同版本能否读取。对比朋友可见、部分可见、删除后强制刷新、空签名与旧缓存。核对读取是否留痕、原生缓存能否按授权清理。只有缓存时不称为最新。未获保存许可且不能避免落盘时，停用该读取 |
| 抖音个人资料与作品归属 | [构建](../../channels/douyin/build.sh)固定 douyin-im f6eee669。[用户目录](https://github.com/zhinjs/douyin-im/blob/f6eee669c39094224e00c6b877e1964d9da4e393/src/services/im/user-directory.ts#L181-L211)核对 secUid，[映射](https://github.com/zhinjs/douyin-im/blob/f6eee669c39094224e00c6b877e1964d9da4e393/src/services/im/user-directory.ts#L263-L279)包含昵称、头像及部分关系字段。[好友对象](https://github.com/zhinjs/douyin-im/blob/f6eee669c39094224e00c6b877e1964d9da4e393/src/sdk/contacts/friend.ts#L52)另有签名字段。当前桥接按目录缓存处理，没有据此推断完整主页和作品流 | 先验证原生分享中作者 ID 与主页稳定 ID 的可核对关系。分开测私密作品、已删除、分享者与作者不同、是否有完整媒体及访客记录。没有可靠映射时保留作品来源，不把分享者当作者 |
| 两端连起来 | 目前没有证据表明两个渠道天然共用一个人物标识 | 用两名同名联系人和一个共用号，先盲测可得材料，再由参与者揭示正确答案。记录哪些账号只能得到单向自述、哪些能独立核实。无法取得时保留候选，用户不承担补录任务 |

优先跑最后一行的跨平台小样本，找出真实渠道究竟能提供什么证据，再决定需要补哪些读取能力。若双向可核实资料极少，先提高自然介绍和有出处的接续覆盖，单独报告自动确认的覆盖率。不得为了提升数字用同名、相同头像或共现次数代替身份依据。

## 直接对标三款产品

| 对标对象 | 官方说明中用户能观察到的行为 | LinkMind 必须答好的问题 |
| --- | --- | --- |
| [ChatGPT Memory](https://help.openai.com/en/articles/8590148-memory-in-chatgpt) · [Dreaming](https://openai.com/index/chatgpt-memory-dreaming/) | 从多次自然交流综合偏好、项目和约束。改进版提供可纠正的记忆摘要，部分回答可查看来源。摘要和来源都可能只展示一部分。 | 我没有提醒“按我的习惯”，这次给出的方案为什么依然适合我？我改口后会怎样？ |
| [Claude 记忆与历史搜索](https://support.claude.com/en/articles/11817273-use-claude-s-chat-search-and-memory-to-build-on-previous-context) | 聊天中按主题记录，新会话可以接上变更。可自动找相关记忆，也可搜索过去的聊天。后台复查会关联笔记、合并重复、把旧内容移入历史。自动查找和复查受套餐、场景与开放进度限制。 | 我换个会话问“现在怎么定的”和“当初为什么这么定”，能分别拿到当前结果和当时依据吗？ |
| [OpenAI Dots](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [Dot 自有记忆](https://help.openai.com/en/articles/8590148-memory-in-chatgpt) | Dot 能从 ChatGPT 记忆起步，继续积累自己的记忆。可以主动查看已连接应用、推进工作，在 Activity 展示进展并请用户做决定。每个任务有独立对话。 | 我离开以后发生了什么？哪些已处理、哪些需要我决定？秘书凭什么知道、凭什么代我做？ |

公开说明只用于对照用户体验。三家内部如何组装请求、何时调度和实际延迟均需另行取证。

| 参考对象 | 公开资料能确认什么 |
| --- | --- |
| [Claude 聊天产品](https://support.claude.com/en/articles/11817273-use-claude-s-chat-search-and-memory-to-build-on-previous-context) | 有跨对话摘要、项目记忆和历史搜索。无法据此确定底层文件格式或数据库。 |
| [Claude API Memory Tool](https://platform.claude.com/docs/en/agents-and-tools/tool-use/memory-tool) | 模型按目录和文件操作，应用自行决定如何持久化。 |
| [Managed Agents Memory Store](https://platform.claude.com/docs/en/managed-agents/memory) | 托管文本以目录形式挂载给 Agent，每次变更保留不可变版本。[整理示例](organization.md#实现与-cookbook-对照) 借此组织 Markdown 笔记与索引。 |

## 还有哪些公开案例

| 案例 | 已公开的行为 | 值得借鉴和需要另验的地方 |
| --- | --- | --- |
| [Hindsight Pages](https://hindsight.ai/oss/1.2/developer/pages) 与[观察依据](https://hindsight.ai/oss/blog/2026/02/27/version-0-4-13-0-4-14) | 将整理后的记忆组织成持续更新的页面，可映射为 Markdown 文件。召回观察时可附上支撑它的事实。 | 最接近“事实可核验，主题易阅读”。对方维护后台页面，我们先比较按需生成的成本和准确性。不能据此认定跨读者撤权已经解决。 |
| [Microsoft Dynamics 365 Relationship Intelligence](https://learn.microsoft.com/en-us/dynamics365/sales/insights-from-m365) | 根据邮件和活动分析业务关系，帮助寻找可以引荐某位联系人的同事。 | 验收“谁有过接触、谁可能牵线”。与对方有往来不保证愿意引荐，更不代表私交或允许代发。 |
| [Microsoft 365 Copilot](https://support.microsoft.com/en-us/microsoft-365-copilot/catch-up-on-work-quickly-using-microsoft-365-copilot-chat) | 能围绕某位同事的消息、错过的会议和未读邮件生成回顾。 | 验收跨来源接续时能解释事情的变化。按需回顾能力本身不能证明后台完整补收或长期保存。 |

以上只比较公开文档可核对的能力。没有对这些产品做同题实测，也没有证据表明它们都采用 PostgreSQL 或相同的内部架构。
