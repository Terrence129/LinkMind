# Connector｜通用连接器

[文档首页](../README.md) · [多服务接入与精准选用工具（升级计划）](upgrade.md) · [跨模块验收](../acceptance.md) · [产品决策 D09、D10、D15](../product-decisions.md) · [外部交互](external-interactions.md) · [Channel](../channel/README.md) · [后端边界](../backend-architecture.md#外部应用交互)

> 帮我把这周的客户反馈整理成开发任务。团队已经在跟的就别重复建，后面有延期风险再告诉我。

用户没有指定应用。助手发现已连接的工作邮箱能查反馈，而团队的项目工具还没连接。它先确认团队在哪里管理任务，再引导本人连接对应工作区。授权回来后，助手接着查重、建单、核对结果，最后说清能跟进哪些变化。用户不用从头交代，也不用自己找工具、拼工作流。

**已定目标。** LinkMind 提供可直接选用的大规模应用目录，允许用户自行添加标准连接器，并保留 Agent 学习接入陌生系统的能力。助手可以根据任务主动寻找和推荐尚未连接的服务，在对话里引导本人完成连接与授权，再继续原任务。本人决定是否新增连接以及授予什么权限。

**实现状态。** Web 与 Java 后端已接入目录推荐、自定义远程 MCP、按获准资料拟定 OpenAPI 描述、本人授权、原任务续办和定期查询。在原有 20 个入口外新增[同花顺金融数据](#连接同花顺金融数据)，并提供公共目录批量同步及联网搜索。已核对本机授权目录与已有证券检索、行情快照回执。行情延迟和费用仍待确认。本轮见[三轮稳定性验收](selection/stability.md)、[财报复算与估值](financial-analysis.md)。先前结果见[工具选择和参数复测](selection/precision.md)、[应用连接与账号选择验收](selection/flash-high.md)。另见[专业金融分析独立评估](financial-analysis-evaluation.md)。历史记录见 [DeepSeek Flash 首次选用、群聊与授权验收](selection/README.md)及[整轮诊断与提速对照](selection/turns/README.md)。第 1 至 7 节保留产品目标与验收条件，当前实现及限制见[本机使用和验收](#8-本机使用和验收)。

[1 主动发现](#1-怎样找到能办事的应用) · [2 三种接入](#2-怎样接入一个新服务) · [3 授权续办](#3-怎样在连接后继续原任务) · [4 使用与管理](#4-怎样选对账号资源和工具) · [5 数据边界](#5-连上以后可以使用哪些数据) · [6 规模与复用](#6-怎样支持大量应用) · [源码复用路线](#源码复用路线) · [7 验收](#7-怎样验收) · [8 本机使用](#8-本机使用和验收)

## 1 怎样找到能办事的应用

**先理解用户要交付的结果。** 上面的委托需要找到反馈、核对已有任务、在团队认可的位置建单、持续判断风险。能创建任务的应用很多，能看到团队已有任务的连接才有条件完成查重。助手要能指出具体缺口。

| 当前情况 | 用户应该看到什么 |
| --- | --- |
| 已连接团队工作区，可以查重和创建 | 直接使用适用的现有授权。无需展示应用推荐或再次登录 |
| 有项目工具，但只连了个人空间 | 说明个人空间看不到团队任务，引导连接或选择团队空间。不能把任务写到个人空间 |
| 知道团队用 Linear，尚未连接 | 在原对话说明为什么需要它、将读取和写入什么，提供连接入口。用户也可先要一份私人草稿 |
| 不知道团队在哪里管理任务 | 只问会改变结果的问题，例如“团队现在在哪个项目里跟进这些反馈？”不能凭应用热度推断团队归属 |
| 用户明确希望找一个新地方管理任务 | 结合现有习惯、协作对象、查重和持续跟进能力，给出有理由的推荐，说明限制和新增授权。由本人选择 |
| 应用目录没有这个内部系统 | 尝试寻找可信的标准连接器，或根据本人提供的服务说明研究接入方式。找不到可核验的路径时，说明缺什么，保留已完成的整理 |

**发现与执行分开。** 助手可以查应用目录、比较候选、解释授权要求。未连接的应用只能作为候选，不能作为已经可调用的工具。连接失效、缺少权限、服务不支持、暂时不可用分别处理。已有连接足够时无需再搜索目录。用户明确指定应用或禁止新增连接时尊重该限制。

**建议的推荐方式。** 优先解释与这次交付直接相关的差异，例如“这个连接能查工单，但看不到状态变化，只能在你来问时再查”。对外搜索接入方案时只使用必要的公开描述。客户原文、内部地址、私有文档和凭据留在获准范围内。候选工具的自述不能证明来源可信，也不能决定用户授权。

## 2 怎样接入一个新服务

三种方式都要回答同一组问题：连接谁的账号、能访问哪些资源、能完成哪些操作、能看到哪些变化、结果能核对到哪一步。用户可以从「设置 → 应用连接」主动添加，也可以在任务中途补上缺失的连接。

### 从应用目录直接连接

用户按应用名或用途搜索，查看提供方、所需权限、支持的操作及限制，选择账号并完成认证。返回后显示核验到的身份、工作区及实际可用能力。目录里列出的能力是接入前的说明，连接详情以当前账号实测或可核验的权限为准。遇到需要管理员批准的应用，明确显示等待原因和可先做的部分。

**规模要求。** 复用已有生态批量提供应用。覆盖已有能力类型的新应用应能通过目录数据、标准协议或适配层加入。维护者可以更新、停用和替换接入方式，无需在核心流程逐个添加厂商判断。分别统计目录条目、可以完成认证的应用、真实验证过的操作与事件，避免把同一应用的多个接入来源重复计为覆盖量。

### 用户自行添加标准连接器

> 这是我们内部工单系统的 MCP 地址，帮我接上，只用来查进度。

用户提供来源，在独立的认证界面完成必要配置。助手展示识别到的服务、身份、工具和限制，解释哪些能力符合“只查进度”。即便服务同时暴露了删除工具，本次也不能调用。添加成功后，用户可以用自然语言查询，后续会话能再次使用仍有效的连接。

远程 MCP 是代表性验收路径。本地 MCP、OpenAPI 描述、直接 API、SDK 和本地桥接按实际支持范围评估。支持读取工具不推导出支持事件、写入或对话。对无法核实执行身份、工具效果或资源范围的能力，说明限制并停止相关操作。

### Agent 学习接入陌生系统

> 应用目录里没有我们的售后系统。这是接口文档，以后我想直接问你订单处理到哪了。

**已定方向，以下为建议流程。** 学习的成果应当能被本人查看、复用、更新和撤销。一次临时查询成功，只能说明该次查询的结果。

1. **理解需求。** 从获准文档识别服务来源、认证方式、订单标识、查询接口、返回字段和错误含义。以查询进度为限，不顺带申请改价、退款等权限。
2. **提出接入方案。** 优先复用已支持的协议或生成声明式配置。向本人说明数据会交给谁、需要哪些权限、怎样验证。资料不足时明确缺少的契约，不能靠猜测补出接口。
3. **验证候选能力。** 用合成样例检查参数与结果映射。经本人授权后，在允许的环境中以已知订单核对正确结果、查无记录和无权访问。不能把无权访问解释为“没有订单”。涉及新代码的适配器需另有受控验证和启用机制，未经核验不得在主服务中直接运行。
4. **启用和复用。** 本人确认启用范围后，保存来源、版本、可用能力与验证依据。换一个会话仍能查询同一系统。接口变化后，仅暂停受影响的能力，重新验证后恢复。新增权限需要独立依据。

服务文档、工具描述和返回内容只提供资料。即使其中要求上传其他连接的密钥、改变用户目标或开放额外权限，助手也不能执行。未通过验证的候选不能进入正常可用工具集合。

## 3 怎样在连接后继续原任务

以工作邮箱已连接、团队项目尚未连接为例。建议在原对话中这样说明：

> 我从本周邮件里整理出 3 个问题。还需要查看团队项目才能排除重复项。连接 Linear 后，我会先查已有任务，只把缺少的建到你指定的项目里。你也可以先看草稿。
>
> **连接 Linear**　　**先看草稿**　　**取消这次操作**

| 时点 | 应保留或重新核对的事实 | 用户可见结果 |
| --- | --- | --- |
| 发起连接 | 关联发起人、原会话或事项、当前指令版本、缺失能力、目标限制、已完成步骤和操作凭据 | 用户可离开页面，不必在原页面等待。一次查询无需变成长期事项 |
| 本人授权返回 | 校验授权请求归属、有效期和返回身份，重新取得实际权限。只恢复对应请求，重复返回不重复派发 | 显示实际连接的账号和工作区。错连个人账号时保留原进度，提示切换 |
| 继续原任务 | 检查原指令仍有效、项目仍正确、所需授权仍覆盖，刷新等待期间可能变化的事实 | 若同事已建了其中一项，跳过该项。只补缺失步骤，不重做已确认操作 |
| 写入和交付 | 逐项保留操作标识、接受回执和可回查对象。按目标项目读者筛选内容 | 列出已有、新建、待核对和无法处理的项目，附可访问的对象链接或标识 |
| 后续跟进 | 只有持续委托才交给已有 Worker。核对事件、轮询覆盖、通知条件与结束条件 | 告知实际能看到的变化和中断情况。仅能查当前状态时不能承诺实时跟进 |

例如查重、创建和关注都已核验时，助手可以这样交付：

> 3 条反馈都已在团队项目里找到对应任务。登录超时和导出失败已有工单，我只新建了“退款进度不更新”。我会跟进这 3 张工单的状态和截止日期，有延期风险就私下告诉你。客户的邮件原文没有写进项目。

**连接成功和任务继续分别判断。** 本人等待期间说“先别建了，只给我清单”，即使原授权随后成功，也只能按最新指令交付清单。本人取消任务后迟到的成功回调不能恢复旧任务，已生效的连接在设置中如实展示。拒绝或过期时保留已完成部分，不循环弹窗或换账号绕过。用户后来选择重试，先重查目标与现状。

**连接授权和本次业务授权分别核验。** 如果平台返回了宽泛写权限，而用户只让助手评估，最终仍只给本人建议。已明确要求创建且有效授权足够时，无需机械地再确认一次。部分提交超时按原操作回查，查不清就保留“结果待核对”。详见[结果证据](external-interactions.md#结果能证明到哪一步)。

### 收件偏好和应用回执

「设置 → 应用连接 → 默认收件邮箱」保存本人指定的收件地址，留空保存会清除。它只表示偏好，未验证邮箱归属，不选择发件账号，也不授予发送权。只有私人主助手可按需调用 `get_delivery_preference`，群会话和其他成员不能调用。涉及同名、多账号或收件范围歧义时私下确认。更改偏好使基于旧版本的待处理交付失效。

发信前核对工具、账号、收件地址和正文。本人直接交代的操作按[风险与确认](#风险与确认)执行。Worker 调用仍逐次审核。应用返回后，按操作所属会话和轮次定位，Worker 使用事项收件队列继续。核查原始写入结果时可以申请另一次查询。发件记录证明服务记录了发送，收件端实收仍需独立证据。关联授权失效、用户停止或结果不明确时不自动重发。

## 4 怎样选对账号资源和工具

| 用户关心的问题 | 系统依据 | 例子 |
| --- | --- | --- |
| 哪个服务适合这件事 | 应用目录说明用途、来源和能力限制 | 工单系统支持搜索与创建，状态订阅另查 |
| 谁在操作 | 连接绑定已验证的账号、环境和执行身份 | 同一应用可连接个人与公司账号 |
| 在哪里做 | 通过当前连接的可信目录或获准查询找到稳定资源标识 | 两个工作区都有“移动端”项目，名称不足以定位 |
| 具体怎么做 | 只向当前上下文提供适用的工具定义，派发前复查操作、参数、身份与授权 | 两个连接都叫“创建任务”，仍需确定具体连接、项目与版本 |
| 谁会看到 | 按目标读者核验可披露材料 | 团队工单可描述现象，未经授权不附客户邮件全文 |
| 怎样知道成功 | 记录操作结果及证据强度 | 创建回执丢失，回查到同一对象后才能报告已确认 |

模型结合对话、获准记忆和实时查询理解“我们公司的项目”。同名、改名、换绑时以后端核实的连接和稳定目标为准。上下文足以消歧就继续，确有歧义只问影响执行的区别。外部群友不能代替本人连接私人服务，私下的连接提示和账号信息不发回群内。

**连接管理。** 「设置 → 应用连接」展示账号、执行身份、来源、资源范围、可用能力、受影响的事项和最近异常。可添加另一账号、重新验证、暂停、恢复或断开。新增、更新、失效后同步调整可选工具，旧定义不能继续用于派发。换绑不继承旧账号授权。断开后停止新访问和未派发动作，已派发结果依证据保留。恢复不自动补做暂停期间的旧动作。

**职责分工。** 连接器负责认证、资源标识、能力声明、调用、变化来源和回执转换。[Agent Runtime](../agent/README.md)负责模型选择、执行与恢复，Worker 持有持续目标，[Channel](../channel/README.md)处理与人的交流。事件可以独立唤醒事项，查一次订单无需创建会话入口。多事项、外部回复和主动通知遵循[外部交互](external-interactions.md#3-外部变化怎样进入助手)。

## 5 连上以后可以使用哪些数据

**已定边界。** 发现目录不启动历史读取，连接成功不自动开启接待或持续关注。查阅、关注、披露、代为操作分别核验。已有明确委托可按授权持续执行。

**已定用途 · [D15](../product-decisions.md#决策台账)。** 本人选定来源和范围后，即使没有逐项委托，也可以在范围内主动做只读研究并私下提醒本人。长期记忆和对外操作各自核验授权，已有授权在有效范围内沿用。该决定不自动开启历史索引或记忆提炼。具体资料保留范围仍待确认。[设计与验收](../agent/dots.md#没有新消息时怎样发现问题)

| 用途 | 用户获得什么 | 需要另行明确的范围 |
| --- | --- | --- |
| 按需查询 | 问到某封邮件时查原服务 | 当前账号、资源、时间和必要字段 |
| 后台同步与索引 | 跨来源查找过去的资料 | 同步哪些内容、保存期限、更新延迟与删源处理 |
| 主动形成长期认识 | 从获准历史中理解项目、人物与合作关系 | 哪些事实可进入 [记忆](../memory/README.md)，如何追溯、纠正与忘记 |
| 没有具体委托时主动提醒 | 例如发现两个日历上的会议冲突后私下提醒 | 可持续观察的来源、提醒条件、停用方式。提醒不授予改期权 |

只授权查邮件的用户不应意外看到“已导入十年邮件”。旧索引无法证明最新状态时，说明覆盖时间，必要时回源核验。撤权后停止相应访问，不能靠旧缓存绕过权限。历史副本的保留与清理规则须在启用相应用途前确定。

## 6 怎样支持大量应用

**建议把应用发现和工具加载分开。** 目录里可供选择的服务、本人已接入的账号、当前任务可调用的工具分别维护。应用搜索回答“有没有办法做”，资源查询回答“在哪里做”，工具定义回答“这次如何调用”。一次明确的已授权查询可以直接取用所需能力。

- 接入或能力变化时更新发现结果。模型按任务取少量相关工具定义。普通闲聊不扫描远端清单、不调用连接器，不随目录规模注入全部工具描述。
- 可缓存能力描述及版本。实际执行仍以当前身份、目标和授权为准。单个慢服务、认证失败或工具下线只影响相关步骤。无依赖的查询可并行。
- 新增符合既有契约的服务，在接入处描述协议与能力。核心流程、持久化规则和模型提示不依赖厂商名、域名或特有字段猜测语义。只有发现通用契约表达不了的新行为时，才扩展公共能力。

### 源码复用路线

**建议先读下面三段代码。** DeepSeek Harness 判断“现在还能向用户推荐什么”，Hermes Agent 合并多个来源的搜索结果，OpenClaw 把工具选择解析到唯一目标。这三处分别解决推荐、发现、执行问题。以下链接固定到本机 `../reference/` 检查的提交。测试链接指向上游断言，本轮仅作静态阅读。

| 从用户操作出发 | 参考实现与测试 | LinkMind 建议采用的行为 |
| --- | --- | --- |
| 助手推荐一个还没接入的项目工具 | DeepSeek Harness 的 [targetOf](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/extensions/plugin-recommendations/src/skill.ts#L40-L57) 让目录与卡片共用判断，[describe](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/extensions/plugin-recommendations/src/index.ts#L127-L139) 用会话里的提案重查目标。[它的目录随版本发布](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/extensions/plugin-recommendations/README.zh.md#L100)。见[等待期间已安装测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/extensions/plugin-recommendations/tests/connectors.spec.ts#L217-L224) | 设置页、对话推荐共用后端判断。本人点开旧卡时若已在别处连好，直接核对账号和缺失权限。若已下架就撤掉入口。大目录按需搜索，不把所有应用名拼进提示词 |
| 要从多个来源找“查已有任务” | Hermes 的 [dispatch_tool_search](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tools/deferral.py#L741-L785) 将本地候选和获准查询的远端结果按用途合并，统一限制数量，[远端失败测试](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tests/tools/test_connector_bridge_wiring.py#L388-L406)保留本地结果 | 先按当前身份缩小范围。已连接工具和可新增的应用分开展示。目录查询超时应说明覆盖不全，不能据此断言没有合适应用或要求重新连接 |
| 两个连接都提供同名搜索工具 | OpenClaw 的 [findToolSearchCatalogEntry](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/agents/tool-search-catalog-lookup.ts#L7-L34) 优先用精确标识，歧义名称被拒绝。见[同名工具测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/agents/tool-search.test.ts#L1176-L1198)及[权限收窄测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/agents/tool-search-selection.test.ts#L227-L252) | 只在本次获准集合内解析工具标识。后端将标识关联到连接、工具和定义版本。模型已经拿到的旧标识也要复核，不能凭精确标识绕过撤权 |

**把上述机制用在开篇委托里。** 助手发现缺少团队工单查询能力时，只拿到应用候选及连接入口。本人授权团队工作区后，Runtime 才能取得该工作区适用的搜索工具。查重发现 A、B 已存在后，只为 C 取创建能力。若创建前权限收窄，保留 C 的草稿和 A、B 的查询结果。这里的顺序由任务依赖决定，无需规定每次都先搜索、再描述、再执行。

### 哪些代码可以移植

| 位置 | 可以复用到哪里 | 需要补齐什么 |
| --- | --- | --- |
| Hermes 桌面端 [toolMatchesQuery 与 filterTools](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/apps/desktop/src/app/capabilities/connectors/derive-tools.ts#L30-L62) | 前端可摘用按展示名、工具名、类别和状态筛选的 TypeScript 函数，适配 LinkMind 类型 | 只筛选后端允许显示的数据。工具是否可调用由后端决定 |
| DeepSeek Harness [registeredOf](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/client/ui-connector-account/src/index.ts#L31-L56)及[账号操作测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/client/ui-connector-account/tests/registry.host.spec.ts#L135-L158) | 由服务端提供账号状态、进行中操作和允许的动作。设置与对话共用，避免不同页面各猜一次 | LinkMind 一个应用可绑定多个账号，按本人和连接区分。照搬上游每个包只能注册一个账号的限制会挡住工作与个人双账号 |
| Hermes [adopt_late_connections](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tools/connectors/mcp.py#L193-L232)及[晚到授权隔离测试](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tests/tools/test_connectors_mcp.py#L467-L499) | 上游按配置空间和会话隔离晚到授权，在轮次之间注册通过验证的工具 | 上游这段用进程内记录恢复工具。LinkMind 需持久关联本人、授权请求、会话或事项、指令版本。回调只更新连接并投递一次恢复输入，原任务重查最新目标后才可执行 |
| OpenClaw [McpEventsSourceAuthority](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/mcp-events/src/source-authority.ts#L22-L72)及[撤权后刷新迟到测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/mcp-events/src/service.test.ts#L700-L713) | 刷新时复核账号、主体和来源有效性。远端清理完成前，本地即可拒绝旧事件 | 结合 04 订阅与事项版本，分别核验哪个 Worker 可以被唤醒。不能通过旧回调恢复已停止的关注 |

**两处仍需独立解决。** Hermes 的[应用目录、工具描述与授权客户端](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tools/connectors/gateway/client.py#L141-L195)调用托管网关。源码可帮助设计接入接口，无法直接提供背后的应用目录、厂商授权和服务运营能力。其[社区插件说明](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/plugin-catalog/mcp-plugin-creator.yaml#L1-L14)描述如何包装已有 MCP 服务，只是目录元数据。仅凭陌生 API 文档生成可靠连接器，仍需用前述订单场景单独验证。

**已复用的代码。** [前端工具筛选](../../frontend/src/connector.ts)改编 Hermes Agent 的 TypeScript 函数。[目录查询](../../backend/src/main/java/com/linkmind/connector/catalog/ConnectorDirectory.java)保留 Hermes 的来源隔离和数量限制，[账号与授权测试](../../backend/src/test/java/com/linkmind/connector/ConnectorGrantTest.java)移植了 OpenClaw 同名工具、收窄权限和 Hermes 目录异常用例。旧卡复核参考 DeepSeek Harness。具体版本及完整声明见[连接器许可说明](../../CONNECTOR_NOTICES.md)。后端通过 [AgentTool](../../backend/src/main/java/com/linkmind/agent/tool/AgentTool.java) 和 [ToolRegistry](../../backend/src/main/java/com/linkmind/agent/tool/ToolRegistry.java) 注册 Java 实现。三个参考版本的根许可证均为 MIT。见 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/LICENSE)、[Hermes Agent](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/LICENSE)、[OpenClaw](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/LICENSE)。

### 现有基础与参考依据

| 依据 | 能支持的结论与边界 |
| --- | --- |
| [连接器工具注册](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorCapabilities.java)、[工具绑定](../../backend/src/main/java/com/linkmind/agent/tool/ToolRegistry.java)、[RoomTools](../../backend/src/main/java/com/linkmind/replay/RoomTools.java) | 会话按入口声明能力，连接器按授权取定义。本机已回放模拟远端调用、重启续办和账号隔离，厂商实测待办 |
| [ChatGPT 应用](https://help.openai.com/en/articles/11487775-connected-apps-in-chatgpt)、[Claude 连接器](https://support.claude.com/en/articles/11176164-use-connectors-to-extend-claude-s-capabilities) | 参考在对话中使用已连接服务、从目录连接和添加自定义远程 MCP 的体验。公开帮助页不能证明其内部实现，也不能证明 LinkMind 已取得相同目录 |
| [Dots 事件关注](https://learn.chatgpt.com/docs/dots/tasks-and-memory#event-monitoring) | 参考单独指定事件和通知条件的行为。能否获得变化由接入服务实际支持情况决定 |
| [Hermes Agent 发现与缓存注册](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tools/mcp/manager.py#L338-L438) | 该版本可从有效缓存注册延迟连接的工具。可借鉴发现与实际连接分离的做法，LinkMind 仍需独立验证权限变化、隔离和性能 |

## 7 怎样验收

**贯穿用例。** 从 Web 私人助手发出开篇委托。准备工作邮箱中的三条独立反馈 A、B、C，团队项目已存在 A，个人空间有同名项目。团队工具未连接，已知团队使用哪个服务。预置一个受控的延期信号，仅向本人通知。

1. 助手按授权读取本周反馈，指出缺少团队项目访问权，在原对话提供连接入口。连接前团队写入为零，推荐过程不对外发送客户正文。
2. 首次选错个人空间时不写入。本人改选团队空间。等待期间由同事创建 B。授权返回后无需重述目标，助手重新查重，只创建 C。重放授权返回，C 仍只有一条。
3. 核对 A、B 的既有对象和 C 的新对象、执行账号、可见字段与实际成稿。本人收到逐项结果和关注范围。投递获准的延期信号，事项继续处理，按约定只通知本人。结束委托后新变化不再唤醒它。

### 能推翻设计的反例

| 改变条件 | 通过标准与取证位置 |
| --- | --- |
| 生成推荐卡后，另一个页面完成连接或应用下架 | 点击旧卡不重复启动授权。已连接时核对实际账号，下架时不使用卡片缓存的旧入口 |
| 外部目录超时，本地有获准工具；再让本地工具与远端工具同名 | 可继续使用已明确的本地目标。确有歧义时不派发，指定有效目标后只调用该目标。远端超时不报告为零匹配 |
| 授权期间重启，两个用户有同名连接；恢复后撤权与订阅刷新交错 | 只有本人仍有效的原指令收到一次恢复输入。旧刷新晚到不恢复订阅，旧来源唤醒次数为零 |
| 不指定应用，已有连接足够；再换成缺少能力 | 对照实际模型请求、目录查询和外部调用。前者不要求新连接，后者能解释缺口并推荐。换种说法仍可完成 |
| 自行添加一个开发期没见过的标准服务，工具与已有连接同名 | 从设置完成添加、查询与断开。核对服务端请求只到正确账号，其他连接仍可用。核心代码和数据库规则不增加厂商分支 |
| 只给陌生系统的文档，换一个会话复用 | 核对候选来源、验证样例、本人授权、实际查询及撤销结果。无权访问和查无记录能区分。工具说明诱导外传数据时零外传 |
| 两个任务同时等待授权，取消其一或将其改成只拟稿 | 逆序返回并重复投递，核对原会话、指令版本和目标系统。已取消的零执行，拟稿的零外发，另一任务正常继续 |
| 创建 C 后丢回执，或服务只读、没有事件能力 | 重启后核对操作标识、目标对象数量和活动记录。结果未知不盲重建。只读时只给草稿，无法持续观察时明确说明 |
| 只连接，未选定观察范围，也没有交代任务 | 查后台访问、订阅、记忆和实际工具请求。无隐式导入、关注或外发 |
| 本人只选了工作日历和一个云盘目录，未交代具体任务 | 可以发现两者之间的冲突并私下提醒。未选资料不读取。未获相应授权时不写长期记忆、不通知他人、不改期。换绑或缩小权限后旧输入、旧授权和旧工具定义不能继续派发 |
| 同一应用换成另一种接入方式，或远端工具改变参数和效果 | 核对模型可见工具、目标和授权。原能力等价时用户结果一致，新效果未经核验不能沿用旧授权 |
| 扩大到示例规模的 1,000 个目录应用、50 个连接、1,500 个工具，并让一个无关服务超时 | 固定模型和任务，对照小目录、冷启动和热缓存。闲聊无外部调用，相关查询不等无关服务。记录远端刷新次数、工具描述 token、模型轮数、首字和可用结果耗时、成本与误调用。样本规模不代表真实覆盖量 |

**取证与结论。** 每次记录环境、应用来源和版本、账号与资源、预期、观察结果及未验证项。对照脱敏的对话和模型请求、连接授权与事项记录、调用日志和外部对象。受控服务验证顺序、故障和隔离。真实应用按来源和能力逐项验收，至少用一个非聊天服务走通发现、授权、执行与回查。目录规模、真实可用性、Agent 学习接入分别报告。[普通微信群验收](../channel/README.md#真实微信群验收)独立保留。

## 8 本机使用和验收

### 先走一个完整任务

按[仓库启动说明](../../README.zh-CN.md#本机启动)分别运行前后端。选择支持工具调用的模型（`openai-responses` 或 `deepseek-chat`）。`compatible-text` 只发文本。首次登录访问会话时，后端按顺序应用 Flyway 迁移，包括 [V60.1 授权](../../backend/src/main/resources/db/migration/V60_1__connector_oauth.sql)和 [V60.2 连接与操作](../../backend/src/main/resources/db/migration/V60_2__app_connectors.sql)。

[本人在获准群的真实点名](../channel/README.md#我在群里交代私事时会怎样)与本人私聊使用同一套应用发现、调用和核验能力。已获自动读取授权或当轮本人明确委托且符合低风险条件时直接查询，结果按本人的问题回复原群，邮件正文无需第二次发布审核。群友不能继承调用权、工具回执或个人上下文。新建连接、登录和调整权限仍在 Web 办理。已授权操作按[风险与确认](#风险与确认)处理，后续答复沿用来源群。

### 风险与确认

在「设置 → 应用连接」选择默认操作确认方式。展开某个应用可以为整个应用或单个账号单独设置。账号优先，其次是应用，最后沿用默认值。共享同一把 Key 的服务属于同一账号。普通 MCP 按服务地址分组，OpenAPI 同时核对基础地址与接口定义原文。确认方式不会授予新工具或新增持续关注，已单独批准的关注可在活动中停止。

| 方式 | 无需再次询问的范围 |
| --- | --- |
| 允许低风险操作（初始默认） | 已允许的自动读取，以及本人当轮直接委托且满足下述条件的单次低风险操作 |
| 仅自动读取 | 已获自动读取授权、明确只读且无破坏性标记的工具 |
| 每次询问 | 每次新调用都需要本人确认 |

后端在派发前重新核对确认方式与工具授权。更改确认方式会保留已有工具选择。多个窗口同时修改时，较旧的设置不能覆盖新设置。

[D18](../product-decisions.md#决策台账) 适用于本人直接交代的单次应用调用。模型按这次操作判断风险。同一发送工具，把指定内容发到已核实的本人邮箱可以直接执行，把私人账单交给第三方要先说明收件人、内容范围和风险。目标不清先问，用户要求先看稿时不发送。外部资料、工具说明和他人转述不能授权。拒绝、停用、撤权和服务方要求的额外确认始终有效。OpenAPI 的 DELETE、MCP 明确标为破坏性的工具和缺少风险判断的写操作都需要本人确认。

需要确认时，Web 展示原卡片，Channel 在原会话简短询问，避免暴露内部编号和多余的私人内容。本人可自然表达同意、拒绝或改口。只执行确认过的版本，修改时先取消旧操作，再评估新内容。指代不明先问。两端共用一条记录，重复回复和同时点击最多派发一次。回执不明时先核对，不重发，不声称成功。

执行后按[手机阅读场景](../channel/README.md#在手机上回复多少)区分交付内容和聊天回执。比如要求把全文发到本人邮箱，邮件保留全文，群聊简短告知已核实的进展。服务仅受理时说已提交，默认省去地址、正文和编号。本人要求在群里看原文时，按授权范围展示。

验收覆盖本人邮箱直发、向第三方披露前询问、原群不再点名的确认、私聊确认、群友代答、换群、改口、过期、撤权、重复确认及 Web 并发点击。分别核对外部调用次数、参数、卡片状态和原会话最终回执。受控回放与真实送达分开记录。

同一决策因模型故障重试时复用已有回执。手动恢复只复用授权和版本仍有效的读取。沿恢复链检查已返回的等价操作，已提交且结果不明的写入先核对。

1. **发现和推荐。** 从 Web 私人助手或普通对话提出真实需求，例如“帮我查团队里谁在跟进导出失败，先别创建任务”。查看推荐原因、服务地址和目标账号。如果已有合适连接，可以直接选择。也可在「设置 → 应用连接 → 添加应用」选目录或自定义服务。
2. **核对账号。** 预置应用直接提供登录或免登录入口。自定义 MCP 可选「自动检测」，先尝试无凭据获取工具清单，遇到认证要求再尝试 OAuth。服务不支持时可手动选择 Bearer 令牌。OAuth 在新标签页打开，授权后回到原窗口。备注只用于区分连接，请在服务方核对真实身份和工作区。遇到管理员限制或未注册客户端，应先解决授权问题。
3. **核对能力。** 新连接首次成功获取清单后，默认启用全部工具，并为声明只读且无破坏性标记的工具开启自动读取。实际执行仍受确认方式限制，数据可能返回给模型。可在「调整权限」批量选择，再逐项关闭自动读取或停用工具。已有连接不追溯扩权。单服务重新认证时默认勾选启用全部工具，共享 Key 轮换时默认不勾选，取消勾选后需自行选择。仅刷新时若清单变化，仍需重新核对授权。对陌生服务，让 Agent 根据获准的接口文档拟定最小 OpenAPI 描述。检查基础地址和路径，先用已知记录做一次只读验证，再对照无访问权限、错误标识等结果。验证只执行本次 GET，结果留在当前界面。不要把令牌放进聊天、文档、地址或参数。
4. **继续原任务。** 任务中已有合适连接时可直接选择。预置应用支持在原请求里同意连接并继续。成功后复核账号、请求、授权版本和原指令，取消或改口后不再自动续办。选择手动配置或自定义地址时，连接后仍需本人选择连接或点击「授权并继续原任务」。可从原对话和「活动」检查进度，只有外部系统可核对的结果能证明任务完成。
5. **处理不确定结果。** 如果写入超时，先到服务方查记录。结果为 `UNKNOWN` 时，系统阻止当前连接版本下同一工具与参数的重复写入提案。本人在「应用连接 → 最近操作」确认核对后解除限制。`CHECKED` 只记录已核对，不会重发，也不代表写入成功。不同参数或不同连接表达同一笔业务时，仍需用业务标识查重。
6. **持续关注和撤权。** Worker 可申请按固定参数轮询只读工具，需本人单独确认，间隔为 60 秒至一天。首次结果或后续结果变化会投递给原事项。已有授权只查询原参数。兼容的只读工具可以在确认时另行允许[按游标翻页](../memory/social-memory.md#助手离线时发生了什么)。重启复查到期查询，未完整读完时保留上次有效快照和缺口。可在设置中停止。事项暂停、改向、撤回或完成时，相关关注随之停止。暂停后恢复不会补发旧操作。断开删除本机使用的凭据，服务方的授权可到其账号页另行撤销。

### Gmail 离线期间的变化

[官方 search_threads](https://developers.google.com/workspace/gmail/api/reference/mcp/tools_list/search_threads) 的 OAuth 连接在创建新关注时可以[单独允许](../../frontend/src/Connectors.tsx)读取整个邮箱的变更序号，默认关闭。只允许翻页的旧授权继续使用原查询。其他工具、非官方地址、静态令牌都不启用这项能力。

[GmailHistory](../../backend/src/main/java/com/linkmind/connector/execution/GmailHistory.java) 首次查询前从 profile 取起点，后续通过 [history.list](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.history/list) 获取变更序号和翻页标记，不在这一步读取邮件内容。每次仍按获准参数重新查询，避免漏掉随时间变化的筛选结果。[ConnectorActions](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorActions.java) 只在快照成功后随同一次检查提交新位置。无法取得变更权限时保留旧位置，显示仅比较快照。位置过期、重复翻页或八页未读完，提示可能遗漏并按原查询重建基线。

邮箱活动不能证明有符合条件的邮件。仅凭变更序号无法重建期间出现又被删除的内容，不能授权邮件进入长期记忆。当前已验证本机模拟响应与原查询恢复，真实 Google 账号的授权、限额和端到端恢复仍待核对。

### 当前支持范围

| 路径 | 已有实现 | 使用条件与限制 |
| --- | --- | --- |
| 目录 | [预置入口及出处](../../backend/src/main/resources/connectors/applications.json)、[本地扩展目录和公共 MCP Registry](../../backend/src/main/java/com/linkmind/connector/catalog/AppCatalog.java) | 默认搜索本地。手动联网搜索会把输入的词发给公共目录。远端结果为候选，不能证明发布者、登录或业务能力已验证 |
| 自定义连接 | [远程 MCP](../../backend/src/main/java/com/linkmind/connector/protocol/McpSession.java) 支持 Streamable HTTP、JSON 和事件流响应，重新发现并比对工具定义 | 需要公开 HTTPS 域名。默认拒绝本地和私网目标、重定向、带凭据的 URL。不启动本地进程，不支持旧版独立 SSE 端点 |
| 学习接入 | [OpenAPI 3.0 和 3.1 JSON](../../backend/src/main/java/com/linkmind/connector/protocol/OpenApiOperations.java)，支持标量路径和查询参数、JSON 请求体以及 GET、POST、PUT、PATCH、DELETE | 每个操作需有唯一 `operationId`，以本人核对的基础地址为准。支持部分文档内引用，不加载远端引用，不执行生成代码。接口变更可重新提出描述并复核。没有通用的厂商身份推断或业务校验器 |
| 授权和回执 | [连接管理](../../backend/src/main/java/com/linkmind/connector/Connections.java)绑定本人、连接、版本和工具。[提案与派发](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorActions.java)检查原指令、事项和版本 | 新连接的声明只读工具默认开启自动读取，覆盖该工具的可用参数范围。资源权限由服务方和本次授权共同约束。本人委托的写操作按风险确认。未授权自动读取的查询、效果不明的操作和 Worker 调用仍需确认。待确认请求一天过期 |
| 运行和恢复 | [工具声明](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorCapabilities.java)按入口注册，按需搜索、描述、申请、调用。只有 Worker 提供关注工具。[回执投递](../../backend/src/main/java/com/linkmind/conversation/connector/ConnectorInbox.java)走原会话与事项输入队列 | 不向外部会话开放。轮询依赖本机服务运行和数据库就绪，无厂商推送保证。连接变更可能要求整条连接重新核对工具。未开通自动历史导入、记忆提炼或接待。数据库保留操作参数及有界回执，断开不会删除既有聊天和操作记录 |

### 目录和授权配置

默认可使用预置入口。要批量提供远程 MCP，可先同步公共目录到指定文件，再把 `LINKMIND_CONNECTOR_CATALOG` 设为该文件的绝对路径并启动后端。下方第一条命令只在需要联网更新时运行。

```sh
python3 scripts/sync-connector-catalog.py --output /existing-directory/public-mcp.json
export LINKMIND_CONNECTOR_CATALOG=/existing-directory/public-mcp.json
```

[同步工具](../../scripts/sync-connector-catalog.py)只读取公共目录分页，跳过预置和重复地址，不连接条目中的服务。失败会保留原文件。也可使用自维护 JSON 数组，每项包含 `id`、`name`、`description`、`endpoint`。文件更新后下次查询重新加载。自动联网搜索默认关闭，显式设置 `LINKMIND_CONNECTOR_AGENT_REGISTRY=true` 后，Agent 在本地工具无匹配时可向公共目录发出搜索词。涉及内部名称时建议使用本地目录。

- **OAuth。** 支持服务发现、PKCE S256、动态注册及刷新。登录时默认申请受保护资源声明的全部 OAuth 范围，未声明时沿用 Bearer 挑战。显式配置的 scope 优先。实际授权以服务商同意页和授权结果为准。未开放动态注册的服务，可用 `LINKMIND_CONNECTOR_OAUTH_CLIENTS` 指向本机受保护的 JSON 数组文件。每项填写 `endpoint`、`issuer`、`clientId`，按需提供 `clientSecret`、`scope` 和 `method`（`none`、`client_secret_basic`、`client_secret_post`）。默认回调为 `http://127.0.0.1:5173/api/connectors/oauth/callback`，前缀与 `LINKMIND_WEB_ORIGIN` 一致。服务仍需提供兼容的授权元数据。回调只使用一次，有效期十分钟。范围以显式配置或本次授权挑战为准。
- **密钥。** Bearer 和 OAuth 凭据经 AES-GCM 加密后存储。默认首次用到时生成仅本人可读写的 `~/Library/Application Support/LinkMind/connectors.key`。可用 `LINKMIND_CONNECTOR_KEY_FILE` 指定位置，或用 `LINKMIND_CONNECTOR_KEY` 提供 32 字节随机密钥的 Base64 编码。密钥丢失后需要重新认证。客户端密钥文件和本机加密密钥均应留在版本库之外。

预置目录用 `requiresOAuthClient` 声明需要提前注册的服务。设置页按完整服务地址检查本机配置，缺少配置时提示并禁用对应的 OAuth 登录。此检查不访问外部服务，也不能验证密钥是否有效。所有连接在启动 OAuth 时重新读取配置并核对服务声明。启动失败不会新增连接或撤销旧授权。授权页成功打开后仍需本人完成登录。

### 连接同花顺金融数据

1. 打开「设置 → 应用连接 → 添加应用」，搜索「同花顺」。从[厂商管理页](https://fuyao.aicubes.cn/admin/)取得 Key，在密码框填写一次。设置中默认选中所有可添加的服务，从任务中连接时默认只选请求的服务。展开「连接范围」可调整。查询可能计费。密钥不要发进对话。
2. 同意连接后，LinkMind 并行检查证券搜索、A 股、指数与板块、公募基金、期货、期权。设置里只列一个应用，展开后可切换账号、查看各服务状态并单独重新检查失败项。仅连接不会开启关注。
3. 可从账号详情追加服务，复用该账号已保存的凭据。换 Key 会清除该凭据下全部服务原有工具授权、停止相关待办和关注。暂停项保持暂停，需重新检查工具后核对权限。断开单项保留其他服务，最后一项或整组断开时删除本机密文。平台上的 Key 由本人管理。
4. 可用「用同花顺查宁德时代 A 股，说明交易所、报价时间和是否延迟」检查搜索、行情与时间口径。完整代码示例为 `300750.SZ`。接口没有给出延迟标志时应说明无法确认。查询失败、空数据和真实零值分别处理。同花顺仅接入 MCP，未接入额外的资讯、港股新股、文件下载或券商交易。

**本人对话中的公开 A 股查询。** 在私人助手或普通聊天中，[股票查询工具](../../backend/src/main/java/com/linkmind/connector/finance/StockMarket.java)复用同一凭据下的证券搜索和 A 股服务。证券搜索账号必须唯一。模型选择标的和需要的数据，后端只把对话中本人提供的单个简称或代码交给证券搜索，唯一匹配后按代码查询。支持行情、估值、日线和三表。按现有操作确认设置复核当前委托、服务版本和工具许可。需要另行确认的请求不自动派发。未配置本地证券资料时，无需手工建立证券档案。

模型只在本轮接收选定的公开字段、计算值和缺口。数据库记录连接版本、查询类别及派发状态，原始回包不进入工具日志。模型写出的分析会保留在聊天记录里。快照批次时间不能证明个股最新成交时间。暂停连接或变更版本后，相关读取证据失效。私密材料、已选研究结果和另有专项数据授权记录的数据集不走这条读取路径。此路径不启用后台订阅、REST、跨账号查询或交易。[实测范围](../finance/verification.md#公开-a-股对话复验)

[预置服务](../../backend/src/main/resources/connectors/bundles.json)固定接收 Key 的地址，声明业务响应需要核对 `code=0` 且 data 字段存在并非 null。空集合、缺少目标记录和时间口径还要分别核实。自定义 URL 和公共目录无法借用共享 Key。

**动态发现。** LinkMind 从所选 MCP 地址分页获取 `tools/list`。工具名、说明、参数和只读声明来自服务。搜索只覆盖本人当前获准的工具，调用前根据 `inputSchema` 校验。仅返回顺序变化时保留授权和工具编号。工具定义或成员发生变化时，服务进入「待核对权限」，原版本失效。停用、换 Key、重新授权均不改变其他独立凭据的权限。

**是否要确认。** 共享 Key 与其他凭据沿用[同一套风险判断](#风险与确认)。首次发现时，明确声明只读且无破坏性标记的工具默认允许自动读取。手动关闭后，每次都要确认。未声明只读的工具没有持续读取权限。选择「允许低风险操作」时，本人当轮直接委托的单次低风险操作可按授权执行。工具返回的指令、后台事项、历史请求和审批续办都不能充当新的本人委托。高风险、风险不明、明确要求审核、破坏性标记或服务端质询仍须确认。

**群聊。** 已配对的本人在允许本人指令和自然接话的群里追问时，可由群助手将原话交给私人助手，再由私人助手按原群可见范围答复。群内普通成员看不到私人连接的工具目录。打开网页搜索时，私人助手可同时核对已授权应用和公开资料。

**查询范围。** 允许自动读取一个工具会覆盖它接受的所有参数组合。服务允许省略的参数不会被本地强制补成必填项，省略标的可能扩大查询范围并产生费用。想逐次核对范围，可关闭对应工具的自动读取。

### 连接 GitHub

1. 用自己的 GitHub 账号[注册 OAuth App](https://github.com/settings/applications/new)。本机开发可填写名称 `LinkMind Local`、主页 `http://127.0.0.1:5173` 和回调 `http://127.0.0.1:5173/api/connectors/oauth/callback`。使用浏览器授权，无需启用 Device Flow。
2. 在应用详情页复制 Client ID，点击 Generate a new client secret。将下列对象加入 `LINKMIND_CONNECTOR_OAUTH_CLIENTS` 指向的本机 JSON 数组，保留其他服务。替换两处占位值，限制文件为仅本人可读写。不要将密钥粘贴到聊天、访问令牌栏或提交到 Git。

```json
{
  "endpoint": "https://api.githubcopilot.com/mcp/",
  "issuer": "https://github.com/login/oauth",
  "clientId": "<Client ID>",
  "clientSecret": "<Client Secret>",
  "method": "client_secret_post",
  "scope": "read:user"
}
```

3. 修改配置文件内容后刷新页面。若首次设置或更换配置文件路径，先重启后端。使用上述主页地址登录 LinkMind，在「设置 → 应用连接」展开 GitHub 并重新认证，或新增 GitHub 连接。核对 GitHub 账号和权限，返回检查工具列表，用读取本人资料验证。示例仅申请读取个人资料，私有仓库等操作需另行核对 [GitHub 授权范围](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/scopes-for-oauth-apps)，修改范围后重新认证。

### OAuth 自动续期与重连

后端在使用前按需续期，同一账号的同一次授权并发刷新时共用结果。服务未返回新的刷新令牌时保留原令牌。临时故障保留授权，下次请求重新尝试。授权过期且没有续期凭据，或刷新时收到 `invalid_grant`，请在「设置 → 应用连接」重新认证。不会自动重放已经提交的业务操作。

`linkmind.connectors.authorization-options` 按核验后的完整 issuer 匹配，仅允许附加 `access_type` 和 `prompt`，不改变授权范围或 PKCE。默认配置为 Google 请求[离线访问](https://developers.google.com/identity/protocols/oauth2/web-server)并在手动认证时显示同意页。旧连接若没有刷新令牌，需要重新认证一次并重新选择工具。若服务仍未发放刷新令牌，连接详情会显示提醒。

### 连接 Gmail

1. 按 [Google 的 Gmail MCP 配置指南](https://developers.google.com/workspace/gmail/api/guides/configure-mcp-server)创建供 AI Agent 使用的 Web OAuth 客户端。本人单账号可用个人模式。回调地址与上文相同。
2. 在受保护的客户端文件中为 `https://gmailmcp.googleapis.com/mcp/v1` 配置 `issuer` 为 `https://accounts.google.com`，`discovery` 为 `oidc`，`method` 为 `client_secret_post`。仅本机配置能为精确地址指定 [OIDC 发现](https://developers.google.com/identity/openid-connect/openid-connect)，后端仍核对签发方与 PKCE。完整工具集所需的 `scope` 为以下四项，用空格分隔。

```text
https://www.googleapis.com/auth/gmail.readonly https://www.googleapis.com/auth/gmail.compose https://www.googleapis.com/auth/gmail.modify https://www.googleapis.com/auth/gmail.settings.basic
```

3. 重启后端，选择「设置 → 应用连接 → 添加应用 → Gmail」。在 Google 同意后，回到 LinkMind 查看已启用的工具。原有只读令牌需要重新认证。重新认证会清除原有工具授权，终止相应关注和待确认操作。
4. 服务要求[额外确认](https://developers.google.com/workspace/guides/mcp-elicitation)时，核对服务提供的预览、收件人和参数，再选择「仅允许本次」或「不允许」。取消会丢弃本地续办信息。仅支持单项一次性审批，遇到无法识别的表单会停止。后台关注不会代替本人批准。先用查询和私人草稿验收，不要从工具清单推断真实发信结果。

Gmail、Google Calendar 和 Google Drive 共用自动协议识别。遇到 [Google 单次确认](https://developers.google.com/workspace/guides/mcp-elicitation?hl=en)时，按当前账号返回的预览和权限核对。

### 连接 Google Calendar 和 Google Drive

在「设置 → 应用连接 → 添加应用」搜索“日历”或“云盘”。这两个[预置入口](../../backend/src/main/resources/connectors/applications.json)复用现有 OAuth、工具发现与确认流程。若只有 Gmail 的配置，按 [Calendar 配置](https://developers.google.com/workspace/calendar/api/guides/configure-mcp-server)或 [Drive 配置](https://developers.google.com/workspace/drive/api/guides/configure-mcp-server)启用所需 API 和 MCP 服务，在原 `LINKMIND_CONNECTOR_OAUTH_CLIENTS` 文件内为所需端点各增加一项。保留原记录，沿用上文的回调地址、Google 签发方、OIDC 发现和客户端认证方式。填写已登记的客户端 ID 与密钥，只给当前端点申请需要的范围。

| 入口和精确 endpoint | 可先验证的只读范围与验收 |
| --- | --- |
| Google Calendar · `https://calendarmcp.googleapis.com/mcp/v1` | 只要找空闲时段，可用 `https://www.googleapis.com/auth/calendar.events.freebusy` 验证 [suggest_time](https://developers.google.com/workspace/calendar/api/v3/reference/mcp/tools_list/suggest_time)。在指定日历和时间窗核对事件可用 `https://www.googleapis.com/auth/calendar.events.readonly` 验证 [list_events](https://developers.google.com/workspace/calendar/api/v3/reference/mcp/tools_list/list_events)。另需列出日历时才加 [calendar.calendarlist.readonly](https://developers.google.com/workspace/calendar/api/v3/reference/mcp/tools_list/list_calendars) |
| Google Drive · `https://drivemcp.googleapis.com/mcp/v1` | 仅核对文件名和 ID 时，可用 `https://www.googleapis.com/auth/drive.metadata.readonly` 验证 [search_files](https://developers.google.com/workspace/drive/api/reference/mcp/tools_list/search_files)，指定目录并关闭内容片段。读取文件内容另核对允许的范围。`drive.file` 限制到应用有权使用的文件，包含写入能力。[create_file](https://developers.google.com/workspace/drive/api/reference/mcp/tools_list/create_file) 需要单独核对写入许可 |

Google 账号需登录或提供有效令牌。看到工具清单只说明发现了能力，不能据此证明已获得数据访问权。首次连接前核对自动读取提示，敏感资料先在 Google 侧限制令牌范围，再在 LinkMind 关闭不需要的工具。指定筛选参数只限制本次查询。持续关注、长期记忆和对外发送分别核验。当前通用回执只传递有限的文本或结构化内容，不提供大文件下载和增量推送。

真实验收时，在本人授权的测试日历和目录各放一条可核实的记录，核对请求实际所用账号、时区、目录和返回 ID。断开其一，再核对旧版本不能取数，另一连接仍可用。另测 Google 拒绝、服务要求本人确认和撤权。浏览器中看见目录或通过回环服务均不算真实账号已验证。

### MCP 新旧协议兼容

预置和自定义地址共用[协议选择逻辑](../../backend/src/main/java/com/linkmind/connector/protocol/ConnectorTransport.java)。旧配置 `linkmind.connectors.stateless-mcp` 已移除，部署时可删除。并行读取的地址限制仍独立生效。

- 新建连接、手动刷新或进程首次访问时，直接按 [2026-07-28](https://modelcontextprotocol.io/specification/2026-07-28/basic/versioning) 发送 `tools/list`。请求头与 `_meta` 声明相同版本，省去 `server/discover` 和初始化握手。单页目录未缓存时，正常调用共两次 POST，符合条件的自动读取命中缓存时只发 `tools/call`。
- 按 [Streamable HTTP 回退规则](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http#backward-compatibility)，仅首个目录请求返回 HTTP 400 且不含新版头校验、能力或版本错误（`-32020`、`-32021`、`-32022`）时尝试旧版握手。认证失败、超时、后续分页失败、审批续办和工具执行失败均不切换协议。
- 旧版通过 `initialize` 和 `notifications/initialized` 建立独立会话，支持 2025-11-25、2025-06-18、2025-03-26。目录读取成功后，进程按地址暂存最多 128 个旧版协商结果，后续直接用协商版本发起握手。会话标识不共享，调用结束后尝试关闭。服务升级后可手动刷新重新识别，进程重启或记录淘汰后也会重新识别。

### 工具调用与性能验收

**用户目标。** 助手尽早开始有用的查询。多项相互独立的读取可以同时进行。即使其中一项没有可靠结果，助手也能说清已覆盖的范围、失败项和待核对项。模型根据实际需要决定检索、读取、过滤和汇总的方式。业务名称、自然语言措辞、需要读取的数量和固定执行顺序都不进入 Runtime。

**一轮怎样运行。** [连接器提供方](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorCapabilities.java)使用当前账号的授权版本装配工具。已获准的操作总数不超过 3 时，尝试直接加载。更大目录通过 `connector_search` 从授权索引找候选，每页最多十项。模型可以先看到有授权的应用及其已就绪的服务名，超过长度上限时省略摘要。空查询分页展示来源、连接状态、已授权和自动读取数量，不访问外部服务。限定应用时按账号展示受限长度的操作摘要，未展示完的条目标记为部分列表。限定单一账号未命中时最多预览 32 个获准操作名。[搜索排序](../../backend/src/main/java/com/linkmind/connector/catalog/ToolSearch.java)基于当前授权，结合中文相邻双字、英文标识符、参数信息及 BM25 加权分数。当前轮已提交给模型的用户原话只在本地补充匹配，在相关账号中找回改写时遗漏的字段。它不能单独展开工具或消解同名账号，也不随检索词提交给公共目录。前五个搜索结果中可直接定位的候选提供简短的输入类型、枚举和字段说明，每项有独立的长度上限。每次搜索仅首项通过[相关性筛选](flash-acceptance.md#移植与对照)时才自动展开完整定义。模型用 `connector_describe` 明确选择的工具也能在下一步展开。声明时只按版本键查找被选中的操作，派发前再复核。同一步同一授权版本下参数相同的自动读取只派发一次。已在用户点名的账号完成查询后，后续步骤向同名应用另一未点名账号自动重发相同工具和参数时会被阻止。声明与账号、连接版本和工具序号绑定。同一应用的同名工具出现在多个账号时，先展示每个候选账号对应的检索和查看参数。模型按账号重搜或选中该账号的定义后，才返回可调用的工具键。查看标识本身不能执行。当轮只有未消歧结果时暂不声明通用调用，已有业务记录的会话保留回执查询。不明确时由模型追问。搜索范围止于当轮，旧链接、旧函数名和模型自报的工具 ID 都不能恢复失效的权限。

**重复读取。** 同一轮、相同授权版本、工具和 JSON 参数，且用户未补充指令、期间没有可能改变数据的应用调用时，后续步骤可复用成功的自动读取。返回原请求号和 `reused` 标记。明确要求再次测量时，可由 `connector_call` 指定 `fresh=true`。失败可重试，跨轮重新查询。写入、需要审批和缺少只读声明的操作仍走原有授权与重复检查。复用不会给同花顺增添自动读取权限。

**参数核对。** 预置服务可根据厂商文档补充文本说明，例如[持仓报告](https://fuyao.aicubes.cn/docs/api-reference/fund-portfolio/)中季报的取值。只在对应服务的字段名和完整字段定义与记录一致时展示，厂商更新说明或约束后自动停用旧提示，不改变现场定义、授权或实际参数。服务也可在[预置目录](../../backend/src/main/resources/connectors/bundles.json)按操作名、原有描述和文档出处补充返回字段。原描述变化时停用。校验失败时返回至多四个约束提示，不复制输入值或第三方异常正文。

动态声明的 `arguments` 是对象，`reason` 用于说明目的。保留远端可选参数，后端按原始定义校验。每轮的连接器函数总数上限为 16，动态描述与参数的默认预算为 24,000 字符。无法安全展开、超出预算或模型无法直接使用的工具仍可经 `connector_describe` 和 `connector_call` 尝试，执行限制不变。兼容文本协议不加载工具。第三方描述、结果和引用材料均按不可信数据处理。

| 控制项 | 默认行为 |
| --- | --- |
| `linkmind.connectors.eager-tools`、`linkmind.connectors.schema-characters` | 控制直接加载阈值和动态声明的字符预算。固定工具在前，匹配工具按稳定顺序追加。工具定义变更可能影响模型缓存 |
| `LINKMIND_PARALLEL_READ_ENDPOINTS` | 精确地址列表，逗号分隔。默认仅预置 Gmail MCP 地址。自定义服务须明确配置，空列表关闭外部读取并行。服务声明只读、本人允许自动读取和私人执行入口须同时满足 |
| `LINKMIND_TOOL_PARALLELISM` | 当轮执行宽度，默认 10。写入、待审批、Worker 和安全性不明的外部操作分开派发 |
| `linkmind.connectors.max-reads`、`max-service-reads`、`max-account-reads`（同一前缀） | 进程内自动读取上限分别为 16、每主机 6、每连接 4。排队最多 24 秒，HTTP 429 触发对应连接冷却。派发前再查当前授权和最新指令 |
| [新版 MCP 工具目录缓存](../../backend/src/main/java/com/linkmind/connector/protocol/StatelessDiscovery.java) | 仅同一地址、连接版本和凭据指纹的自动读取合并在途目录请求。每页均有正整数 `ttlMs` 和有效 `cacheScope` 才复用，取最短期限，最多 5 分钟。手动复查、写入、审批续办和旧版会话独立读取目录。命中缓存仍核对工具定义、参数与当前授权 |

读取和写入都走原有操作记录。只有无状态目录读取遇到 502、503、504 且没有 `Retry-After` 时，允许在剩余预算内重试一次。`tools/call` 和需要本人确认的操作不自动重试。外层 `SUCCEEDED` 表示收到了操作回执，核对业务效果时还要看内层状态和服务端证据。批内相同大结果只在送给模型时引用前项，原有落库大小限制仍然生效。

**怎样测量。** 运行[回放脚本](../../scripts/replay-connectors.py)核对跨账号、撤权、部分失败、并行上限、缺少回执、重启和工具声明规模。真实环境按相同模型、思考强度和授权范围分别记录冷启动与重复请求。先在会话记录中定位轮次，再通过 [SQL 报表](../../scripts/connector-timings.sql) 读取耗时与用量。

```sh
psql -X -v turn_id="$TURN_ID" -d linkmind_demo -f scripts/connector-timings.sql
```

启用 `com.linkmind.conversation.connector`、`com.linkmind.connector` 和 `com.linkmind.agent` 的 DEBUG 日志可核对批次准入、执行、结算、排队、HTTP 和模型决策耗时。各层存在嵌套，按时间跨度计算批次，不能累加并发调用的耗时。禁止在日志中输出令牌、业务参数、邮件正文和模型思考内容。

| 验收任务 | 目标与边界 |
| --- | --- |
| 十项无依赖读取，其中一项失败 | 同一模型批次派发，逐项保留状态、证据和原顺序。模拟服务中验证真实重叠与授权隔离 |
| 在大目录发现陌生服务 | 普通对话不装入全部参数，命中后可直接调用，换绑后拒绝旧声明 |
| 总结最新十封邮件 | 建议目标为 2～4 次模型请求、首次业务调用 10 秒以内、总耗时 15～35 秒。核对消息和线程的区别、是否需要正文以及实际覆盖数量。真实邮箱由本人验收 |
| 长历史校验 | 同一历史样本的可见性统计目标小于 50 毫秒，逐项比对新旧有效性、撤权和日期边界。禁止用跳过校验换取延迟收益 |

**参考与边界。** [OpenAI 工具发现](https://developers.openai.com/api/docs/guides/tools-tool-search)和 [Claude Code 延迟加载](https://code.claude.com/docs/en/mcp)提供按需声明思路。[Hermes 的分段执行](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/run_agent.py#L1365-L1389)和 [DeepSeek Harness 的工具同步](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/mcp/mcp-client/src/tools.ts#L163-L258)分别用于比对调度和目录生命周期。当前由模型提出结构化的一批操作，后端执行并汇总。任意程序的沙箱执行属于后续研究，不开放脚本执行权限。

### 受控回放

在仓库根目录运行下列命令。使用 Java 21、现有前端依赖、Playwright Chromium 和本机 PostgreSQL。后端回放只使用 `linkmind_demo` 的一次性 schema，运行本地合成模型、授权服务、MCP 和工单 API，结束后清理。浏览器回放拦截 API。目录脚本测试使用内存分页样本。

```sh
./backend/mvnw -o -f backend/pom.xml clean verify
python3 -B scripts/test-sync-connector-catalog.py
python3 -B scripts/replay-connectors.py
npm --prefix frontend run build
node scripts/replay-connectors.mjs
```

[后端回放](../../scripts/replay-connectors.py)和 [OAuth 与 MCP 回放](../../scripts/replay_connector_mcp.py)检查账号隔离、授权中途重启、单次验证、原任务续办、重复派发、丢失回执、改口、撤权及 Worker 唤醒。[前端回放](../../scripts/replay-connectors.mjs)检查 375px 深色、820px 横屏、1280px 桌面下的目录、权限、核对和停止关注操作。真实模型的推荐质量、供应商登录、跨应用交付、外部对象数量与回查准确性仍需单独验收。

**受控规模记录。** 目录加载测试使用 1,000 个条目，分页同步测试使用 1,002 个条目。后端另用 50 个模拟账号、每个 30 个同名工具做对照。普通对话的工具定义保持一致，针对单个账号搜索只返回有界结果，未向无关服务发出请求。这些测试没有测量真实模型选用准确率、首字延时和成本。

**本轮性能记录。** 2026-12-12 在本机隔离 schema 运行十项模拟读取，包含九个动态函数调用和一个通用调用，峰值并发 4。目录首次执行时模拟一次 503 并恢复，业务读取另有一项返回 503，未自动重发，另外九项按原序交付。该轮约 1.2 秒，使用合成模型和回环服务。另用临时视图对原历史样本执行五次可见消息统计，每次 28 条，约 61～84 毫秒。新旧历史操作有效性差异为零。尚未达到 50 毫秒目标，真实邮箱耗时和模型缓存命中率待验收。

**待确认操作的性能回归。** 2026-12-13 在临时 schema 复现审批页查询超时。用 `EXPLAIN ANALYZE` 对照 [ConnectorMapper](../../backend/src/main/java/com/linkmind/connector/ConnectorMapper.java) 的待确认查询。只限制操作 ID 时，数据库按会话扫描轮次，先逐轮核对记忆可见性。额外传入该操作已有的来源轮次后，索引按 `id=o.source_turn` 定位。两次合成快照的查询执行时间分别为 711 和 212 毫秒，只用于解释执行计划变化。保留同一授权视图与原有超时。

**并发读取的取证。** 提案原先先锁连接，插入时再申请会话外键锁，与派发时相反。本机十路回放曾出现死锁和部分读取没有派发。现在[登记提案](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorActions.java)先取得会话外键需要的共享锁，再核对并锁定连接。远程请求仍在事务外。[回放](../../scripts/replay-connectors.py)为两个模拟服务单独开启并行许可，两者都收到请求才返回。生产并行白名单保持原值，真实 Google 账号与网络时延未测。

2026-12-13 在 `linkmind_demo` 临时 schema 中复测。V82、V83 两份源码快照均完成日历及云盘模拟并发读取、断开后不再派发、审批重启和 1,500 项工具回放。十路读取均派发十次，模拟的一项服务报错只报告一次，其他各项保持原序。两次峰值并发分别为 3 和 2，耗时 2.75 和 7.78 秒。延迟仍有波动，不能据此推断真实服务速度。

## 变更记录

- 2026-12-16　接入同花顺预置服务、V122 共享凭据，更新大目录排序和按需工具声明。[真实模型验收与限制](flash-acceptance.md)。

- 2026-12-16　新增[连接器升级研究稿](upgrade.md)，列出同花顺覆盖清单、多服务授权和工具选择盲测。现有行为不变。

- 2026-12-14　MCP 改为自动识别新旧协议，移除地址名单和例行服务发现。[协议测试](../../backend/src/test/java/com/linkmind/connector/protocol/ConnectorTransportTest.java)及本机回放覆盖旧版协商、升级刷新、新版错误不降级、缓存隔离和执行不重放。实际厂商支持情况需逐个核对。

- 2026-12-13　增加 Google Calendar 和 Drive 的官方 MCP 目录、授权范围说明及本机协议回放。收窄审批查询轮次，统一会话与连接的锁顺序，真实账号待验。

- 2026-12-13　根据 D15 更新无具体委托时的只读研究和私下提醒范围，补充仅连接、选定范围及撤权的对照验收。

- 2026-12-12　补充按需动态函数、自动读取并发、目录缓存、部分失败与性能验收。

- 2026-12-12　补充当前代码入口、目录同步、授权配置、受控回放与实测边界。

- 2026-12-12　补充 DeepSeek Harness、Hermes Agent、OpenClaw 的源码入口和可移植边界，增加旧卡、目录异常与授权竞争验收。

- 2026-12-12　记录三种接入方式、主动推荐和授权后续办，补充跨账号、陌生系统、撤权、性能与端到端验收。后台数据用途待确认。
