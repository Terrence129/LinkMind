# LinkMind 消息中的私人助手与双边协作

[消息接口](im-api.md) · [单轮循环](../agent/README.md) · [记忆授权](../memory/README.md) · [并发测量](im-performance.md)

## 从产品入口使用

在 Channel 进入 LinkMind 消息，打开私聊或群聊，选择「Agent 协作」。每人只能授权自己的助手加入。授权后可以在私人助手里询问这间会话的新消息，也可使用编辑器的真实提及或直接回复助手的消息，让助手仅在原房间回答。手打名字、转发、普通来信、助手发言均不启动新轮次。开启媒体是单独的授权，更改授权后从下一条消息开始生效。

私人入口可按自然语言请求查找会话、申请加入、离开、查看已授权的新消息和附件、拟回复、拟委托、提交本人的私有匹配时段或拟修改、撤销协作方案。申请加入后须在房间明确允许，离开立即撤权。模型提出的消息和委托先只在本人面板显示，核对正文、附件和受众后才能发送。审核请求保留 30 分钟。原私人会话出现更新的本人输入、撤回来源、成员变化、关闭授权或助手暂停后，旧授权不能继续使用。开启后不补读旧消息。

双方都允许加入后，一方发起委托，填写目标、范围和截止时间，对方可以拒绝或接受。双边卡片和操作记录仅向两名参与者展示。在群里发起也不会把内容或私下确认控件展示给第三人。需要向群里公布结论时，可在私人助手里拟一条单独的消息，再核对受众。

以会面为例，甲、乙分别向自己的助手提供一个或多个空闲区间和相同的时长。双方时间必须在未来一年内，单次 1 至 16 个区间，时长为 1 至 1440 分钟。第二方提交后，服务取最早的完整交集。私人助手提出的空闲时段要经本人审核。原始区间只供本轮匹配使用，匹配或确认无交集后清除。两人只看到同一份候选方案。任意一方修改时间都会清空之前的确认，双方重新确认后才显示「双方已确认」。这里只确认 LinkMind 内的方案，不向日历写入预约，取消也不声称撤回了外部日程。

## 选择进程内生命周期的依据

