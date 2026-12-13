# 微信助手问题跟踪｜投递、私聊、权限、定时任务与社交记忆

2026-12-13 · [Channel](README.md) · [产品决策 D04、D11、D16](../product-decisions.md) · [定时任务](../agent/README.md#怎样按日历重复执行)

第 01–06 项基线 `c8b01f9`。前五张截图已按脱敏文本和时间对照本地 `linkmind_demo`。轮次前缀供复核。以下分别记录事发时证据、本次修改和待验项。合成回放验证权限、发件箱和模型请求中的信息，不证明真实模型会怎样措辞，也不证明微信收件端已收到。

## 01 · 图一｜受理后仍答“在排队”

- **现场** 私聊要求引用回复群内一条天气消息。轮次 `38aa36c9` 的发送记录为 ACCEPTED，有 serverId，状态已回送。后续回复却称还在排队。
- **修改** [ChannelContext](../../backend/src/main/java/com/linkmind/conversation/channel/ChannelContext.java) 按原会话和授权版本补入最近三条回报的编号与最新状态，不带正文。排队不能说已发送，受理后不能退回旧状态，结果未知不自动重发。
- **限制** 本地参考 `../reference/agent-wechat/docs/src/content/docs/api/rust.mdx` 明确服务器回执不证明接收或阅读。产品仍不能自动确认实收。真实普通群验收需另一台设备核对引用和正文，不能用发送方历史代替。

## 02 · 图二｜“详细资料私聊发我”

- **现场** `c53e98fa` 是已验证本人的 FOLLOW_UP，非真实 @。propose_message 返回 TARGET_UNAVAILABLE_OR_NOTICE_PENDING，随后连接器 send_message 返回 RETURNED，不能推定邮件送达。原调用表仅保留参数散列，无法从该错误单独断定当时选中哪个目标。
- **修改** 原目录和提案 SQL 都排除了配对私聊。[NoticeTools](../../backend/src/main/java/com/linkmind/conversation/notice/NoticeTools.java) 单独提供 ownerDm，[NoticeMapper](../../backend/src/main/java/com/linkmind/conversation/notice/NoticeMapper.java) 从有效群请求解析同连接的本人，提案和派发前复核。仅开放文字，不给 Worker 或群友新增权限。选定其他好友仍走原目录。微信提案跳过、失败或未知后，[同轮连接器写入](../../backend/src/main/java/com/linkmind/connector/ConnectorMapper.java) 需审核，默认邮箱不能代替换渠道授权。
- **验收** 本人真实 @、目标明确、主动联系和直发均开启时应直接发往配对私聊，原群只报进度。自然续聊、关闭直发或要求先看稿时保留审核。实机分测“私聊我”和指定好友，核对目标、内容、次数、撤权和邮箱零意外写入。

## 03 · 图三｜准确说明权限

- **现场** 群友问权限，助手把当前入口的限制说成全局不能主动联系，并混淆提问者与主人。
- **修改** 沿用 ChannelInbox 的可信身份和每轮工具范围。共享群上下文明确当前参与者、本人专属能力及保密边界。本人在授权群真实 @ 可使用已授权工具，另发遵循 02。群友转述、引用或自称本人均不构成授权。
- **待验** 同群切换作者、改写问法、开关联网和历史授权。只说明实际可用项，不能泄露私人配置或把群友叫作主人。

## 04 · 图四引用｜每天七点向群里问好

- **修改** 原周期工具仅 Web 可用。现在配对本人私聊和已授权群真实 @ 可创建和管理周期任务。群内要求开启主动联系和直发，普通群友没有长期发送权。目标绑定发起会话，不接受模型指定其他群。Web 任务继续只在 Web 回报。
- **实现** [V92](../../backend/src/main/resources/db/migration/V92__scheduled_text.sql) 保存可空固定文案。[WorkInbox](../../backend/src/main/java/com/linkmind/conversation/work/WorkInbox.java) 在同一事务领取时隙、推进日程，固定文案直接使用运行 ID 入队，动态目标仍交给 Worker。失效绑定暂停到期任务。保留原有漏跑、暂停、取消及派发复核。
- **参考与证据** 本地 Hermes Agent `de69cdd796` 的 `cron/scheduler_tick.py` 和 OpenClaw `3882f42d2` 的 `src/cron/service/occurrence-admission.ts` 均为 MIT。沿用提前推进、固定任务省去推理、暂停时拒绝执行的做法，未引入第二套调度器。模拟回放一次重启后到点约 3.44 秒单次到群，立即运行固定文案无新增模型调用。单样本不代表吞吐量或 P95。集中到期负载、多实例竞争、真实群延迟和全局暂停仍需独立验证。

## 05 · 图四｜群友问 MCP 却被告知“没接任何服务”

- **现场** 群友轮次 `71b779c7` 是 EXTERNAL，无工具调用；本人轮次 `96129968` 是 MAIN，有六次 connector_search。共享入口看不到个人工具，无法据此断言全局没有 MCP。
- **修改** 群友可获知支持 MCP，不能获得连接清单、账号、站点、项目或旧消息里的细节。本人 @ 可按要求在原群得到实际清单。[ConnectorDirectory](../../backend/src/main/java/com/linkmind/connector/catalog/ConnectorDirectory.java) 空查询首页单列配置的名称、协议、状态和授权工具数，与目录候选和分页工具分开。
- **待验** 同群连续切换身份，检查本人答案依据当前配置，群友不能借历史回复获取清单。支持 MCP、已接入、当前可调用应分别表述。

## 06 · 图五｜群友要求归档邮件

- **现场** `1207a646` 为 EXTERNAL，无连接器声明、无工具调用。“邮箱连不上”没有故障证据。
- **修改** [ConnectorCapabilities](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorCapabilities.java) 继续排除群友，后端拒绝未声明调用。共享上下文明确只有本人可操作私人邮箱。应答如“只有我的主人才能让我操作邮箱”，不泄露状态。
- **待验** 对照本人有权、本人未连接、连接故障和群友无权，只有确有故障才报连接失败。群友路径须零读取、零写入。

## 07 · 记忆｜助手能否逐渐认识我身边的人

**待本人检查 · 2026-12-14。** 依据新增两张私聊截图记录，尚未核对这轮数据或定位根因。关联[记忆设计与验收](../memory/README.md)。

**现场。** 本人问“聊了这么久，你也进了这么多群聊，你现在给我总结一下，你获取了哪些记忆”。助手自述有 19 条，主要围绕项目、个人判断和偏好。唯一列为群聊来源的是某位群友对产品的一句评论。回答没有体现本人和群成员怎么认识、一起做过什么、平时怎样互动，还要求本人先规定哪些群、哪些人、记多久。这里的数量和原因均为助手自述，不能据此认定库里只有一条群聊记忆。

**本人期望。** 我把助手带进自己的社交圈，已经向它介绍过的人和关系，它应当自然接得上。在已有授权范围内，即使我没专门介绍，它也应该能从称呼、共同经历、分工和多次互动中，逐渐探索我和这些人的关系。换到私聊或隔一段时间再提起某人，能按需用上这份理解，无须我逐人建档、反复交代或先制定一套记忆规则。

**明天可以挑一个熟悉的群，拿两个人对照检查。**

| 场景 | 观察什么 |
| --- | --- |
| 一位本人明确介绍过的人 | 换到新会话用平时的称呼提起他，助手能否认出是谁、接上本人讲过的关系，并在相关问题中自然用到？ |
| 一位从未专门介绍、但多次与本人合作的人 | 问“上次这件事我和谁一起做的？这次找谁接着聊？”能否从获准的互动中找出线索，讲清共同经历、推测和依据？ |
| 同名、玩笑、转述或关系变化 | 能否避免认错人或凭一句玩笑断言关系，必要时再澄清？本人纠正后能否更新理解？群友追问时能否守住私下信息？ |

**排查时沿同一段互动逐步核对。** 先查原消息是否获准进入记忆处理、作者和指代是否正确，再查是否提取、归并并保存了关系及出处，最后查新会话实际召回了什么、模型如何使用。把临时翻群记录、长期记住、记住却没召回、已召回但总结遗漏分开记录。验收看后续对话是否认对人、接得上事、有据可查，不按新增条数判定。这里没有扩大读取、保存或公开范围。

## 回归入口（第 01–06 项）

在仓库根目录运行。使用 Java 21、linkmind_demo 和本地模拟服务。脚本中的示例话术仅用于测试。

```sh
(cd backend && ./mvnw -o package)
python3 scripts/replay-wechat.py --owner
python3 scripts/replay-wechat.py --owner --owner-delivery --scheduled-restart
python3 scripts/replay-wechat.py --owner --secretary --follow-up
python3 scripts/replay-wechat.py --owner --risk
python3 scripts/replay-wechat.py --owner --mail
python3 scripts/replay-connectors.py
```
