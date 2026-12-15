# 微信助手问题跟踪｜投递、私聊、权限与定时任务

2026-12-14 更新 · [Channel](README.md) · [产品决策 D04、D11、D16](../product-decisions.md) · [定时任务](../agent/README.md#怎样按日历重复执行)

第 01–06 项基线 `c8b01f9`。前五张截图已按脱敏文本和时间对照本地 `linkmind_demo`。轮次前缀供复核。以下分别记录事发时证据、本次修改和待验项。合成回放验证权限、发件箱和模型请求中的信息，不证明真实模型会怎样措辞，也不证明微信收件端已收到。

## 修复进度

| 编号 | 状态 | 具体改动 |
| --- | --- | --- |
| 01 | **部分修复** | 追问时补入同一会话的最新回执。微信仍无法确认对方实收或已读。 |
| 02 | **已修复** | 后端按配对关系提供本人私聊目标。微信提案未成功后，同轮连接器写入需要审核。 |
| 03 | **已修复权限上下文** | 向模型区分当前发言者可用的能力和仅本人可用的能力。 |
| 04 | **已实现** | 渠道周期任务绑定发起会话，固定文案到点直接入队。 |
| 05 | **已修复清单与可见范围** | 本人能查实际连接清单，群友只能了解 MCP 能力。 |
| 06 | **已修复权限说明** | 保留后端调用限制，向模型明确邮箱操作仅限本人，避免误报连接故障。 |

代码与回放记录见 [私聊、回执及权限](https://github.com/Terrence129/LinkMind/commit/9452098)、[周期任务](https://github.com/Terrence129/LinkMind/commit/04ada35) 和 [微信回归脚本](https://github.com/Terrence129/LinkMind/commit/41430c1)。以下回放结果来自 12 月 13 日，真实模型措辞和普通微信群仍待验收。

## 01 · 图一｜受理后仍答“在排队”

- **现场** 私聊要求引用回复群内一条天气消息。轮次 `38aa36c9` 的发送记录为 ACCEPTED，有 serverId，状态已回送。后续回复却称还在排队。
- **修复方式** [ChannelContext](../../backend/src/main/java/com/linkmind/conversation/channel/ChannelContext.java) 按原会话和授权版本补入最近三条回报的编号与最新状态，不带正文。排队不能说已发送，受理后不能退回旧状态，结果未知不自动重发。
- **回放通过** 模拟端受理私聊后，原群追问的模型请求中已包含最新 ACCEPTED 状态。
- **限制** 本地参考 `../reference/channels/agent-wechat/docs/src/content/docs/api/rust.mdx` 明确服务器回执不证明接收或阅读。产品仍不能自动确认实收。真实普通群验收需另一台设备核对引用和正文，不能用发送方历史代替。

## 02 · 图二｜“详细资料私聊发我”

- **现场** `c53e98fa` 是已验证本人的 FOLLOW_UP，非真实 @。propose_message 返回 TARGET_UNAVAILABLE_OR_NOTICE_PENDING，随后连接器 send_message 返回 RETURNED，不能推定邮件送达。原调用表仅保留参数散列，无法从该错误单独断定当时选中哪个目标。
- **修复方式** 原目录和提案 SQL 都排除了配对私聊。[NoticeTools](../../backend/src/main/java/com/linkmind/conversation/notice/NoticeTools.java) 单独提供 ownerDm，[NoticeMapper](../../backend/src/main/java/com/linkmind/conversation/notice/NoticeMapper.java) 从有效群请求解析同连接的本人，提案和派发前复核。仅开放文字，不给 Worker 或群友新增权限。选定其他好友仍走原目录。微信提案跳过、失败或未知后，[同轮连接器写入](../../backend/src/main/java/com/linkmind/connector/ConnectorMapper.java) 需审核，默认邮箱不能代替换渠道授权。
- **回放通过** 本人点名后，模拟端仅在配对私聊收到一次正文。原生引用和自然追问各直发一次，原群只收到进度和结果。已修复进度答复清理引用原文后回执复核失败的问题，后续按引用摘要复核。模拟微信提案跳过后，连接器未自动发信。
- **验收** 本人点名、原生引用或有效自然追问，目标明确、主动联系和直发均开启时应直接发往配对私聊，原群只报进度。关闭直发或要求先看稿时保留审核。实机分测“私聊我”和指定好友，核对目标、内容、次数、撤权和邮箱零意外写入。

## 03 · 图三｜准确说明权限

- **现场** 群友问权限，助手把当前入口的限制说成全局不能主动联系，并混淆提问者与主人。
- **修复方式** 沿用 ChannelInbox 的可信身份和每轮工具范围。共享群上下文明确当前参与者、本人专属能力及保密边界。本人在授权群真实 @ 可使用已授权工具，另发遵循 02。群友转述、引用或自称本人均不构成授权。
- **回放通过** 已验证未授权群、普通群友和冒用本人身份的请求均未获得个人工具。
- **待验** 同群切换作者、改写问法、开关联网和历史授权。只说明实际可用项，不能泄露私人配置或把群友叫作主人。

## 04 · 图四引用｜每天七点向群里问好

- **功能范围** 原周期工具仅 Web 可用。现在配对本人私聊和已授权群真实 @ 可创建和管理周期任务。群内要求开启主动联系和直发，普通群友没有长期发送权。目标绑定发起会话，不接受模型指定其他群。Web 任务继续只在 Web 回报。
- **实现** [V92](../../backend/src/main/resources/db/migration/V92__scheduled_text.sql) 保存可空固定文案。[WorkInbox](../../backend/src/main/java/com/linkmind/conversation/work/WorkInbox.java) 在同一事务领取时隙、推进日程，固定文案直接使用运行 ID 入队，动态目标仍交给 Worker。失效绑定暂停到期任务。保留原有漏跑、暂停、取消及派发复核。
- **回放通过** 模拟群已验证创建、暂停、恢复、立即运行、重启后按时投递和取消。
- **参考与证据** 本地 Hermes Agent `de69cdd796` 的 `cron/scheduler_tick.py` 和 OpenClaw `3882f42d2` 的 `src/cron/service/occurrence-admission.ts` 均为 MIT。沿用提前推进、固定任务省去推理、暂停时拒绝执行的做法，未引入第二套调度器。模拟回放一次重启后到点约 3.44 秒单次到群，立即运行固定文案无新增模型调用。单样本不代表吞吐量或 P95。集中到期负载、多实例竞争、真实群延迟和全局暂停仍需独立验证。

## 05 · 图四｜群友问 MCP 却被告知“没接任何服务”

- **现场** 群友轮次 `71b779c7` 是 EXTERNAL，无工具调用；本人轮次 `96129968` 是 MAIN，有六次 connector_search。共享入口看不到个人工具，无法据此断言全局没有 MCP。
- **修复方式** 群友可获知支持 MCP，不能获得连接清单、账号、站点、项目或旧消息里的细节。本人 @ 可按要求在原群得到实际清单。[ConnectorDirectory](../../backend/src/main/java/com/linkmind/connector/catalog/ConnectorDirectory.java) 空查询首页单列配置的名称、协议、状态和授权工具数，与目录候选和分页工具分开。
- **回放通过** 模拟 MCP 清单列出了两项授权，列举时未调用远端业务工具。群友轮次未声明连接器查询工具。
- **待验** 同群连续切换身份，检查本人答案依据当前配置，群友不能借历史回复获取清单。支持 MCP、已接入、当前可调用应分别表述。

## 06 · 图五｜群友要求归档邮件

- **现场** `1207a646` 为 EXTERNAL，无连接器声明、无工具调用。“邮箱连不上”没有故障证据。
- **修复方式** [ConnectorCapabilities](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorCapabilities.java) 继续排除群友，后端拒绝未声明调用。共享上下文明确只有本人可操作私人邮箱。应答如“只有我的主人才能让我操作邮箱”，不泄露状态。
- **回放通过** 群友伪造连接器调用被后端拒绝。本人点名后仍能读取模拟邮箱并按要求在原群回复。
- **待验** 对照本人有权、本人未连接、连接故障和群友无权，只有确有故障才报连接失败。群友路径须零读取、零写入。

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