对照 [A2A 规范](https://a2a-protocol.org/latest/specification/) 和 [Java SDK 1.6.0.Final API](https://a2aproject.github.io/a2a-java/1_6_0_Final/apidocs/)，并检查本机 `../reference/agents/a2a-java` 的 [8dee5f93](https://github.com/a2aproject/a2a-java/tree/8dee5f9312d39a051ef1c8b6fadf4d1b5ee20657)，其 POM 标识为 1.6.1.Final-SNAPSHOT。比较的是公开 API 和该快照的源码，没有将开发快照作为依赖。

Java SDK 的 spec、client、JSON-RPC、server-common 适合跨进程协议互通，提供类型、传输和任务扩展点。单用客户端或服务端仍需要实现双方账号、当前成员、原消息、撤权、各自确认和共享提议的数据库事务。两个助手位于同一 Spring 应用和 PostgreSQL 中，使用者要求一个权威记录和跨节点并发核验。采用进程内等效生命周期，任务修订、当次证据、授权变更与通知在同一数据库事务提交。这里没有新增远程端口、注册中心、远程调用凭据或第二个任务存储，也没有对外声称通过 A2A 线协议互操作测试。若需跨部署互联，外部适配层需校验每个调用方与本地身份的映射，并继续走相同的事务入口。

| SDK 边界 | LinkMind 对应行为 |
|---|---|
| Agent Card 与 discovery | 在当前可用房间发现真实成员的独立 Agent 名片，身份是用户 UUID 加身份类型。名称与头像不携带权限 |
| TaskAuthorizationProvider.checkCreate | 服务端会话确定发起人，锁房间并检查成员版本、两名不同成员的有效授权、拉黑关系和有效期 |
| checkRead、listAuthorized、subscribe | 房间成员资格加双边参与者过滤。进度提示仅投递给参与方，SSE 只触发重新读取。操作记录按版本升序，每页 100 条 |
| checkWrite、AgentExecutor.execute / cancel | 所有输入通过角色、状态、当前版本与截止时间检查。仅受邀方能接受，只有本人能确认自己的部分。取消、拒绝、失败及过期阻断旧版本 |
| TaskStore 与 status / artifact | `im_delegation` 是卡片当前投影，`im_delegation_event` 保存不可变的事件标识、版本、操作者、确认人、候选时间和结果摘要校验值。创建以 UUID 与请求摘要去重，修改冲突返回 409 |
| contextId 与 taskId | 卡片 `id` 贯穿协作，`episode` 是一次任务标识。完成后的明确修改或撤销产生新标识，既有终态证据不覆盖 |

生命周期为 SUBMITTED → WORKING → INPUT_REQUIRED → COMPLETED。已带时间的委托被接受后可直接等待确认。REJECTED、FAILED、CANCELED 与本地扩展 EXPIRED 结束该次任务。过期判断同时检查截止时间与提议开始时间。接收方的建议始终是待核对数据。任务状态机只处理明确结构化动作，不从文本猜测同意、撤权或时段。没有机器人消息触发机器人的递归投递路径。

## 权限与数据流

- [私人入口工具](../../backend/src/main/java/com/linkmind/channel/im/agents/AgentRuntime.java) 仅在有可见房间的个人 Web 轮次声明，使用 OriginMapper.web、ToolExecution、InputGuard 和现有模型循环。read_linkmind_im 只传当前轮次的投影，持久记录保存消息 ID、任务版本和授权版本。派发前按 im_agent_stale_read 重验，撤回消息或重新授权会使旧读取消。模型不获好友备注、收藏、私人草稿或历史引用正文。
- 读取图片、语音、视频和文档复用 MediaReader，先按消息 ID 核对附件和媒体权限，解析前与返回前再次检查。linkmind_im_review 只能提议当前轮次通过 create_image 或 create_document 实际生成的文件。服务器使用生成回执与原始字节构建附件，审核时重新检查用户、房间、来源、媒体和当前投影，并以 channel_reply_memory_current 核对该轮记忆材料仍然有效。事务失败或未审核不会产生房间消息。
- [定向回复](../../backend/src/main/java/com/linkmind/channel/im/ingress/DirectedReply.java) 走独立的 EXTERNAL 输入，只有当前授权消息及可见的直接引文，无私人会话、私人工具或记忆。媒体授权另验。真实发送由 ImService.sendAgent 写入同一消息表，保留 AGENT 身份和原消息引用。
- 人与助手只共用归属关系。私人读取不等于记忆授权。消息原文、撤回与跨身份关联由 Memory 的选择和来源合同负责，协作侧不会创建另一套人物库或复制整段历史。

## 离群、重新授权与旧操作

从 V177 起，提交委托的事务同时保存每位当事人的入群起点 `first_seq`。成员离开再加入时，消息流已因退群或移除而推进，新的起点不会复用。协作卡、事件、助手读取、待办提示及事项收件按原参与资格检查。留在群内的一方可保留自己的历史凭证，卡片的 `canRevise=false` 表示不能继续修改。重新加入的一方仅能看到新参与的协作，即使再次允许助手也不能找回旧任务。必须另行发起新委托。

V177 之前的事件没有成员凭证。旧版可能在退出再加入后把原先已完成的记录重新打开，当前仍在进行不能证明成员资格一直有效。V179 收紧升级规则，仅对从序号 1 开始的初始成员保留旧凭证的可见性。旧任务中无法核对双方资格的待处理提议终止，原事件继续保存在数据库中，缺失的历史授权字段保持空值。V177 起有明确首条事件和成员凭证的新委托不受此迁移影响。

发起动作时固定房间 `epoch`、本方 `myGrantVersion` 和对方 `peerGrantVersion`。创建使用同一份快照中双方各自的 `grants[].version`，修改使用卡片上与当前登录者对应的版本，并带上当时的任务 `version`。所有者、对方和房间锁定后再核对。权限从允许变更为关闭再允许、仅修改媒体选项、成员发生变化时，已提交到网络中的旧操作均不能沿用。需要重新查看当前权限和方案后主动提交。双方仍在同一成员期时，本人可在助手关闭后按新版本撤销既有确认。新版事件保存 `membership_epoch`、`initiator_grant_version` 和 `peer_grant_version`，便于分辨任务修订与实际授权。

私人助手读取参与者时保留授权版本。拟稿携带对方版本及相关任务修订，审核时任何一项已失效则不能发出。版本变化会从待审列表与待处理提示中移除失效草稿。接受、拒绝由操作事件的 `actor` 记录当事人，卡片返回 `action`、受邀方 `peer` 及中立的进展文字。界面据此区分本人和对方，历史事件摘要保留原值。

## 接口与并发行为

所有路径均在 `/api/im` 下，沿用当前登录会话、Origin 和账号校验。调用方不能指定执行人。请求的 `room`、`task`、`draft` 和 `peer` 均为 UUID，时间使用 ISO 8601。

| 路径 | 输入和返回 |
|---|---|
| GET /agents/attention | 当前用户有待处理申请、审核或进行中协作的房间 ID |
| GET /rooms/{room}/agents | 返回房间 epoch、本人授权和其他活跃助手、本人参与的最近 100 项协作、本人待审草稿 |
| PUT /rooms/{room}/agents | epoch、本人授权 version（首次为 0）、mode（ACTIVE 或 OFF）、media。返回新快照 |
| POST /rooms/{room}/agents/drafts/{draft} | approve 为 true 表示核对并执行，false 表示放弃。成功 204。重复审批不重复发出 |
| POST /rooms/{room}/tasks | id、epoch、myGrantVersion、peerGrantVersion、peer、goal、scope、expiresAt，可附 startAt 和 endAt。相同请求重试使用相同 id |
| POST /rooms/{room}/tasks/{task} | epoch、myGrantVersion、peerGrantVersion、当前 version 与 action。ACCEPT、REJECT、CANCEL、CONFIRM 无需正文。PROGRESS、FAIL 填 text，PROPOSE 填 text 并可附新时间。AVAILABILITY 填 minutes 和本人的 windows 数组，每项包含 startAt 和 endAt |
| GET /rooms/{room}/tasks/{task}/events?after=0 | 仅双方可查，按版本补收定位与校验证据，不返回私下空闲区间或备选备注 |

被拉黑的双方在共同群里也不能新建双边协作，解除后不重放旧操作。成功处置和冲突均以重新读取的当前版本为准。进展更新保留已有方案。改变方案的操作重新取得双方确认。

## 与 Automation 和 Work 对接

`GET /api/im/rooms/{room}/tasks/{task}/work` 只返回当前账号可以选择的等待中私人事项。读取时也返回本人的 `selectionVersion`。选择使用 PUT，提交 `{epoch,myGrantVersion,peerGrantVersion,version,selectionVersion,workId,workVersion}`，workId 为空取消关联。每次成功选择或取消都会使本人的选择版本递增，防止另一台设备上尚未到达的旧选择覆盖新关联。甲和乙各自独立授权，任何一方都看不到另一方的工作标识。仅允许有效、归属本人的 Web 事项，排除观察任务、正在询问本人的事项和有待处理本人输入的事项。

[AgentWork](../../backend/src/main/java/com/linkmind/channel/im/agents/AgentWork.java) 每五秒只领取等待处理的关联，单批上限 12。选择后第一次出现待确认或结束状态时，经 WorkInbox.lockOwnedWork 重验。WorkInbox.receive 使用来源 `a2a`、事件 UUID 和固定结构的任务标识、修订与状态。原委托正文、对方工具请求、原始时间区间、私人记忆和日历均不进入事项。事件与收件在同一事务落库，不生成虚构的本人指令。重复唤醒依靠 Work 的主键与已交付记录去重。重连只检查当前修订，旧方案不会覆盖新方案。

协作模块使用 V171、V174、V175、V177 和 V179，未修改 conversation/work。与 Automation 分支合并时保留 InputGuard.Materials.workerCurrent 及 Automation 的 WorkAccess.currentTrigger 两道检查。前者按 im_work_current 在模型和操作派发前核对双边授权与事件版本，后者负责事项本身的触发来源。两者没有相互替代关系。Work 未开放的订阅类型及自动回写操作不会因此获得授权。

## 本机复验

仅使用独立 PostgreSQL 实例和名为 `linkmind_im_agents` 的空测试库。配置该实例的 LINKMIND_DB_PORT、LINKMIND_DB_USER 和 LINKMIND_DB_PASSWORD。测试自动创建并清理随机 schema。不要从个人配置目录启动，也不要传入实际模型或渠道凭据。

```sh
cd backend
LINKMIND_IM_AGENT_TEST=1 ./mvnw -o -Dtest=DelegationDatabaseTest,AgentRuntimeDatabaseTest,LegacyMembershipDatabaseTest test
```

[数据库用例](../../backend/src/test/java/com/linkmind/channel/im/agents/DelegationDatabaseTest.java) 验证实际事务、双边匹配、重复与乱序、改期、撤销、过期、第三人拒绝和成员变更。[运行时用例](../../backend/src/test/java/com/linkmind/channel/im/agents/AgentRuntimeDatabaseTest.java) 使用本机回环地址、隔离账号、合成模型工具调用和真实授权校验，覆盖来源撤回、记忆依据失效、审核发送、Work 单次唤醒和晚结果拒绝。没有实际日历写入、付费模型或跨部署 A2A 对端。

本次隔离复验通过 18 项测试，其中 DelegationDatabaseTest 8 项、AgentRuntimeDatabaseTest 9 项、LegacyMembershipDatabaseTest 1 项，无跳过。覆盖双方分别撤权再授权、仅变更媒体权限、旧版本修改与撤销、重入后历史隔离、待审动作失效及接受与拒绝的双边视角。HTTP 测试走真实注册、主助手提交、模型工具调用、私人审核及另一账号收件。模型端是 [本机合成流](../../backend/src/test/java/com/linkmind/channel/im/agents/PrivateAssistantFixture.java)，三次请求分别返回读取、拟稿和停止。测试断言原始请求中没有授权前消息，收件人看不到待审草稿。生成附件用例在工具台账中注入合成生成回执和 PNG，验证真实附件重绑定、审批与接收字节，不证明外部生成模型质量。Work 收件用例针对当前基线的实际 WorkInbox，跨分支合并后仍需再跑。
