# LinkMind 原生消息

[Channel](README.md) · [界面和实机截图](im-ui.md) · [消息接口](im-api.md) · [私人助手与协作](im-agents.md) · [两节点性能](im-performance.md) · [本轮授权与实机验收](im-qa2.md) · [旧库升级](im-upgrade.md) · [首轮 QA](im-qa.md)

登录已有账号，在 **Channel → LinkMind → 通讯录** 里输入对方完整用户名。双方建立好友关系后，打开私聊或用列表旁的加号建群。文字、语音、图片和文件的收发都不要求启动模型或接管账号。本人未读数独立于助手读取。助手和人各有名片，发送者身份由后端确定。

![桌面私聊，合成账号](im-ui/room-1280.png)

## 哪些操作会用到助手

| 操作 | 数据范围和后果 |
|---|---|
| 普通收发、搜索、置顶、收藏、群公告 | 只走当前账号的消息接口。没有自动翻译、转写、模型分析或自动写记忆 |
| 消息菜单中选作私人记忆 | 仅将所选可见的真人原创文字挂入本人的记忆来源。转发副本和 Agent 发言不能作为原话。撤销选择、撤回或离群会使来源失效 |
| 在会话的「协作」里允许自己的助手加入 | 从授权后开始，媒体需另行允许。私人 Web 对话可以请求接入、退出、阅读和拟稿。加入需本人批准。私人拟稿需在面板复核内容、附件和受众 |
| 编辑器选择明确的 Agent，或直接回复其消息 | 由当前房间的该 Agent 处理一次定向请求，受众为原房间。独立外部轮次无私人历史、工具和记忆。手打名字、转发、机器人发言不会唤醒助手 |
| 协作 → 新建委托 | 同一房间里双方各自授权。进度卡、两边确认及证据仅对双方可见。可分享空闲区间的交集、改期、拒绝、终止、过期。双方确认仅确认方案，不写外部日历 |
| 将事项关联到协作 | 任选本人一个仍在等待的私人 Web 事项，下一次有效状态变化经 WorkInbox 唤醒一次。只传本地任务与版本引用、状态，远端内容不获得人类输入权限 |

人类好友关系归账号。Agent 的身份为所属账号加独立身份类型，借助名片、会话参与者和明确授权发现与联系。没有为 Agent 另设登录密码、独立好友列表或允许其主人之外的群成员单方面添加该助手。助手不能脱离所属账号的成员资格读群。当前双边委托限定同一部署，依据与接口见[协议说明](im-agents.md)。实时通话只留 [RtcProvider](../../backend/src/main/java/com/linkmind/channel/im/live/RtcProvider.java) 接口。

## 一份历史怎样在多端保持一致

