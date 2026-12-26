# 在原对话里安排和跟进

> “收到回信就整理给我。周五中午还没收到，也帮我拟一份草稿。别替我发出去。”

用户在原对话交代一次，后续仍在这里改口。一个事项可以同时等事件和时间。收到消息只证明出现了一份材料。没有覆盖到周五中午的收件记录时，不能据此断言没有回复。允许拟稿只产生私人结果，联系对方需要独立的目标和授权。

[对话与交付](README.md) · [活动与原会话](../frontend/README.md) · [架构](../backend-architecture.md#持续助手与事项-worker) · [验证边界](#怎样复验)

## 决策依据

2026-12-26 以同一可撤回委托为试题，按事务一致性、故障恢复、资料暴露面、前台延迟和生命周期复杂度比较。开发工时未计入。选用 **PostgreSQL 内的持久等待和提交，加 Java 单一 Agent 循环**。模型判断目的、语义、证据是否足够、下一步和是否需要打扰。程序检查日期、身份、授权版本、操作、额度和收据。

| 候选 | 有效能力 | 对本产品的约束 |
| --- | --- | --- |
| [Temporal Java](https://docs.temporal.io/develop/java/workflows/schedules) | 信号、定时等待、取消、重放和跨服务补偿 | 提交授权和启动或通知工作流仍需出箱与对账。长期保留历史要处理版本、清理和材料最小化。[Schedule 暂停与补偿](https://docs.temporal.io/schedule)不能决定旧动作今天能否发送 |
| [Restate Java](https://docs.restate.dev/develop/java/durable-timers) | 按键串行、信号、持久调用和计时器 | 服务日志与本地权限跨提交。长睡眠会约束部署回收。SDK 与 [Server 许可](https://github.com/restatedev/restate/blob/v1.8.2/LICENSE)分开核对 |
| [Quartz JDBC](https://www.quartz-scheduler.org/documentation/quartz-2.5.x/configuration/ConfigJDBCJobStoreClustering.html) | 持久 Trigger、失火和故障转移 | 还要维护事件、请示与用户改口的裁决，以及执行和交付证据 |
| [PostgreSQL](https://www.postgresql.org/docs/18/sql-select.html#SQL-FOR-UPDATE-SHARE) | 短事务、唯一键、条件更新和已有队列 | 来源校验、实例消费、推进、有效输入或交付可以一起提交。需自行验证公平、故障恢复和尾延迟。只在领取队列时跳过竞争行 |

**独立反证。** 在 4098c309 上，评审使用 Temporal Java 1.42.0 测试环境、Restate Java 2.9.3 与本机 Server 1.8.2、Quartz JDBC 2.5.2 和 PostgreSQL 18，给同一个合成接收方注入“已提交但响应丢失”。四组不做接收侧防重时都能得到 2 次效果。按稳定动作 ID 唯一时均为 1 次。无幂等能力且不重发时各派发 1 次，本地只能记 UNKNOWN。判断已完成、派发前失权时均为 0 次。派发后撤回保留晚到 ACCEPTED。它验证了业务约束，不能推导四种引擎的默认重试设置相同。若未来需要跨多个独立持久化服务重放并补偿任意步骤，应重评 Temporal。不能借此在本地新造流程解释器。

**公开行为与源码。** [Dots](https://developers.openai.com/training/walkthroughs/dots/work-and-codex)只提供交互参照。核查了 [OpenClaw 文档](https://docs.openclaw.ai/automation/cron-jobs)与[发生实例](https://github.com/openclaw/openclaw/blob/9aba60e8a9270512da3d6fbc01eb69913f2537fa/src/cron/scheduled-occurrence.ts)、[Hermes 文档](https://hermesagent.com/docs/user-guide/features/cron)与[计划位置](https://github.com/NousResearch/hermes-agent/blob/fa0f875fe45618a224f0d054f6bc36d11fd7a989/cron/occurrences.py)、[DSH 委托原型](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/assignments.ts)和 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness/blob/e018ed8b99eca2bef24dcd5299146e4e9ab002c4/packages/util/time/src/cron.ts)。本地四份快照分别为 3882f42d2、de69cdd796、8c32a9d、da0d984253。四个上游按其 MIT 声明参考，仅借鉴实例身份、等待与交付分离，不复制实现。上游对“已进入会话”的认定无法证明外部接收方已处理。

## 实际数据与权限边界

| 事实 | 记录与使用 |
| --- | --- |
| 用户交代的事 | delegated_work 绑定本人、原会话、授权消息、助手代次和 Worker。Web 修改时显式选择的 [事项引用](../../backend/src/main/java/com/linkmind/conversation/work/WorkReferences.java)另存 ID 和版本。原话不含系统伪造的说明。指向过期时拒绝替代 |
| 触发与实例 | [V136](../../backend/src/main/resources/db/migration/V136__automation_calendar.sql)为时间集合保留一个 next_at。每个计划位置只允许一个非手动实例。RUN 以操作 ID 防重复，保留原时刻。一次自主跟进使用 work_alarm，等待时不占线程 |
| 事件与轮询 | [V137](../../backend/src/main/resources/db/migration/V137__work_trigger_scope.sql)按已选择的会话、账号、连接版本或具体只读工具和参数绑定。多事项可独立消费同一来信。仅订阅后续来信不授权历史。没有推送时可在同一事项上加时间规则核查获准来源。支持范围取决于实际连接器，不假设每个平台都能回补 |
| 证据与判断 | [complete_work_check](../../backend/src/main/java/com/linkmind/conversation/work/WorkCheck.java)分别记录覆盖、条件、依据、私有比较笔记和是否已通知。完整、部分、失败、无权限分开。只有完整检查可确认满足或解除。变化通知在已通知的持续命中时静默，未知不清空此前状态，明确解除后再满足可重报。核查事件与已验证作者的对应关系。确认语义交给模型，身份、来源版本和事件归属由服务端校验 |
| 结果和外发 | [V138](../../backend/src/main/resources/db/migration/V138__work_references_and_delivery.sql)保留事件关联和静默后复核版本。固定正文免模型。动态检查遵守范围和预算。用户明确选中的已有交互结果在原 Web 事项里复核后才展示，不能凭 Worker 给出的 ID 导入其他材料。渠道结果还需核对出箱状态，接受、失败、未知和撤回分别记录 |
| 取消与恢复 | STOP 停当前检查，PAUSE_TRIGGER 暂停日程，PAUSE 暂停整事，CANCEL 结束委托。全局暂停沿用助手代次，普通聊天保留。恢复不补发暂停期指令。当前授权优先于历史记录。进入不可撤回边界的外部操作仅结算真实回执 |

[WorkInbox](../../backend/src/main/java/com/linkmind/conversation/work/WorkInbox.java)按 MAIN、原对话、Worker 的次序加锁。重新读取版本、来源和目标，在同一事务消费、推进、登记输入或固定结果。[TurnQueue](../../backend/src/main/java/com/linkmind/conversation/turn/TurnQueue.java)对持久轮次领取、续租和处理失联。唯一轮次 ID、执行者、租约有效期和运行状态共同隔离迟到写入。模型和网络调用在事务外运行。丢失信号仍可从数据库队列领取。费用未知时按预算规则中止，不能承诺物理请求恰好一次。

## 一次改口后的证据

时间规则、内容与来源各自保留依据。单次移动和跳过仍依赖原日程，完整替换才移除旧时间规则的依赖。撤回材料后，改时间不能重新许可原文，换正文也不能继续用失效的时间。仅限没有额外来源、目标、夜间限制或研究授权的本地私人固定提醒，可以保留同一事项 ID，在用户重新指定正文和完整时间后复原。其余受影响的授权需要重新建立。旧标题不自动复原。原已送达记录仍保留，失去读取依据的文本不再作为新报告或历史工具回执呈现。

事项摘要不直接暴露带记忆依赖的标题或待答问题正文。模型可通过 read_work 获取受当前版本和来源约束的材料。已排队的输入、已生成的报告与实际派发各有复核。相同来信可以推进多项工作，两个事项向同一目标发出同一份具体材料时，以入站事件、受众、目标账号和实际载荷判重。平台回执或语音核查时间不改变原动作。不同版本的通知文案不会仅因语义相似而被程序合并。任意第三方业务操作仍需要接收端支持稳定幂等键。

## 授权撤回与历史读取

独立验收在 c7f60f6 的两个反例说明，运行时的授权检查不足以约束网页端历史读取，模型声称满足条件也不足以证明相关人已经参与。以下约束分别在读取、提交和派发时生效。

[历史披露](../../backend/src/main/resources/db/migration/V139__work_disclosure.sql)按事件原始连接、账号、授权版本、会话和来源修订复核。每项订阅有独立的 history_id，在暂停或结束轮换回复权限时保留。删除再订阅会取得新的 ID，重新连接会取得新的连接版本。迁移前的投递只按确实仍匹配的订阅回填。历史上已轮换且无法证明关联的记录保留审计，保守隐藏依赖内容。不要给新订阅补签旧事件。

| 读取位置 | 内容边界 |
| --- | --- |
| 事项、原对话卡片、活动列表 | 核验本次报告所在轮次、该轮证据、由模型直接或通过摘要读取过的来源。撤回后隐藏相关正文、交互结果链接、问题、草稿、推理、队列和工具材料，保留运行及实际交付状态。改期本身不会撤回已经合法交付的历史报告 |
| 活动记录与通知 | 失效来件和结果仅显示受限提示及审计状态。来源和目标权限分别检查。受限的派发正文、回执详情不作为重发依据 |
| 会话、单轮、搜索、引用和事件流 | 失效的 read_work 快照不再作为输入或工具回执。沿记录的工具输入、模型消息、摘要、引用和分支查找依赖的回答。事件回放保留连续游标，清空被限制的增量。用户自行输入的内容保留 |
| 仍有独立权限的资料 | 其他事项、与被撤回来源无关的交付、当前有效的本人已发布记忆仍按各自权限读取。隐藏报告不会删除用户独立选中的原结果。无法拆分用途的旧回执整体失效，应重新读取 |

按同一语句的数据库快照逐项计算不可见轮次。列表按事项物化授权结果，在权限过滤后才取最近三十份可见交付。不会跨请求缓存一次成功校验。原对话及活动面板在下一轮有效读取、切回前台或恢复联网时重新核对。撤权不是远程擦除，用户或平台已收到的副本不在服务端控制之内。

## 成员条件与截止提醒

[确认约束](../../backend/src/main/resources/db/migration/V140__work_confirmations.sql)只适用于显式登记的条件。模型在用户委托范围内登记 scope.confirmations，每位成员使用当前轮次发现的会话 ID 和明确的稳定成员 ID，不允许按昵称猜人。指定多位时要求全员。用户没有指定成员的委托保留原用途，不从正文提取姓名或强加审批。

- 每轮检查带服务端给出的日程 revision、确认 instance 及事件和发件人成对的 basis。程序验证来源、身份、版本、当前轮次、发生时间和实收证据。推断回复的语义由模型完成。真实作者可能发来拒绝意见，服务端只验证证据归属，不能凭身份断定同意。
- 日历与手动检查可以一起推进同一个未完成条件。改期、目标修订或一轮确认成立后，旧证据不能再履行新责任。迟到且不能证明发生在新边界之后的记录不能作新的确认。单条事件可用于两项各自授权的事项，同一事项内不可重复消费同一确认。
- 仅依靠渠道事件的委托即使兼有日历检查点，正向命中或完成仍要求当前有效事件。纯轮询、没有变化和覆盖不足的记录可以没有事件。普通报告、交接、提问等工具不能替代明确的成员条件。
- 明确请求的 remindIfMissing 只在当前版本按时到达的截止点、本人网页、直接会话或完整群聊范围下，核对原始来信记录后生成带说明的私人提醒或草稿。手动检查、错过的时点、部分覆盖或仅凭模型漏列证据均不能触发。它不代表已收齐、对方确定没有回复或允许向外发送。确认责任继续等待。

改期后的 Worker 按有效时区、次数、例外和实际检查点工作。界面把当前计划和最初委托分开呈现。原对话仍是用户修改委托的地方。

## 唤醒与错过的时刻

启动检查覆盖仅有自主闹钟的旧工作区。写入日程和排队完成后，通过进程内事务提交通知唤醒。丢失通知或跨节点写入时，队列约每 1.5 秒回扫，时间索引和维护约每 2 秒回扫。领取不会在网络往返期间锁住事项。并发上限 8 个执行位，后台最多占 7 个。同一用户在一页中每轮最多取 8 项，批次总数最多 24。空闲时不发模型请求，不为每个用户运行定时器。

固定提醒、过期外发和普通唤醒沿用两分钟准点窗口。超时记录 MISSED，不能把过时内容重新派发。明确授权的私人只读观察可以把遗漏合并成一次 RECHECK，重新读取当前状态并检查预算、来源、目标、有效期和版本。全局暂停或用户主动暂停的时刻不参与补查。免打扰结束前不保存待发的动态正文。结束时新开一次核查，已经另约的自主跟进仍保留。同一时刻的两个唤醒合并。按完整、部分、失败、无权记录各次覆盖。高频动态任务受每分钟的最短间隔、每日限量和失败退避约束。

[发现与锁基准](automation-wakeup-benchmark.md)和[端到端回放](automation-performance.md)分别报告队列、用户等待、内存和受控模型调用。查找候选的 SQL 耗时不能直接推断网页收到提醒的时间。

## 日期的含义

[日历适配](../../backend/src/main/java/com/linkmind/conversation/work/CalendarTrigger.java)使用 [iCal4j 4.5.2](https://github.com/ical4j/ical4j/blob/ical4j-4.5.2/src/main/java/net/fortuna/ical4j/model/Recur.java)（BSD 3-Clause）按本地时间生成 [RFC 5545 子集](https://www.rfc-editor.org/rfc/rfc5545.html#section-3.3.10)。支持同一时区最多八个单次或重复起点。秒、分、时为实际间隔，固定提醒至少 10 秒，模型检查至少 60 秒。日、周、月、年按当地墙钟，季度用每三个月。可指定星期、月日、月份、位置、次数或含端点的截止日期。每条规则最多排除 64 个当地日期，排除项不延长次数。没有法定假日数据时只能按指定日期和星期执行。

以纽约 2026 年为例。3 月 8 日没有 02:30。旧规则顺延至 03:00，直接对带区时间调用 iCal4j 会得到 03:30，新规则跳过生成的无效时刻且不扣次数。手输不存在的当地时刻要先纠正。11 月 1 日 01:30 出现两次，默认取首个，显式偏移可指定另一次。旧规则用 day_mask 保留原解释。单次调整按原计划位置记录，跨日后仍保留系列锚点，不能在同一时刻重复触发。断电期间本机无法准点投递。

## 怎样复验

参见[隔离启动命令、证据和未验证项](automation-verification.md)。

仅使用独立的回环 PostgreSQL 实例、空 schema 和合成身份。为 psql 和 JDBC 指定同一 search_path，禁止对日常账号所在实例运行。测试会停止并重启自己的临时后端。受控模型只验证工具、状态和平台协议，语义泛化需要单独证据。

- 在 backend 使用 Java 21 执行 ./mvnw verify，数据库及并发组需显式开启对应测试环境变量。日历、Worker、授权、回执和重启测试分组查阅实际跳过数。
- 在 frontend 安装锁定依赖，运行 npm run build。在根目录用 LINKMIND_REPLAY_PART=automation ./scripts/run-conversation-replay.sh --delivery，复查真正的主输入、跨模型协议改口、撤回、身份隔离、冷启动和条件变化。
- 用 node scripts/replay-automation-ui.mjs 检查多宽度、深色、键盘、断网和迟到响应。通过 python3 scripts/replay-wechat.py --isolated --owner --owner-delivery --scheduled-restart 检查模拟微信在没有登录时的原目标投递。均不得连接真实用户数据。

验收时对照真实行、模型请求次数、已核验的接收结果和界面。单见“已处理”的回复不能证明任务存在。长期跨日运行、真实外部服务以及多个独立版本在同一数据库升级后的行为都要分别标记证据。
