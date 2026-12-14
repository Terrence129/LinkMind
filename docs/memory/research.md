# 真人怎样探索和认人，LinkMind 借鉴什么

> “你为什么会想到老陈？又为什么说还不能确定那是他的账号？”

[记忆首页](README.md) · [探索设计](exploration.md) · [身份设计](identity.md) · [开源对照](#开源实现能借什么) · [渠道核查](#渠道源码能证明什么)

**核查于 2026-12-14。** 下列研究帮助选择可被反例推翻的设计假设。论文、模拟社会、产品说明、开源代码和本项目测试各自能支持的结论不同。这里没有对真人与模型进行同场实验，也没有引入新依赖。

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

**产品交互对照。** [Apple 通讯录的关联卡片](https://support.apple.com/en-ie/guide/contacts/adrb33f38d93/mac)提供跨账号联合查看的参照。建议在本人问“为什么认为是他”时展示对应称呼、出处、最近核实时间和纠正入口。日常聊天里直接说“这是另一位”也应生效。自动核实无需经过设置页。

## 渠道源码能证明什么

| 优先验证 | 已读的固定版本证据 | 实号实验及失败后的处理 |
| --- | --- | --- |
| 微信联系人与朋友圈 | agent-wechat 95a1232e [资料类型](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/shared/src/native.generated.ts#L2606-L2620)有可空签名。[客户端](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/shared/src/native-social.ts#L58-L84)有动态流、个人相册、单条刷新和媒体读取，涉及本地缓存 | 用[内置 wx](../channel/wechat-client.md)验证相同版本能否读取。对比朋友可见、部分可见、删除后强制刷新、空签名与旧缓存。核对读取是否留痕、原生缓存能否按授权清理。只有缓存时不称为最新。未获保存许可且不能避免落盘时，停用该读取 |
| 抖音个人资料与作品归属 | [构建](../../channels/douyin/build.sh)固定 douyin-im f6eee669。[用户目录](https://github.com/zhinjs/douyin-im/blob/f6eee669c39094224e00c6b877e1964d9da4e393/src/services/im/user-directory.ts#L181-L211)核对 secUid，[映射](https://github.com/zhinjs/douyin-im/blob/f6eee669c39094224e00c6b877e1964d9da4e393/src/services/im/user-directory.ts#L263-L282)包含昵称、头像及部分关系字段。[好友对象](https://github.com/zhinjs/douyin-im/blob/f6eee669c39094224e00c6b877e1964d9da4e393/src/sdk/contacts/friend.ts#L52)另有签名字段。当前桥接按目录缓存处理，没有据此推断完整主页和作品流 | 先验证原生分享中作者 ID 与主页稳定 ID 的可核对关系。分开测私密作品、已删除、分享者与作者不同、是否有完整媒体及访客记录。没有可靠映射时保留作品来源，不把分享者当作者 |
| 两端连起来 | 目前没有证据表明两个渠道天然共用一个人物标识 | 用两名同名联系人和一个共用号，先盲测可得材料，再由参与者揭示正确答案。记录哪些账号只能得到单向自述、哪些能独立核实。无法取得时保留候选，用户不承担补录任务 |

优先跑最后一行的跨平台小样本，找出真实渠道究竟能提供什么证据，再决定需要补哪些读取能力。若双向可核实资料极少，先提高自然介绍和有出处的接续覆盖，单独报告自动确认的覆盖率。不得为了提升数字用同名、相同头像或共现次数代替身份依据。