1. 房间锁串行化成员版本、消息序号与发送。唯一操作号按账号、身份、房间和批次内序号隔离，复用不同内容会冲突。发送接口成功表示服务器已提交。丢回执先查原操作，重试沿用原操作号。本人读到的序号只能前进。没有把通知、设备在线或助手读取当成对方已读。
2. PostgreSQL 保存权威消息及成员可见起点。重新加入从新起点算起。每个有订阅者的后端只用一个监听连接，事务提交后仅按账号提示刷新。监听建立后再次通知客户端快照校准。客户端重连重新取得会话目录和当前可见窗口，用房间内 seq 分页补齐、按消息 ID 去重。跨房间没有用全局自增号作已提交水位。先取号的事务可能后提交，按最大号恢复会漏行。[LISTEN 时序说明](https://www.postgresql.org/docs/18/sql-listen.html)
3. SSE 只发送 sync。每个客户端只保留一个待刷新标记，发送后合并 12 毫秒内的变化。定期重新核对登录，上游断开有退避重连并提示客户端重新取数。部署多个后端时须让同一登录会话回到它所属节点，并允许响应流穿过代理。测试使用两个后端访问同一 PostgreSQL。
4. 附件先暂存，消息提交时仅直接绑定一次。再次分享请转发可见消息或重新上传。原件按 1 MiB 分块保存在数据库，每文件上限 100 MiB。图片原件与 JPEG 缩略图分离，解码受限时保留原件。当前账号须仍可见至少一个引用该文件的有效消息，才可访问已发布文件。处理 ETag 和 Range 前都先鉴权。撤回还会清空正文并使引用、收藏、检索、来源和依赖原文的待审动作失效。用户主动转发的是独立副本，已导出的文件也无法远程收回。
5. 草稿按账号、会话和当前入群期分别保存，带成员及草稿版本写入。另一端已改稿会提示冲突。当前标签页可保存待查的请求号，未传完的文件按提示重选。成员变化后须重新核对受众。没有配置模型或模型不可用时，普通消息照常送达。

## 选型记录

以本机固定版本的 README、许可证和消息路径为准。没有引入参考客户端的实现和品牌素材。选择 Spring Boot、MyBatis、PostgreSQL 和浏览器 SSE 的关键条件是让发件身份、房间成员、授权、消息、撤回和通知共享一次提交，并在失去推送服务后仍可从同一份数据恢复。实际负载见[测量报告](im-performance.md)，尚无跨产品同机排名。

| 候选和核对版本 | 采用范围及原因 |
|---|---|
| [OpenIM Server a101d85e](https://github.com/openimsdk/open-im-server/tree/a101d85e)、[Chat 73e7b82a](https://github.com/openimsdk/chat/tree/73e7b82a) | 服务端 Apache 2.0。发送经 MsgToMQ 入队，成功回执与最终持久化之间有异步边界。参考配置的好友校验关闭、新成员可读历史，需要调整。另需协调消息队列、Redis、MongoDB、对象存储等与本地授权的顺序 |
| [Electron Demo 62d7ca7b](https://github.com/openimsdk/openim-electron-demo/tree/62d7ca7b) | 客户端 AGPL 和附加条件应与服务端授权分开核对。仅作交互参考 |
| [Synapse 5c580eb4](https://github.com/element-hq/synapse/tree/5c580eb4)、[Matrix JS SDK 2675f824](https://github.com/matrix-org/matrix-js-sdk/tree/2675f824) | 成熟的多设备同步和完整 IM 备选。服务器 AGPL 或商业授权，JS SDK 为 Apache 2.0。需处理共享群史、双向联系人、拉黑、媒体和本地权限撤销的跨系统一致性 |
| [Centrifugo 5586ff93](https://github.com/centrifugal/centrifugo/tree/5586ff93) | Apache 2.0。支持 [PostgreSQL 事件消费](https://centrifugal.dev/docs/server/consumers)，不必额外依赖 Redis。发布与删除 outbox 记录间中断可重复送达。[短期恢复](https://centrifugal.dev/docs/server/history_and_recovery)不能取代授权历史。若实测推送成为瓶颈，可接管无正文的失效通知 |
| [Tinode 2a77dc94](https://github.com/tinode/chat/tree/2a77dc94)、[Openfire 780340b6](https://github.com/igniterealtime/Openfire/tree/780340b6) | 前者 GPL 3.0，主题序号可参考，请求关联仍需另做重发幂等。后者 Apache 2.0，可配合 [XMPP 归档](https://xmpp.org/extensions/xep-0313.html)，还需统一账号和授权边界 |
| [LiveKit dc8dcc14](https://github.com/livekit/livekit/tree/dc8dcc14) | Apache 2.0，保留为以后验证的通话方案，当前不启动信令、媒体服务或展示通话按钮 |

## 启动与复验

需要 JDK 21、Node.js、PostgreSQL 和 pgvector。使用空的本地实验库及专用凭据。后端默认会尝试读取工作目录下的 .env.local，运行合成实验时使用干净环境和临时目录。不要对正在使用的账号库执行这些脚本。IM 迁移为 V170 至 V182，三线合并前先核对其他分支较低版本的迁移。生产库不能先单独前移到 V182 再跳过低版本。

- 正常开发从 backend 执行 `./mvnw spring-boot:run`，从 frontend 执行 `npm ci` 和 `npm run dev`。按仓库方式指定 LINKMIND_DB_NAME、LINKMIND_DB_USER、LINKMIND_DB_PASSWORD 与 LINKMIND_DB_PORT。浏览器访问 `http://127.0.0.1:5173`。精确的无外部配置启动命令见[隔离浏览器验收](im-ui.md)。
- 翻译由本人主动选择。可使用浏览器本地 Translator，或通过 `--linkmind.im.translation-port=5000` 指向同机运行的 [LibreTranslate](https://docs.libretranslate.com/api/operations/translate/)。后端只允许 127.0.0.1，默认禁用。受语言包和本地服务可用性限制。验收使用回环合成响应。
- 专项验收在回环端口 15763 的独立实例创建 linkmind_im_core、linkmind_im_agents、linkmind_im_acceptance 三个空库。设置该实验实例的 LINKMIND_DB_USER 和 LINKMIND_DB_PASSWORD。以下从仓库根目录执行，离线 Maven 需要已缓存依赖。

```sh
export LINKMIND_DB_PORT=15763
(cd backend && LINKMIND_IM_CORE_TESTS=1 LINKMIND_IM_AGENT_TEST=1 ./mvnw -o -Djava.awt.headless=true clean verify)
(cd frontend && npm run build)
LINKMIND_IM_LAB=1 node scripts/im-e2e.mjs
```

[HTTP 验收](../../scripts/im-e2e.mjs) 自行在 18767 启动和重启隔离后端，在 18768 提供本机合成模型和翻译，结束后关闭。断言覆盖三账号四会话、跨账号拒绝、重复和异载荷请求、媒体原始字节、跨块读取、撤回后缓存失效、登录恢复、记忆撤销、双边时间交集和迟到回复拦截。浏览器及二节点用不同库，命令见[浏览器脚本说明](im-ui.md)和[性能脚本说明](im-performance.md)。

本次隔离构建应用 145 个迁移。Maven clean verify 共发现 629 项，执行 399 项，失败与错误均为零，另 230 项未启用。IM 专项 45 项全部执行。前端类型检查和生产构建通过，仍有大分块提示。HTTP 脚本包含两次真实进程重启，使用构建包 SHA-256 `ea1b5e8183abe1607ca69e93d2751568ebcc7906b6fe7d0bb36bb41ef5af8e2b`。未调用真实付费模型，未连接真实日历、外部消息平台或真人聊天。尚需合并后联合验证 Automation 的触发授权与 Memory 的范围视图，实际手机、读屏和真实模型输出质量另验。
