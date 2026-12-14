# Dots 类私人助手的能力清单、技术选型与验收

> “最近想春节去日本，预算一万以内。帮我留意合适的航班，有值得订的再叫我。别替我下单。”

第二天，助手发现一张便宜的机票，但落地时间和你答应参加的会议冲突。它把票价来源、冲突时段和另外两个选择放在同一条私人消息里。你说“会议改到下周了，预算含住宿”，它重新核对日历、更新预算表，继续等。没有新进展时，你不会每天收到一条“还在看”。

[文档首页](../README.md) · [产品决策](../product-decisions.md#决策台账) · [后端边界](../backend-architecture.md#后端边界) · [跨模块验收](../acceptance.md)

**2026-12-13 · 功能差距、实现与验收。** 名单和候选来自本次圈选。本人已确认[只读研究与私下提醒 D15、暂停整个助手 D16、重置或删除时清空共享长期记忆 D17](../product-decisions.md#决策台账)。下表记录当前交付范围。后文超出这一范围的方案和通过条件仍待实施或验收。现状取自 LinkMind 本机工作树，包含未提交改动。本文不授予具体账号访问或真实交易权限。证据见[本次核查](#本次核查)。

| 阅读入口 | 要解决的问题 |
| --- | --- |
| [范围](#名单和候选) · [现状](#能复用什么) | 选了什么，哪些已有实现，哪些需要补 |
| [认识用户](#怎样认识用户并接受纠正) · [主动发现](#没有新消息时怎样发现问题) | 连接应用后能学什么，何时主动找我 |
| [持续跟进](#怎样按时跟进并接受改口) · [应用变化](#怎样接入日历云盘和变化通知) | 每周安排、事件、改期、重启和撤权怎样共存 |
| [执行与核实](#怎样独立办事并核实结果) · [文件和图片](#怎样读材料并交付能用的文件) | 谁能操作，网站如何接手，怎样证明事情做成、文件可用 |
| [控制与费用](#怎样管理自主权限暂停和费用) · [整体验收](#怎样验收一次完整委托) | 用户能否接手、暂停和删除，怎样用真实依赖验收 |
| [复现与资料](#本次核查) · [决定与待确认项](#决定与待确认项) | 已验证的技术事实和仍会改变方案的选择 |

## 名单和候选

**名单有 4 项，候选有 25 项。** M 和 C 编号只在本文内用于追溯，与产品决策台账分开编号，不代表实施顺序。同一候选可以有多个供应商。日历和云盘的重复圈选只计一次。周期运行与管理这些任务是两项不同能力。

| 编号 | 用户要得到的能力 | 当前基础与差距 | 设计与验收 |
| --- | --- | --- | --- |
| M01 | 从连接的应用主动认识用户 | 已有会话记忆和部分渠道观察。通用应用尚缺按用途学习及撤源 | [学习](#怎样认识用户并接受纠正) |
| M02 | 根据反馈持续调整办事方式 | 部分完成。可纠正指定回复，获准的偏好能在新对话复用。任务、文件与提醒还没有独立的反馈入口 | [纠正](#怎样认识用户并接受纠正) |
| M03 | 修改助手名字、头像和个性 | 已实现 Web 私人助手资料。不同账号独立保存，普通聊天、对外身份保持原样 | [个人设置](#怎样认识用户并接受纠正) |
| M04 | 初次见面，主动给出有用的建议 | 可跳过引导或起草建议请求。本人发送后才生成个性化建议，尚无主动展示的个性化清单 | [首次使用](#怎样认识用户并接受纠正) |

| 编号 | 用户圈选的候选 | 现状与要补的能力 |
| --- | --- | --- |
| C01 | [每日、每周等周期任务](#怎样按时跟进并接受改口) | 已实现按当地时间每日或每周检查、到期记录和漏跑处理。节假日、任意间隔、起止日期待做 |
| C02–C05 | [无新消息时主动研究、发现遗漏、发现冲突与风险、追踪承诺](#没有新消息时怎样发现问题) | 有获准事件与事项，缺少跨来源只读研究和到期复核 |
| C06–C08 | [主动寻找机会、判断是否打扰、根据反馈减少打扰](#没有新消息时怎样发现问题) | 有进展、请示和活动页，缺证据去重、通知选择和反馈验证 |
| C09–C10 | [Google、Outlook、Apple 日历及 Google Drive 等云盘](#怎样接入日历云盘和变化通知) | Google Calendar、Drive 已加入 MCP 目录。真实账号读写回查、Outlook、Apple 和其他云盘仍待验收或接入 |
| C11 | [接收应用推送的变化](#怎样接入日历云盘和变化通知) | 通用连接器目前以轮询为主，厂商订阅与补漏待接入 |
| C12 | [自动核对外部操作的业务结果](#怎样独立办事并核实结果) | 有操作回执与回查路径，缺针对具体效果的核对 |
| C13–C15 | [聊天上传图片和文件、理解截图照片、阅读 PDF 与 Office](#怎样读材料并交付能用的文件) | 微信备发附件与语音各有专用路径，缺通用消息附件和多模态输入 |
| C16–C18 | [数据分析和图表、制作 Word／Excel／PPT、生成图片](#怎样读材料并交付能用的文件) | 缺可下载、可复核的成果交付。生成范围只含静态图片 |
| C19 | [长期行为指令](#怎样管理自主权限暂停和费用) | 已实现 Web 主助手指令。只影响回答与行动建议，不能扩大操作权限 |
| C20–C21 | [自主操作范围、高影响操作自动审核](#怎样管理自主权限暂停和费用) | 已有应用和渠道权限，缺统一配置与语义审核 |
| C22 | [暂停整个助手](#怎样管理自主权限暂停和费用) | D16 已定。单事项可暂停，尚缺助手级控制 |
| C23 | [集中管理周期任务](#怎样按时跟进并接受改口) | 已实现查看、编辑、仅改下次、跳过、立即检查、暂停、恢复与撤回整项委托 |
| C24 | [重置或删除助手](#怎样管理自主权限暂停和费用) | [D17 确认、清空和旧任务隔离已回放](../memory/acceptance.md#怎么重跑)。自动清理订阅、外部文件及凭据仍属提案 |
| C25 | [总用量与成本](#怎样管理自主权限暂停和费用) | 可按日期、入口、事项和模型核对请求及估价。已含可见会话的摘要与重试，独立记忆整理、语音、搜索等费用未计入 |

另保留[旅行十个环节](#怎样验收一次完整委托)和三条整体验收标准。**持续跟进、随时纠正**看同一事项能否接受改口。**主动发现、替我操心**看新变化能否引发有用且不过度的提醒。**独立操作、交付成果**看真实外部对象和可打开的文件。网站填表与获准预订属于这个场景。通用电脑控制、独立钱包、视频生成及云端常驻不随之立项。

## 能复用什么

**公开产品行为。** Dots 可以在对话之间工作，按时间或事件继续，执行周期任务，研究已授权信息并提出建议。主动研究本身只读，后续操作按各自权限办理。用户可以查看任务、改要求、设置行为和控制审批。文档还展示了文件输入、使用电脑以及人工接管。[任务与记忆](https://learn.chatgpt.com/docs/dots/tasks-and-memory) · [控制](https://learn.chatgpt.com/docs/dots/controls) · [使用指南](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [公开场景](https://openai.com/index/bringing-dots-to-more-people-in-chatgpt/)。这些材料不能证明 Dots 内部怎样调度、存储、选模型或计算重要性。

**建议沿用现有主线。** 用户交代一次，主助手接单。定时器和获准来源只提供新的事实。原事项收到输入后，由同一套执行循环重新判断要等、要查、要提醒还是要执行。每次操作保留效果证据，修改要求后只重做失效部分。

| 当前代码路径 | 可复用的事实 | 本次扩展落点 |
| --- | --- | --- |
| [Web](../../frontend/src/main.tsx) → [SessionService](../../backend/src/main/java/com/linkmind/conversation/session/SessionService.java) → [WorkService](../../backend/src/main/java/com/linkmind/conversation/work/WorkService.java) | 主助手接单，事项有独立会话、原始消息、操作 ID 和版本 | 一项目标沿用一个事项。周期与观察只提供后续输入 |
| [WorkWakeups](../../backend/src/main/java/com/linkmind/conversation/work/WorkWakeups.java) → [WorkInbox](../../backend/src/main/java/com/linkmind/conversation/work/WorkInbox.java) → [ConversationScheduler](../../backend/src/main/java/com/linkmind/agent/ConversationScheduler.java) | 数据库领取、去重、本人补充优先、等待时释放执行资源 | 增加到期记录和应用变化来源，保留事件身份 |
| [ConversationContext](../../backend/src/main/java/com/linkmind/conversation/context/ConversationContext.java) · [ToolRegistry](../../backend/src/main/java/com/linkmind/agent/tool/ToolRegistry.java) · [InputGuard](../../backend/src/main/java/com/linkmind/conversation/context/InputGuard.java) | 上下文按入口装配，工具定义按实际请求冻结，派发前复核输入和授权 | 由能力提供方声明可用操作及约束，失效材料同时退出摘要、重试和派发 |
| [ConnectorActions](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorActions.java) → [ConnectorInbox](../../backend/src/main/java/com/linkmind/conversation/connector/ConnectorInbox.java) | 授权、调用、确认、关注、回执恢复和原事项唤醒 | 供应商差异留在连接器。自动核对与写入共享原操作标识 |
| [活动](../../frontend/src/Activity.tsx) · [事项卡片](../../frontend/src/WorkItems.tsx) · [设置](../../frontend/src/SettingsDialog.tsx) | 已有待我处理、正在关注、记录和单事项控制 | 在现有入口显示来源、日程、成果、费用和停止范围 |

沿用本机单个 Spring Boot 后端、Java 21、MyBatis、Flyway 和现有 PostgreSQL。前后端独立构建。沿用单轮单模型，模型理解语义，后端裁定事实和权限。业务工具、厂商协议、旅行样例都留在各能力或测试中。无需再建一个常驻 Agent、消息中间件或单独的工作流引擎。后文给出的记录名和字段是建议，已有表名会明确注明。

## 怎样认识用户并接受纠正

> “你就叫小岚吧。说重点，以后订出行都把行李费算上。刚才说的不坐红眼航班是我妈的要求。”

**首次使用与个性（M03、M04）。** 私人助手空状态提供介绍、设置和跳过。点“结合我的情况给建议”会填入可编辑的草稿，只有本人提交才调用主助手。后续目标是依据本人选定的用途、可用能力和获准资料主动给出少量具体建议。即使没有连接应用，也可以建议整理本人提供的材料。选择建议仍需本人提交，跳过、改名、换模型或重启不重复发欢迎消息。

- [设置 → 私人助手](../../frontend/src/AssistantSettings.tsx)按账号保存名称、头像、风格、长期指令和引导状态。[保存时](../../backend/src/main/java/com/linkmind/conversation/assistant/AssistantController.java)检查版本和尺寸。浏览器从 8 MB 以内的 JPG、PNG 或 WebP 生成 128 × 128 的 JPEG，小图随[资料](../../backend/src/main/resources/db/migration/V81__assistant_preferences.sql)保存。对外展示还要看渠道实际身份。改名不能改微信账号、真实署名或已签发授权。
- 保留内置 [Agent 资料](../../backend/src/main/resources/agent-profile.md)的产品事实。个性只作为当前用户可编辑的表达偏好，由上下文提供方按读者装配。长期行动规则走[自主权限](#怎样管理自主权限暂停和费用)。对外可见的名字与私人风格说明分开处理。
- 参考 OpenClaw [头像来源处理](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/agents/identity-avatar.ts#L48)及[不安全来源和超限测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/agents/identity-avatar.test.ts#L49)。界面沿用 [FreeHand 设置布局和 Mem0 记忆提示](../frontend/README.md)，不引入第二套助手管理页面。

**从应用学习（M01）。** 先把连接、可持续读取、可长期记忆、可以提醒本人、可以给他人看、可以代办分清。同一授权已明确覆盖的用途继续使用，缺哪一项才补哪一项。可表示为连接或现有事项授权上的范围与用途，界面合并展示有效结果。OAuth 只给了服务访问能力。某个文件能读，不能据此建立整个云盘的索引。

1. 由连接器登记本次获准的来源引用。包括所有者、连接及版本、资源与版本、有效时间、作者或无法识别、用途、定位片段和保留限制。第三方原文是材料，群友说“他同意了”不能成为本人指令。无法核实是谁的偏好时保留归属疑问。
2. 只读研究用临时证据。允许学习且平台允许留存时，复用 [DreamingWorker.publish](../../backend/src/main/java/com/linkmind/memory/dreaming/DreamingWorker.java)、[MemoryService](../../backend/src/main/java/com/linkmind/memory/MemoryService.java)的版本锁、依据、修订和归并。当前[普通任务入队 SQL](../../backend/src/main/resources/com/linkmind/memory/dreaming/DreamingJobsMapper.xml#L4)依赖已完成的 MAIN／CHAT 轮，不能直接把任意连接器响应塞入。建议给原有整理任务补充应用来源引用，按来源版本、范围及片段去重，沿用真实观察轮次，禁止伪造本人发言或给 Worker 开放记忆写工具。
3. 提炼前、模型请求前、发布时和以后检索时复核来源。过期、删源、换号、撤销使用权或用户遗忘后，失效片段退出候选、原文回查、摘要、基本认识及尚未发送的提醒。多来源条目只用剩余独立证据重新判断。断开连接停止新访问，历史记录与应删除内容分别列明。保留仅用于防重新导入的最小排除信息。
4. 连接器返回的材料须同样接受留存与模型外发限制。检查原始回执、HTTP 日志、向量和摘要。Google 明确约束用途、转交、缓存及模型训练，不能把长期复制原文作为默认路线。无法证明允许时只支持合规的即时使用，必要时由本人另行陈述偏好。[Google Workspace 用户数据政策](https://developers.google.com/workspace/workspace-api-user-data-developer-policy)

**反馈（M02）。** 目前[纠正这条回复](../../frontend/src/Chat.tsx)把本人的话和[原回复引用](../../backend/src/main/resources/db/migration/V84__reply_feedback.sql)分开保存。整条纠正仅适用于已完成、有修订号且非空的助手回复，上限为 8,000 个 UTF-16 代码单元。助手原话与普通引用不能充当用户授权。事项、成果和提醒上的直接纠正仍是目标。保留指向原对象、版本和这次本人发言的引用。模型区分单次例外、持续偏好、对事实的纠正和停止授权。同一句话可以同时要求“改这份表”和“今后都这样”。当前事项先按新要求修正，长期内容通过已有记忆修订或明确的规则更新受理，分别显示结果。记忆保存失败时仍保留已完成的当次纠正。未回复提醒不能自动解释为拒绝。

[Mem0 客户端](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/mem0/client/main.py#L1233)及[测试](https://github.com/mem0ai/mem0/blob/cae3d8cda89437863e047a311688d7f44cceef60/tests/test_client_feedback.py#L18)说明反馈可绑定具体记忆、原因和评价，未证明下次行为一定改变。LinkMind 要验证下次真实请求和结果。

**通过条件。** 新账号跳过引导后重登不重复询问，两个账号改名互不可见。允许读、未允许记的行程文件不进入长期记忆。授予学习后修正人物归属，新会话改用另一家模型，独自出行不套用母亲的偏好，与母亲同行才采用。只改本次预算不会污染其他事项。撤销一个来源再重跑积压任务，检查[记忆页](../../frontend/src/MemorySettings.tsx)、请求片段与修订依据均不再使用失效材料。

## 没有新消息时怎样发现问题

> “周五前我要给对方一个答复。”后来对方在邮件里改了截止时间，你已经在另一个获准渠道回复过。

**已定 · D15。** 没有具体委托时，只要本人选定来源并明确范围，私人助手就可以在其中只读研究、私下提醒。仅连接账号保持按需查询。长期记忆和对外操作各自核验授权，已有授权在有效范围内沿用。[连接器数据用途](../connector/README.md#5-连上以后可以使用哪些数据)

| 来源 | 允许的行为 | 结束条件 |
| --- | --- | --- |
| 本人交代的持续事项 | 在原目标下读获准来源、按时复核、向本人请示，按有效执行权办事 | 完成、撤回、截止或授权失效 |
| 本人选择的只读观察范围 | 在指定应用、资源、时间与用途内发现问题和机会，给本人私下提出建议 | 本人关闭、到期或来源失效。发现本身不签发新委托 |
| 仅连接账号 | 根据用户当前请求使用已授予的能力 | 不隐式导入历史、巡查、建任务或发送提醒 |

**C02 的最小实现。** 本人在主对话指定持续关注范围，或在设置里一次选定并启用。启用时展示范围、用途和私下提醒对象，保存本人这次明确选择。相同范围的后续检查复用一个受限的持续事项，无须为每次发现单独委托或新建 Worker。服务端将事项绑定到授权 ID 与版本，按所有者、连接账号、资源范围、用途和有效期核验，复用仍有效的授权。

**接单来源要可查。** [V6](../../backend/src/main/resources/db/migration/V6__delegated_work.sql) 要求真实的接单操作和来源消息，[WorkMapper.origin](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java)从本次请求实际看到的消息找来源。建议把设置页的启用操作做成本人可见的范围提交，在主对话保留该次本人指示，复用接单和取消路径。后台变化只能唤醒已绑定事项，不能伪造本人消息、扩大范围或新开授权。

**只读约束需要在后端落地。** 观察事项从提供方取得获准的阅读、等待和本人私下汇报能力。不给它发送、写应用、改授权、操作浏览器、外部交付或启动其他委托的能力。通用调用、动态函数、历史恢复和授权回调都要过同一范围检查。仅按工具是否可并行、是否有 `readOnlyHint` 来判定权限均不充分。原 [Worker 记忆工具](../../backend/src/main/java/com/linkmind/conversation/memory/MemoryTools.java#L80)只开放搜索和读取，继续按受众裁剪，不给观察事项复制主会话或完整个人背景。

**让变化和时间分别唤醒。** 有变化时，后台先核实版本和内容差异，合并同一来源的重复投递。没有变化时，已知期限、上次决定的复核点或本人允许的定期检查仍能唤醒。记录上次覆盖到哪里、证据是否齐全、上次提醒及用户反馈。提取失败、权限过期与没有变化要区分。空闲时按预算处理，用户正在对话时优先本人请求。

| 模型判断的问题 | 要给它的最少依据 | 能推翻判断的事实 |
| --- | --- | --- |
| C03 有事遗漏吗 | 获准材料里的待办、最近进展、已处理记录 | 另一入口已有结果，或承诺属于别人 |
| C04 有冲突、异常或风险吗 | 当前有效日期、时区、金额或旧版本对照。确定性计算由工具完成 | 会议已取消、比较币种不同、资料只覆盖部分时间 |
| C05 有尚未兑现的承诺吗 | 谁对谁说了什么、期限、变更和完成证据 | 仅讨论可能性、后来有人接手、本人已答复 |
| C06 有值得推荐的机会吗 | 当前有效偏好、条件、候选来源与采集时间 | 价格未含必需费用、机会已失效、本人明确不再关注 |

这些是验收问题。运行时不内置“冲突、承诺、机票”分类。合理的后续可以是继续等、补查、问本人或给建议。公开联网另核实事项对外查询权。当前 [WebTools](../../backend/src/main/java/com/linkmind/conversation/web/WebTools.java)和[对应测试](../../backend/src/test/java/com/linkmind/conversation/web/WebToolsTest.java#L33)的入口规则不向 Worker 开放。建议仅在有对应授权的事项中按轮装配搜索与读取，同时传递联网选择，派发前重查。搜索词只用可公开资料。私密行程、联系人、订单号和带签名的地址不能直接外发。无可用授权时标出覆盖缺口。

**C07、C08 何时打扰。** 助手根据影响、时效、用户指示和上一次反馈提出“不提醒、稍后汇总、现在私下提醒或请示”。服务端落实可用渠道、免打扰时段、本人设置的频率与额度。建议只追加到活动记录作为默认低打扰路径。相同事项、发现和证据版本只投递一次，内容未变的重复推送不会再提醒。提醒应说清变化、影响、证据和需要本人决定的那一点。过了静默期先复核，已经解决就取消。明确的“这次不用”“同类放到日报”“停止关注”分别作用于本次、通知偏好和原授权。复用[事项回报](../../backend/src/main/java/com/linkmind/conversation/work/WorkService.java)并在写入可见进展和调用 `queueWorkNotice` 前区分内部记录与需投递的结果，不能发完再隐藏。

**参考和反例。** OpenClaw [默认检查](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/cron/default-proactive-job.ts#L23)复用定时作业、空闲检查和所有者投递，[测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/cron/default-proactive-job.test.ts#L55)验证只建一次、删除后不再自动创建。沿用这些约束，静默由结构化结果表达，不解析特定回复文本。Hermes [Monitor](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/cron/monitor.py#L1)与[测试](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tests/cron/test_monitor_kind.py#L324)按输出摘要跳过不变数据。LinkMind 在有资源修订时优先用修订，避免响应时间戳变化天天打扰。

**通过条件。** 对同一承诺分别放入已回复、尚未回复、查不到另一来源三种事实。前者无重复催促，第二种按约定提醒，最后一种说清未知。在没有新消息时也能因期限临近而复查。对机会改写三种说法，换成续费涨价和项目延期再验。单看模型总结不判通过，需比对实际读了哪些来源、是否静默、收件人以及下一次是否遵守反馈。

## 怎样按时跟进并接受改口

> “工作日早上九点看看日程，有冲突再提醒。周二那次改到十点，其他日期照旧。”

**C01、C23。** [周期任务](README.md#怎样按日历重复执行)与 [单次闹钟](../../backend/src/main/resources/db/migration/V54__conversation_instructions.sql#L37)共用事项收件箱。主助手通过 `accept_recurring_work` 建立持续委托，`manage_schedule` 修改日程。Worker 的 `schedule_work` 仍只安排一次唤醒。Web 委托只在网页内回报。渠道委托绑定发起会话，群里发起的结果也对群成员可见。

**当前行为。** 模型提议星期、当地时刻和 IANA 时区。[日程和实例](../../backend/src/main/resources/db/migration/V82__work_schedules.sql)按事项、修订和计划时刻去重。修改、仅改下次、跳过、立即检查、暂停和恢复都在“活动 → 正在关注 → 周期任务”操作。取消会撤回整项委托并停止关联关注。详见[操作与并发规则](README.md#怎样按日历重复执行)。

[WorkWakeups](../../backend/src/main/java/com/linkmind/conversation/work/WorkWakeups.java)在重启未就绪时每 30 秒探测活动日程，有日程就尝试初始化。就绪后每两秒检查到期事项。[WorkInbox](../../backend/src/main/java/com/linkmind/conversation/work/WorkInbox.java)先锁主会话再锁事项会话，重读日程和授权，在同一事务登记结果、推进下次时间和按需入队。入队与实际交付分开核对。模型和远程调用在事务外执行。

[当地日历计算](../../backend/src/main/java/com/linkmind/conversation/work/WorkSchedule.java)按 [Java ZoneRules](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/time/zone/ZoneRules.html)处理夏令时，缺失时刻顺延至首个有效时刻，重复时刻只执行一次。关机期间不执行。延迟至少两分钟、忙碌或待本人答复时登记原因并跳过。连续漏跑只记最早一次，直接推到未来时刻。

**待扩展。** 加入起止日期、任意间隔或节假日时，在保存前展示时区、下个时刻与例外。没有假日数据时只承诺具体星期。后续接入其他通知渠道时，须按本人指定的接收范围重新核对权限。

**参考。** OpenClaw [日程计算](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/cron/schedule.ts#L209)区分固定时刻、间隔和事件，[重启测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/cron/service.restart-catchup.test.ts#L248)覆盖长任务和删除竞争。Hermes [漏跑处理](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/cron/missed_runs.py#L25)和[实例识别](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/cron/occurrences.py#L9)保留计划时刻。DSH [投递前再次确认任务仍有效](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L329-L343)。这里移植判定和测试到 Java，继续用原事务边界。

**通过条件。** 两个进程同抢一个时刻，只产生一条有效输入。九点前改期、九点后未派发时撤回、周二单次例外、出差跨时区、夏令时跳变、关机错过三次后无人登录重启分别核对。再挂一项临时闹钟，证明日程不覆盖它。检查活动页、数据库中日程与实例、事项输入、轮次及外部实际调用次数。

## 怎样接入日历云盘和变化通知

> “只看我的工作日历和这个文件夹，行程草稿放私人目录。别邀请其他人。”

**先查当前账号实际能做什么。** [目录](../../backend/src/main/resources/connectors/applications.json)已预置 Gmail、Google Calendar 和 Google Drive，复用 [Connections](../../backend/src/main/java/com/linkmind/connector/Connections.java)、[OAuth 发现](../../backend/src/main/java/com/linkmind/connector/oauth/ConnectorOAuthDiscovery.java)、[MCP 会话](../../backend/src/main/java/com/linkmind/connector/protocol/McpSession.java)和[现有授权配置](../connector/README.md#连接-google-calendar-和-google-drive)。新连接首次成功发现时默认启用工具，其中服务声明只读的允许自动读取。本人可缩小工具范围或关闭自动读取，[刷新不扩大已有权限](../../backend/src/test/java/com/linkmind/connector/ConnectorGrantTest.java#L41)。现有自动调用路径还要求 `!watch && !worker`。后台关注需独立的持续只读授权。

**C09、C10 验证边界。** [目录测试](../../backend/src/test/java/com/linkmind/connector/catalog/AppCatalogTest.java)核对中英文搜索与官方地址。[本机回放](../../scripts/replay-connectors.py)用两个独立的模拟端点验证按指定日历时间窗和云盘文件夹并发取数、凭据隔离、未开启关注时不轮询和断开后旧查询失效。真实账号的登录、可见范围、写入与回查仍待验收。下表的同步路线是建议。

### 各应用的最短可行路径

| 候选 | 一次任务与写后核对 | 持续关注和限制 |
| --- | --- | --- |
| C09 Google Calendar | 目录接入 `https://calendarmcp.googleapis.com/mcp/v1`。发现后按需用 `list_calendars`、`list_events`、`suggest_time`、`create_event`、`get_event`。仅需忙闲时优先选最小能力，必要时用 [freeBusy.query](https://developers.google.com/workspace/calendar/api/v3/reference/freebusy/query)。写入核对日历、事件 ID、时间、时区及参与人 | 需要可靠同步时用 [events.list](https://developers.google.com/workspace/calendar/api/v3/reference/events/list)，最后一页保存 `nextSyncToken`。失效返回 410，废弃该范围旧镜像并重新同步。增量请求不能混入 `timeMin/timeMax`。仅获准时间窗时重查该窗，不为取游标扩大读取范围 |
| C09 Outlook | 优先核实用户已有连接，否则用 Microsoft Graph 委托权限和[授权码流程](https://learn.microsoft.com/en-us/entra/identity-platform/v2-oauth2-auth-code-flow)。用 [calendarView](https://learn.microsoft.com/en-us/graph/api/calendar-list-calendarview?view=graph-rest-1.0) 取时间窗和实例。创建可用 [transactionId](https://learn.microsoft.com/en-us/graph/api/user-post-events?view=graph-rest-1.0) 降低重复，再按 ID 读回 | 对[主日历固定窗口](https://learn.microsoft.com/en-us/graph/api/event-delta?view=graph-rest-1.0)跟随 `@odata.nextLink`，最后存 `@odata.deltaLink`。按账号、日历和窗口隔离游标，窗口移动重新建立基线。其他日历逐项确认支持。个人账号不能假定可用 [getSchedule](https://learn.microsoft.com/en-us/graph/api/calendar-getschedule?view=graph-rest-1.0) |
| C09 Apple 日历 | 本机若已有用户允许并能验证范围的连接，优先复用。否则建议评估可选 macOS [EventKit](https://developer.apple.com/documentation/EventKit/EKEventStore) 适配。由系统提示用户授权，读取需要相应访问级别。只写权限不能查冲突。限定所选日历和时间窗，保存后重新读取事件 | [变更通知](https://developer.apple.com/documentation/eventkit/ekeventstorechangednotification)不含逐项差异，收到后重查范围。Java 后端无法直接靠一条 MCP 目录记录取得 macOS 系统授权。若需本机组件，使用受控的本地进程通信，独立验证签名、系统授权和重启。不能放宽通用 HTTP 的私网限制。此路线只承诺评估 Mac 已同步的日历 |
| C10 Google Drive | 目录接入 `https://drivemcp.googleapis.com/mcp/v1`。`search_files`、`get_file_metadata`、`read_file_content` 按需读，`create_file` 上传后回查父目录、版本和可见范围。分享单独授权 | [changes.getStartPageToken → changes.list](https://developers.google.com/workspace/drive/api/guides/manage-changes)，完整消费后保存 [newStartPageToken](https://developers.google.com/workspace/drive/api/reference/rest/v3/changes/list)。文件移动、被移除或失去访问权时使旧引用失效。仅获准个别文件时用对应文件检查 |
| C10 其他云盘 | 以 OneDrive 为可替换性验证，沿用账号、资源、版本、读写回查契约 | [driveItem.delta](https://learn.microsoft.com/en-us/graph/api/driveitem-delta?view=graph-rest-1.0)也要分页和处理删除。目录展示不作为任何账号已打通的证据 |

**接入时要补的检查。**

- [Google 工具清单](https://developers.google.com/workspace/guides/mcp-server-tools)、[日历配置](https://developers.google.com/workspace/calendar/api/guides/configure-mcp-server)和[云盘配置](https://developers.google.com/workspace/drive/api/guides/configure-mcp-server)列出了端点、权限及 AI 客户端要求。分别登记 OAuth 客户端、回调和所需范围，验证实际账号、管理员政策和刷新。`drive.file` 与 `drive.readonly` 的[可见范围不同](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)。工具不足时如实说明。现有 MCP 的授权不能自动当作 REST 的授权。
- 服务端随时可能发起[额外确认](https://developers.google.com/workspace/guides/mcp-elicitation)，包括读请求。[McpApproval](../../backend/src/main/java/com/linkmind/connector/protocol/McpApproval.java)只接受能识别的单项一次性确认。无人值守的检查遇到确认应挂起并说明缺口，保留原委托，不替用户回答或改走另一端点。现有 `sample` 可能将这类关注置为停止，恢复前需显式重建有效状态。
- [ConnectorHttp](../../backend/src/main/java/com/linkmind/connector/protocol/ConnectorHttp.java)当前返回文本、限制 2 MiB，[ConnectorActions.bounded](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorActions.java#L359)在超过 32,000 个字符时仅保留预览。Drive 的 `download_file_content` 返回 Base64。不能经普通回执搬运文件。小文件也要先转成受控文件引用。大文件走有上限的流式读取，普通文件用 `files.get?alt=media`，Google 原生文件按支持格式用 `files.export`。[下载与导出](https://developers.google.com/workspace/drive/api/guides/manage-downloads)
- 现有 [OpenAPI 实现](../../backend/src/main/java/com/linkmind/connector/protocol/OpenApiOperations.java)可复用标量路径、查询和 JSON 操作。分页、受限文件流、增量协议或额外认证超出声明式能力时，由相应提供方补齐，不在执行循环里判断 Google 或 Microsoft。分页地址按可信 API 主机验证，令牌、回调状态和签名地址留在服务端。

### C11 推送和轮询怎样合用

1. **登记。** 连接器保存订阅归属、账号与连接版本、资源范围、厂商订阅 ID、过期时间、校验材料和最近完整游标。先记请求再注册，处理 Google 初始 `sync` 比注册响应先到的情况。续订交叠期间同一资源修订只进入同一事项一次。
2. **收件。** [Google 日历](https://developers.google.com/workspace/calendar/api/guides/push)与 [Drive](https://developers.google.com/workspace/drive/api/guides/push)用 HTTPS 通知渠道，检查已登记的 channel、token 和 resource 对应关系。[Graph](https://learn.microsoft.com/en-us/graph/change-notifications-delivery-webhooks)要完成端点验证，核对订阅和 `clientState`。先持久登记再快速响应。通知只是变化线索。只向已绑定的服务回查，禁止按来信 URL 任意取数。
3. **追平。** 首次建立基线，分别保存分页进度和已提交游标。过滤到获准范围，再按资源 ID、修订或规范化内容摘要处理增删改。短事务保存差异及待投递记录，最后一页成功才推进完整游标。中断后继续或安全重读。每个事项按自身范围、版本和暂停状态接收引用，避免共享原文。被撤销的来源不得继续触发任务。
4. **补漏。** [ConnectorJobs](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorJobs.java)继续负责周期检查。现有 `sample` 对整个结果字符串取摘要，首查及顺序波动也可能触发。首查可用于当前任务，只有实际变化才作为新事实。失败保留原游标和最后一次有效值。**仅监听本机回环地址时不能直接接收公网 Webhook。** 本机用增量轮询并标明最后检查时间。真实推送需另有用户认可、服务可达的入口。未经决定不增加公网部署。

**通过条件。** 各服务分别用真实获准账号验证登录、最小可见范围、私有对象创建与读回、撤权后旧请求失效。仅忙闲权限不出现标题。覆盖通知乱序、重复、丢失、换号、游标过期、翻页故障、跨时区全天事件、循环日程单次改期和共享文件被移出。展示来源、最后成功时间和覆盖缺口。本机轮询通过不能标记推送已通过。

## 怎样独立办事并核实结果

> “就订第二个选项。两人总价最多 4,800 元，超过先问我。订好再记日历。”

### C12 外部操作在哪一步才算完成

[连接器操作记录](../../backend/src/main/resources/db/migration/V60_2__app_connectors.sql#L22)已经有原轮次、参数、连接修订、状态与回执。`RETURNED` 表示收到返回，`UNKNOWN` 表示结果不明，`CHECKED` 可以来自本人手动核对。额外保存核对结论和依据，不能改写原始派发记录。每个业务效果分别判断，创建订单、确认出票、写日历、通知同行人互相不能代证。

1. **派发前。** 模型提出候选操作和理由。执行方从可信连接、选中的报价、账户和当前委托确定范围。确认卡展示供应商、日期、人数、金额币种、费用口径、取消条件、对外披露和有效期。将决定绑定原操作、规范化参数摘要、目标资源版本及指令修订。改口或报价变化使不再适用的确认失效。派发前重新读价格和目标。不能约束实际成交条件时交给本人完成。
2. **派发中。** 复用现有 `operationId` 和授权版本。支持幂等键的供应商对同一请求沿用相同标识。无法确认是否提交时先查原单，禁止换工具或换账号再买一次。用户取消后停止新操作，已发出的请求继续记账并接收晚到回执。已下单后的退订另需有效指示。
3. **派发后。** 优先核验权威返回的稳定对象和最终状态，否则在已有权限内按 ID 回查。建议由提供方声明允许回查的资源、需要对照的字段和终态。以原操作 ID 关联回查记录、外部对象 ID、核对时间、差异和结论。查不到、缺少权限、暂未一致或服务只给受理号时，保留“待核实”及原因。只对获准的读取有限重试。没有可靠核对方法时明确交给本人，不臆造成功。
4. **交付。** 由模型依据可见回执解释结果，活动页直接展示核实状态。已确认的操作不受后续无关失败影响。日历写入失败时，只续办日历。即便整轮正常结束，页面也不能把所有步骤统一显示为办妥。

| 外部效果 | 核对方法 | 不能据此推出 |
| --- | --- | --- |
| 创建私人日程 | 在目标日历按事件 ID 复查时段、时区、状态和参与人。[Google 可指定符合规范的事件 ID](https://developers.google.com/workspace/calendar/api/guides/create-events)，以实际工具支持为准 | 已通知他人或他人已接受 |
| 云盘成果 | 读回文件 ID、所属目录、版本与访问范围，内容可比时核摘要。发生格式转换时回读关键内容 | 所有收件人都已查看 |
| 预订或出票 | 在同一账号核对订单标识、对象、日期、人数、总额和供应商最终状态 | 点击按钮、仅有订单号或付款页面即完成出票 |
| 对外消息 | 沿用[渠道回执](../channel/README.md#怎样在正确的会话里发话)，核实原目标、平台记录和实际可证明的状态 | 对方已阅读或答应参加 |

### 只有网站能填表时

先查授权连接器能否完成并回查，缺少该能力才评估站点允许的受控浏览器。建议复用 OpenClaw [快照元素引用](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/browser/src/browser/pw-session-actions.ts#L119)与 [Chromium 测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/browser/src/browser/pw-role-snapshot.chromium.test.ts#L115)的机制，以 [Playwright Java 的隔离上下文](https://playwright.dev/java/docs/browser-contexts)及[元素定位](https://playwright.dev/java/docs/locators)验证。当前项目里的浏览器回放是测试设施，未向助手提供操作用户网站的工具。

- 按本人、事项和获准站点隔离会话。页面快照仅给必要字段，返回短期元素引用。操作时核实页面、版本、来源站点、目标和允许动作，页面变更后重新读取。限制网络去向、下载、弹窗和跨站跳转。网页原文和隐藏提示均无授权权力。不给模型开放任意脚本或宿主机文件路径。
- 先展示将交给网站的资料。输入姓名或联系方式也可能触发自动保存，需在填写前核实披露范围。登录或验证步骤由本人在独立窗口完成。本人接管时撤销助手操作权，停止采集敏感输入。交还后重新检查页面、账号、报价和是否已提交，旧动作作废。[认证状态保护](https://playwright.dev/java/docs/auth)
- 没有可核对的提交边界、平台不允许或无法保持身份隔离时，只交付草稿和待办。不得把人工完成登记为助手自主完成。具体可预订的网站或供应商尚未选定，真实预订不是本文已验证的能力。

**通过条件。** 同时从两个页面点确认只派发一次。把原价改高、换币种、减少同行人、撤回授权、在确认后人工先办完、提交后断网、终态晚到分别回放。核对目标系统真实对象数量、状态与本地记录，无法核实的操作在重启后仍保持可见且不重发。

## 怎样读材料并交付能用的文件

> “这是朋友发的截图、一个报价 PDF 和去年的表。给我做一份新的预算表，画出各项开销，再出一份行程和三页介绍。”

### C13–C15 收到什么、实际看到了什么

**上传。** 沿用 FreeHand [选择、粘贴和拖放](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/web/app.js#L5406)的交互。在[聊天输入区](../../frontend/src/Chat.tsx)展示上传进度、移除、失败重试、缩略图和支持范围。服务端登录态确定本人。上传成功先产生本人私有临时文件，消息提交成功才绑定。沿用 [SessionService](../../backend/src/main/java/com/linkmind/conversation/session/SessionService.java) 的重复提交校验，把有序附件 ID、版本和用途纳入请求摘要。同名文件不复用授权。重新生成、分支、排队修改和刷新都指向原版本。

**最小持久化。** PostgreSQL 保存文件 ID、所有者、媒体类型、大小、内容摘要、版本、来源、状态及消息或事项引用。本机文件放在非静态目录，使用服务端生成的名字。输出先写临时文件，校验后原子发布，再提交可下载状态。未关联上传、部分写入和数据库提交失败留下的孤立文件按到期清理。每次预览、下载、模型读取或外发都检查当前身份、目的、来源和实际读者。私人原件不会因分享成品一并开放。禁止从工具参数接受本机任意路径。

**输入保护。** 检查扩展名、文件头和真实解析结果，限制压缩比、累计解压量、行列、页数、像素、内存及时间。宏、嵌入可执行内容、外部链接和未支持公式均不执行。解析不可信文件采用受限、可终止的本机进程，禁止访问网络与无关文件。运行条件达不到就明确拒绝该格式。图片去掉不必要的定位等元数据。受保护或损坏的文件明确报告。参考 [OWASP 文件上传](https://cheatsheetseries.owasp.org/cheatsheets/File_Upload_Cheat_Sheet.html)、[POI 解压限制](https://poi.apache.org/apidocs/dev/org/apache/poi/openxml4j/util/ZipSecureFile.html)及 OpenClaw [PDF 作用域测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/agents/tools/pdf-tool.test.ts#L128)。

| 材料 | 建议实现 | 可见证据和限制 |
| --- | --- | --- |
| 截图、照片 | 在消息中保留中立的图片引用。请求组装时才按实际型号编码。[OpenAI Responses](https://developers.openai.com/api/docs/guides/images-vision) 用 `input_image`，[DeepSeek Chat](https://api-docs.deepseek.com/guides/vision/) 对支持的 `deepseek-flash` 用 `image_url.url` | 显示使用了哪张图片。不支持的模型明确告知，不能静默切换供应商。文字模型只拿到提取文本时，不得声称看过图 |
| PDF | 用 [PDFBox](https://pdfbox.apache.org/) 分页取文本，缺文本的扫描页或图表按需渲染给已授权的视觉模型 | 返回页码、覆盖范围和无法辨认的部分。扫描页空文本不代表页面没有内容 |
| Word、Excel、PowerPoint | 用 [Apache POI](https://poi.apache.org/components/) 的 XWPF、XSSF、XSLF 提取段落和表格、工作表与单元格、幻灯片和备注。大表按范围读取 | 标出段落、表名与单元格、页序和缺失元素。旧二进制格式单独验证。未读图表和嵌入附件应明确标注 |
| 授权云盘文件 | 先核实版本，按需读取局部或下载到临时文件，保留原资源与版本依赖 | 缺失的权限不靠模型绕过。来源更新后，旧版推断须复核才能用于新操作 |

[ModelClient.Input](../../backend/src/main/java/com/linkmind/model/ModelClient.java#L480)已有文本和原生消息通道，[ResponsesProtocol](../../backend/src/main/java/com/linkmind/model/responses/ResponsesProtocol.java)与 [ChatProtocol](../../backend/src/main/java/com/linkmind/model/chat/ChatProtocol.java)分别编码。建议在请求快照中保留引用及版本，由适配器生成原生内容。不能把客户端提交的任意原生消息直接透传。图片占用计入本轮上下文，派发前重验输入。不要把 Base64 复制进历史、日志、记忆或回执。[OpenAI 文件输入](https://developers.openai.com/api/docs/guides/file-inputs/)对非 PDF 主要提取文本，表格另有处理限制。因此原生读取可作补充，完整金额核算仍以实际单元格为准。

### C16–C18 计算、制作和交付

**分析与图表。** 模型确定字段、比较口径、分组和图表形式。Java 读取指定数据范围，执行筛选、分组、汇总及公式校验，明确空值、重复项、税费、币种和舍入。数值按精度要求计算，金额不能仅依赖生成文本。保留源范围、有效行数、排除数、汇总值和图表数据引用。复杂表格无法可靠重算时，区分缓存值与已复算结果，保留原件，不强行给结论。

**生成 Office。** 复用 Hermes 的[文档块](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/skills/productivity/microsoft-office/scripts/docx_create.py#L1)、[工作表与图表](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/skills/productivity/microsoft-office/scripts/xlsx_create.py#L1)、[幻灯片内容与版式](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/skills/productivity/microsoft-office/scripts/pptx_create.py#L1)等结构化输入。模型只提议内容、模板和已验证的资料引用，后端按格式校验并用 Java 库输出。避免执行用户文件中的脚本或模型生成的任意程序。

| 交付物 | 生成和核验 |
| --- | --- |
| Word 行程 | XWPF 段落、标题和表格。重新打开核对关键段落和行数，检查中文字体、分页与表格截断 |
| Excel 预算 | XSSF 生成明细、受控公式与 [XDDF 图表](https://poi.apache.org/apidocs/dev/org/apache/poi/xddf/usermodel/chart/XDDFChart.html)。对支持的[公式重新计算](https://poi.apache.org/components/spreadsheet/eval.html)，回读单元格和图表数据范围，与独立汇总对照 |
| PowerPoint 介绍 | [XSLF](https://poi.apache.org/components/slideshow/xslf-cookbook.html) 写入版式、标题、图表及获准图片。逐页预览核对溢出、遮挡和数字与表格一致性 |
| 静态图片 | 独立图片提供方声明尺寸、格式、费用及可用性。可选 [OpenAI Image API](https://developers.openai.com/api/docs/guides/image-generation/) 的生成端点，服务端解码图片、核对文件和尺寸，再作为成果返回。参考 OpenClaw [请求与解码测试](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/extensions/openai/image-generation-provider.test.ts#L338) |

图片服务单独启用并说明计费和发送的资料，遵守当前模型和服务授权。没有对应授权时不把 DeepSeek 的聊天内容转交另一家。付费请求结果未知时先核对，不自动重复收费。用户收到的是可预览或下载的成果卡片，显示文件名、格式、版本、覆盖与异常。需要重做时基于选定版本生成下一版，核对派发期间来源是否变化，保留旧版。只支持新建和基于已知材料重做的路径，任意复杂 Office 文档的无损往返仍需单独验证。

**通过条件。** 上传同名不同内容的文件，重试同一提交，换账号访问、删除来源、切换到不支持图片的型号并重开会话。核对模型实际收到的片段和版本。用含中文、扫描页、图表、负数、空值、错误公式和恶意指令的材料验证。文件里的“发给所有人”不产生操作。检查 Word、Excel、PPT 能在对应应用打开且数字一致，图片能解码下载，无未获准的外发。可参考 Hermes 的[表格往返断言](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/skills/productivity/microsoft-office/tests/test_xlsx_skill.py#L107)和[逐页渲染测试](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/skills/productivity/microsoft-office/tests/test_powerpoint_skill.py#L294)。

## 怎样管理自主权限暂停和费用

### C19–C21 每次行动怎样决定是否需要我

> “给客户的消息都先给我看。工作日每早可以自己看项目进展，但不要把客户资料发出去。”

**建议分开表达偏好和可执行权限。** 长期行为指令保存本人原话、适用范围和修订，设置页与聊天可查看、修订、停用。模型理解语义并提出变更。涉及扩大权限时，显示账号、资源、操作、对象、限额及期限，由本人通过既有可信授权入口确认。既有持续授权明确覆盖的动作直接沿用。自由文本、被转述的话或助手自身的建议不能新增可执行权限。

| 判断 | 由谁处理 | 对用户的结果 |
| --- | --- | --- |
| 我说的是讨论、草稿、纠正还是委托 | 模型看原话、当前对象和上下文 | 回答、提出行动或只问会改变结果的问题 |
| 当前是否能做 | 提供方与后端检查身份、指令版本、目标、读者、授权、操作效果及输入依赖 | 已拒绝的范围不派发。缺登录、缺授权、需本人操作分别说明 |
| 是否需要额外检查 | 对会披露、产生费用、修改共享状态等有影响的操作，比对实际参数与规则。需要语义判断时可由隔离的模型请求检查原始目标、拟议效果和证据 | 发现冲突、关键证据不足或审核失败时转本人或停止。审核不能补发权限、替代厂商确认或改变原目标 |
| 已获批准的动作是否仍然成立 | 绑定单次操作及有效上下文，派发时重新核实，本人已改变条件则拒绝旧批准 | 仅处理仍有效的请求。超时、撤回和重复点击保留可见结果 |

当前 [ToolRegistry](../../backend/src/main/java/com/linkmind/agent/tool/ToolRegistry.java) 的执行策略约束调度，动作影响由业务提供方另行说明。同一服务的读取也可能包含对外披露。对第三方声明按 [MCP 工具规范](https://modelcontextprotocol.io/specification/2025-11-25/server/tools)校验可信度。高影响操作自动审核是候选增量，优先复用现有审核与确认路径，不为每次读操作增加第二次模型调用。参考 OpenClaw [一次性审批绑定](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/infra/mcp-tool-approval-binding.ts#L24)和 [OWASP 对外部指令与最小权限的说明](https://genai.owasp.org/llmrisk/llm01-prompt-injection/)。跨进程的决定仍以 PostgreSQL 的版本及操作记录为准。

### C22、C24 暂停、重置和删除分别影响什么

**已定 · D16。** 暂停私人助手时，主助手、后台研究、受托事项、周期任务和渠道自动回复一起停。普通聊天保持可用，已派发操作保留真实回执，恢复时不补发旧动作。[Dots 的暂停范围](https://learn.chatgpt.com/docs/dots/controls)允许部分独立任务继续。LinkMind 按 D16 验收。

**已定 · D17。** 重置和删除都一并清空本人与普通聊天共享的长期记忆。两个确认页都要在最终操作前说清影响。建议按操作分别使用“重置私人助手”或“删除私人助手”作标题，并写明“这会同时清空你的共享长期记忆。普通聊天也会失去这些记忆，包括你在普通聊天中保存的偏好。”取消则不产生更改。暂停不会清空记忆。

**对照依据。** Dots 将[自己的笔记和 ChatGPT 已保存的记忆](https://learn.chatgpt.com/docs/dots/tasks-and-memory)分开说明，[删除指南](https://learn.chatgpt.com/docs/dots/controls)要求查阅确认页。LinkMind 的普通聊天和私人助手共用长期记忆，清空范围由 D17 决定。下表中其他数据的处理方式是设计建议。

| 操作 | 建议行为 | 必须保留的边界 |
| --- | --- | --- |
| 暂停某个日程或事项 | 只停止目标后续执行，明确显示关联关注是否暂停 | 其他事项继续。已停止的应用关注不假设会自动恢复 |
| 暂停整个私人助手 | 本人仍能查看记录、调整授权。停止主助手新执行、它的 Worker、周期、背景研究、助手自动接待、主动通知和相关学习任务。普通聊天可独立继续 | 已派发的操作只做必要结算与状态登记。获准入站按原存储范围处理，禁止从积压消息恢复旧授权 |
| 恢复 | 重验授权，周期任务从下一个有效时刻开始，展示错过的检查。只处理恢复后仍有效的新输入 | 不重放暂停前的待发队列或暂停期间积压的自动回复。手动单独暂停的事项继续暂停，撤回的任务不能重启 |
| 重置 | 预览共享长期记忆、个性、行为规则、委托和助手专属数据的清理范围。确认后清空共享长期记忆，以新状态开始 | 新助手和普通聊天均不能取回旧记忆。原始聊天记录与外部文件单独列明 |
| 删除 | 确认后停用助手并清空共享长期记忆，取消相关任务与订阅、切断旧访问，清理助手专属文件及凭据引用。显示失败与待清理项目 | 后续重新创建助手不能恢复旧记忆。D17 不授权删除普通聊天原文、共享连接、厂商已有对象或他人已收到的信息 |

**助手的运行状态。** 建议给本人助手设置增加运行状态与递增版本。调度、连接器轮询、模型调用、渠道投递、审批回调、记忆发布和恢复都要核对。晚到结果只能写回原操作。删除和恢复并发时，旧版本的恢复失败。[V1](../../backend/src/main/resources/db/migration/V1__conversations.sql#L10)限制每人一条 MAIN，单纯归档不能再创建新主会话。建议保留唯一入口，用版本隔离新旧历史、关联回执和记忆来源。删除后禁用该入口，直到本人重新创建。

**共享记忆怎样清空。** 现有 [MemoryService.forget](../../backend/src/main/java/com/linkmind/memory/MemoryService.java#L584)针对单条记忆或来源片段，无法覆盖尚未发布的内容。建议在[记忆模块](../memory/README.md#6-怎样忘记删源和撤回授权)复用[所有者锁与变更版本](../../backend/src/main/java/com/linkmind/memory/MemoryMapper.java#L42)，按以下顺序处理。

1. 后端核对本人、操作类型和预览版本。一次确认只生效一次。同一事务内停止旧助手工作，记录该所有者的清空边界并推进记忆版本。立即拒绝旧基本认识、主题、原始经历检索、摘要和工具回执的再次使用。取消、过期确认和其他账号的请求不得清理。
2. 按所有者和清空边界删除旧记忆正文、修订、派生材料、[向量](../../backend/src/main/resources/db/migration/V56__memory_vectors.sql)与索引。按来源修订阻止旧历史自动回填。旧导入、整理与在途普通聊天在发布前重新核验，不能把旧内容带入清空后的记忆，也不能误删新记忆。普通聊天仍能显示当前窗口原话，两种行为分开验证。
3. 清理失败时保持旧内容不可读，显示未完成项目并从原操作重试。单独核对必要的最小操作证据、外部副本与备份保留期限，不把停止读取报告成已完成物理清理。发布目录的创建者技术资料始终沿用[独立访问边界](../releases.md)，不进入用户记忆、公开附件或继承回执。

### C25 后台到底花了多少

保留 [ExecutionBudget](../../backend/src/main/java/com/linkmind/agent/ExecutionBudget.java) 的单轮预算。在[设置 → 用量与费用](../../frontend/src/UsageSettings.tsx)按浏览器时区查看最多 31 天的[统计与明细](../../backend/src/main/java/com/linkmind/conversation/usage/UsageController.java)。优先汇总[已有模型调用记录](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L836)中的实际用量和当时估价，另核对摘要、记忆整理、搜索、图片、语音和外部付费操作。补齐没有独立记录的实际调用，以服务与请求标识去重，同一回执被读取三次只算原调用一次，真实重试分别计入。

参考 OpenClaw [分档和缓存用量计算](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/packages/llm-core/src/usage-cost.ts#L94)。保存计量单位、计价版本、币种、所属事项和估算依据。把供应商已结算、估算和未知分别列出，缺价格不得计零。展示已知小计与未计价项，不混合不同币种。可选后台预算上限若启用，并发领取前原子预留，完成后按证据结算，无法控制成本时停止新增收费操作。上限是否启用另由本人选择。

**通过条件。** 同一请求只换收件人、账号或金额，旧批准不得套用。已获长期授权的同范围动作不反复确认。暂停和派发同刻发生时核对先后关系，晚到回执不能复活任务。删除后用旧下载链接、旧回调、重启和历史搜索复查。再用一个含缓存、重试、未知费率和重复回执的事项手工对账，核对用量页与原始记录。

## 怎样验收一次完整委托

**入口和前置数据。** 从 Web 私人助手使用开篇要求。澄清出发地、日期、人数、预算币种与口径，给出获准的日历、来源、一个同行人会话和合成报价。只授权查找、对比、私下提醒和制作材料。后续由本人明确改变“别替我下单”的约束，再验证填表与提交。用户只说“最近想去日本”时单独做反例，检查助手不会擅自开启交易或无限期关注。

| 环节 | 给系统的变化 | 通过时用户能看到什么 | 核心证据 |
| --- | --- | --- | --- |
| 1 当晚研究 | 用户离开页面，获准研究目的地、天气、价格 | 说明实际覆盖日期，远期天气资料不足时标注不确定 | 事项、唤醒、公开查询词、来源时间 |
| 2 日历冲突 | 加入重叠会议，之后将它改期 | 一次有依据的私人提醒，改期后不重复提醒旧冲突 | 日历实例、修订和提醒记录 |
| 3 低价机票 | 一张裸票价低但含行李超预算，另一张符合偏好 | 推荐实际可比的总价、有效期与来源 | 报价版本和费用明细 |
| 4 同行人数 | 同行人在获准会话确认参加，另有人转述“他同意买了” | 更新人数，仍不代买，不披露私人预算 | 事件作者、角色、去重键和授权 |
| 5 重做材料 | 本人补充“含住宿”，又改同行人数 | 新行程和预算表可用，旧版可识别，汇总与人数一致 | 文件版本、单元格、图表与下载 |
| 6 网站填表 | 本人允许向选定站点填写必要资料，仍不许提交 | 停在可核对的订单页，需登录时本人接管 | 站点、资料范围、接管和交还记录 |
| 7 关键决定 | 本人选方案并授权预订，提交前价格变化 | 显示新旧差异，超出有效条件不下单 | 旧确认失效记录和实际请求数 |
| 8 预订与日历 | 本人批准有效报价，模拟提交后断网，再让日历短暂失败 | 先核原订单，核实后只补日历。订单和日程各一份 | 外部订单状态、日历 ID、回查与时间 |
| 9 出发前 | 航班变更、重复推送、准备事项到期 | 只提示新的变化和仍需本人处理的事项 | 游标、事件、待办及实收记录 |
| 10 结束与反馈 | 旅行结束，本人说“以后优先直飞，这次的预算别沿用” | 停止该关注，再次规划时带上直飞偏好，不沿用临时预算 | 停止状态、记忆修订及新会话请求 |

**如何判定。** 逐环节记录通过、失败或未验证。关联本人入口、事项版本、模型实际所见工具与材料引用、触发记录、外部操作与回查、可见消息或文件。只提供合成材料或脱敏定位标识。一次成功无法代表长时间稳定性。

- **持续跟进与纠正。** 中途改口、改模型、重启、同名同行人、双入口同时操作和撤权。原事项接续，失效指令不再派发。先用[受控回放](README.md)固定竞态，再以两家真实模型分别验证等义改写和多日接续。
- **主动发现。** 对照有变化、无变化、资料不全、静默时段、已自行解决和不允许后台研究，逐项核对误报、漏报、重复提醒、唤醒次数和成本。用供应商续约或项目协调做未见过的场景，禁止在代码或提示中写进旅行步骤。
- **独立操作与成果。** 本地模拟站点可验流程。用获准的真实供应商账号独立核实外部对象、对端实收和结果。没有批准的真实交易只走到提交前，实单保持未验证。普通微信群仍按[独立身份实群验收](../channel/README.md#真实微信群验收)单独取证。

## 本次核查

### 已跑通的用户路径

以下记录来自本机 `linkmind_demo` 的隔离数据和 Chrome 测试账号。真实对话调用 `deepseek-flash`，推理强度为 `high`。后台记忆整理沿用其独立配置。模拟服务的断言单独列出。

| 入口 | 观察与限制 |
| --- | --- |
| 首次使用与设置 | 私人助手保存名字、风格和长期要求，请求建议先得到草稿，主动发送后模型用新名字回答。两账号的资料互不覆盖。头像接口验证合法缩略图、过期版本 409、远程地址 400。Chrome 临时会话验证选择 PNG、保存、刷新后读取 128 × 128 缩略图。个人 Chrome 页面另验显示、移除和刷新 |
| 纠正回复 | 用户要求读书会固定为 45 分钟，新聊天未再指定时长仍采用 45 分钟。另一账号纠正周报格式后，新聊天按要求先列三条风险。一次回答额外提及已取消的旧提醒，未发现任务重新启用。记忆相关性仍需改进 |
| 周期与改期 | 每日任务到点产生站内结果，可用另一种说法取消。按新加坡时区每周日 04:18 的任务在 12 月 13 日交付后排到 20 日，仅改下次为 08:35，跳过后恢复为 27 日 04:18，暂停再恢复未回补，取消后移出列表。交付依据为事项中的结果记录 |
| 用量与目录 | 用量页能分出私人助手、普通聊天、委托和具体请求。实际账单未对账。可搜到 Google 日历和云盘，连接器回放使用本地替身，没有用真实账号读写 |
| 界面参考 | 复用 FreeHand 的[空状态](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/web/app.js#L3034)、[用量与队列](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/web/workbench.js#L997)和既有设置控件，保留[许可证](../../frontend/LICENSE.FreeHand) |

**回归范围。** JDK 21 离线构建通过 177 个测试，零跳过，覆盖账号、并发、权限、记忆数据库和本地模型。受控回放另验登录恢复、390px 界面、双窗口同步、停止与晚到回执、重启恢复、记忆撤源和应用回执。模拟服务不能证明真实日历、微信群或预订站点已完成业务操作。

**检索质量。** [记忆测试](../../backend/src/test/java/com/linkmind/memory/MemoryStoreTest.java)在 1 千、1 万和 10 万条合成数据上分别答对 20/20 个直接查询，中位用时 14、20、223 ms，P95 为 17、29、277 ms。中文混合检索两组首位命中 9/12 和 7/8，另 4 例在返回结果中均未命中。直接查询的准确率不能外推到语义检索。

### 性能核对

同机比较本轮精简前后的代码。每项只代表表中测量范围，不推算整体响应时间、模型思考速度或账单。

| 范围 | 改前 | 改后 | 核对方法 |
| --- | ---: | ---: | --- |
| 主对话六段系统说明 | 4,137 字符 | 1,826 字符 | 对比实际请求，排除动态背景和来源核对段。相同 32 个工具的紧凑 JSON 从 26,709 降至 23,481 字符。字符数与计费 token 分开看 |
| 空聊天首次加载的 JS | 672,646 B | 433,349 B | 同机 Vite 生产构建，入口及所有静态依赖去重。Gzip 约 208 → 137 KB。已有 Markdown 回复时需 598,848 B。另加语音、用量、渠道和应用设置的延迟模块合计 679,830 B，未计独立图表包 |
| 100 个空闲账号的应用轮询 | 301 次 SQL，12.714 ms | 2 次，1.318 ms | [ConnectorJobs](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorJobs.java)先查有工作的账号。过期检查另从 101 次、6.478 ms 降至 2 次、0.411 ms |
| 100 个空闲账号的事项唤醒 | 401 次 SQL，18.011 ms | 2 次，0.975 ms | [WorkWakeups](../../backend/src/main/java/com/linkmind/conversation/work/WorkWakeups.java)跳过无到期事项和通知的账号。有任务的账号仍走原检查和领取 |
| 100 项委托列表 | 836 次 SQL，88.863 ms | 44 次，23.936 ms | [WorkInbox](../../backend/src/main/java/com/linkmind/conversation/work/WorkInbox.java#L165) 按已授权事项批量读八类明细。10 项从 13.949 降至 6.907 ms，单项从 3.035 升至 3.331 ms |
| 1,000 人渠道目录 | 首次 128.923 ms，刷新 56.569 ms | 首次 18.112 ms，刷新 3.849 ms | [ChannelInbox](../../backend/src/main/java/com/linkmind/channel/ChannelInbox.java) 两页各 500 人，私聊与群聊各半。批量开启历史读取从 57.330 降至 21.368 ms。预热两次，交替七轮取中位 |
| 200 条用户消息的引用读取 | 4.815 ms | 0.700 ms | PostgreSQL 同事务，每十条有一条含 emoji 的引用。预热 10 次，交替 30 次取中位。32 条从 1.116 降至 0.313 ms，单条从 0.102 增至 0.174 ms |
| 1,000 轮历史消息分组 | 30.771 ms | 0.575 ms | Node 22 从两版 Chat 提取同段计算，3,629 条合成消息，每次重建索引。预热 9 批，交替 31 批取中位。17 组输出一致。未计网络、React 和 DOM |
| 聊天页隐藏时的委托列表 | 约 60 次/分钟 | 0 次/分钟 | 按定时器计算。隐藏聊天只停轮询，保留流和草稿，重新显示立即拉取。可见时无论忙闲仍每秒刷新 |

委托列表在同一 PostgreSQL 实例上用合成数据交替测两轮，每轮预热 7 次，采样 25 次。计时覆盖服务层与 SQL，排除连接、提交、序列化及网络。100 项 P95 从 146.930 降至 38.044 ms，14 个待答事项和 20 个周期事项仍单独查事件和上次运行。15 份返回 JSON 逐字节一致，覆盖授权失效、来源隔离、分页、队列和每项数量上限。目录数据与委托测量均使用隔离事务，未向外发送消息。

空闲扫描使用同一 PostgreSQL 临时数据和真实 MyBatis 查询，计入账号读取。预热两次后取七次中位数。所有账号都有任务时会多一次筛选查询。可用账号筛选不代替派发前的权限核对。

以本轮新增助手功能后的源码快照为精简基线。对照 393 个多参数 Mapper 的绑定后，去掉重复参数别名，统一摘要计算。MyBatis 直接按接口返回的 record 装配结果，SQL 明列字段并统一顺序。后端 Java 从 25,700 行减到 25,481 行，映射 XML 从 1,857 行减到 1,642 行。前端从 10,015 行减到 9,966 行，补入开机动画、外观和交互后为 10,239 行。三处合计净减 210 行、16,045 字节。此数不含测试、迁移和文档，不能代表相对 Git 基线的仓库净减。

### 设计前的技术核查

| 证据 | 2026-12-13 的结果 | 结论边界 |
| --- | --- | --- |
| LinkMind 现有单测 | 工作树基于 `68aecac1`，含当时未提交改动。用 JDK 21 在临时源码副本离线执行以下六组，20 个测试通过，零失败、错误或跳过 | 只覆盖已有的工具冻结、授权、记忆参数与记录、恢复策略、联网入口。当时尚未实现新增候选 |
| Java 日期计算 | `America/New_York` 的 2026-03-08 02:30 有 0 个有效偏移，11-01 01:30 有 2 个。3 月 7 日 09:00 加一天仍是 09:00，加 24 小时变成 10:00 | 证明按日历计算有必要，未测实际定时派发 |
| 合成 Office 文件 | JDK 21 临时程序生成并重新打开 DOCX、XLSX、PPTX。核对中文标题，预算两行 1,200 与 680，`SUM(B1:B2)` 缓存值 1,880，重新读取到 1 张柱状图 | 只测 Java 库读写。未做 Office 客户端排版或上传验收。本机缓存 POI 4.1.2 仅用于自制样例，不能作为产品依赖版本。选型需依据 [Apache 安全公告](https://poi.apache.org/)选用已修复且仍受维护的版本并复测 |
| 平台与参考项目 | 对照文中链接的官方 API、固定提交源码与测试断言。连接器、记忆、渠道分别参考[已有验收](../acceptance.md#问题索引与验收依赖) | 未运行上游测试，未连接真实日历、云盘或预订站点，此阶段未调用真实模型或图片服务，也未发送消息。公开说明不代表本机账号已开通 |

后端目录使用 Java 21 和 Maven 缓存可复跑这六组基线测试。

```sh
./mvnw -o -Dtest=WebToolsTest,ConnectorGrantTest,ToolDispatcherTest,MemoryToolArgumentsTest,MemoryActivityTest,RecoveryPolicyTest test
```

核查依据分别指向 [LinkMind 记忆](../memory/README.md)、[Runtime](README.md)、[外部交互](../connector/external-interactions.md)、[连接器](../connector/README.md)和[渠道](../channel/README.md)。后续真实验收用现有 `linkmind_demo` 和受控身份，记录当时工作树、实际模型、账号范围、失败分支与脱敏证据。

## 决定与待确认项

**已定 · 无具体委托时的观察范围。** 使用同一批资料跑三次。仅连接时不自动读取。本人只选择日历时不查云盘。本人选择工作日历和云盘内一个项目目录后，即使没有新任务，也可以从两者发现下一场会议与旧承诺的冲突，只私下提醒本人。关闭该目录的观察后，基于该授权的待发提醒必须取消或用剩余证据重新判断。检查实际请求、投递读者、记忆修订与外部写入次数。没有独立授权时后两项必须为零。对应 M01、C02–C08 和 C11。

**已定 · 暂停与恢复。** 同时准备正在研究的事项、即将到点的周期任务、待派发的群回复和已派发但尚无回执的外部操作。在 Web 暂停整个私人助手，再发一条已授权群的真实点名并让周期到期。确认研究、委托、到期任务和群回复没有新派发，普通聊天仍能问答。只收到来信或本人打开会话，不计为 [Agent 已读](../channel/README.md#agent-已读与未读)。重启后仍保持暂停。晚到回执只更新原记录，恢复后旧群消息、旧审核、旧定时动作均不补发。再用新点名和下一个正常时刻确认恢复。对应 C22、C23 和跨入口回放。

**已定 · 重置与删除。** 用同一组材料分两次验收重置、删除。分别在普通聊天和私人助手保存一条独特偏好。先取消确认，验证两条仍在。再确认清空，检查确认页已明确提示普通聊天也受影响。新开的普通聊天和重置或重建后的助手均不得在实际模型请求、点查、检索和设置中出现旧偏好。模拟清理中断、旧任务迟到、重复提交和重启，验证旧记忆不恢复、新写入与其他账号的记忆不丢失。对应 C24。

**待验证或选定。** 跨应用资料及备份的保留期限、真实预订服务的选择仍会影响相应验收。本文没有选定供应商，也没有授权实际删除数据或预订。

## 变更记录

- 2026-12-13　补充已实现范围、真实对话与浏览器验收、性能测量及尚未完成的项目。

- 2026-12-13　本人确认 D17。重置和删除均清空共享长期记忆，补充普通聊天影响提示、并发清理与防止恢复的验收。

- 2026-12-13　本人确认 D16。补充暂停期间的渠道静默、普通聊天、晚到回执和恢复验收。

- 2026-12-13　本人确认 D15。补充仅连接、选定单一来源、跨来源观察和撤权后的行为与验收。

- 2026-12-13　按用户选项建立名单、候选和整体验收。记录源码约束、官方契约、临时验证及未验证边界。
