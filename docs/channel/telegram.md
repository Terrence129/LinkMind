# Telegram 接入与验收

> 我在 Web 说「帮我问项目群周五能不能交付」，在 Telegram 私聊继续交代细节。群友引用助手追问时，助手只透露这次允许公开的内容。

[Channel 总览](README.md) · [统一规则 D04、D07、D09、D11、D13](../product-decisions.md) · [接待与请示](secretary.md) · [并发和恢复](concurrency.md)

**已定范围**　先接入一个独立 Telegram Bot，沿用 Channel、私人助手与同一套轮次循环。保留微信，不以 Telegram 实测替代微信验收。WhatsApp 单独处理。[本机验证记录](#依据与验证记录)区分实现、模拟与真实账号结果。

## 如何连接并继续对话

1. 在 [@BotFather](https://t.me/BotFather) 用 /newbot 创建专用 Bot。本人从 LinkMind 的 Channel 选择 Telegram，提供 Token。后端向固定官方地址调用 getMe 核对 Bot 数字 ID 与用户名。令牌只交给后端，禁止进入消息、日志、Agent、浏览器持久存储或状态响应。已有 Webhook 或其他程序占用时提示冲突，不替用户删除或接管。
2. 启用后本人先私聊 Bot，刷新会话，选中该私聊生成配对码，在同一私聊发送。后端校验当前连接、私聊、有效期和真实发送者。配对码不进入历史和模型。配对本人私聊与 Web 共享 MAIN，每轮返回发起入口。换 Token 必须复核 Bot 身份，换 Bot 不继承原授权。
3. 把 Bot 加入测试群，在会话中分别设置接待、本人指令、历史、观察和自然接话。默认隐私模式下普通消息和纯 @ 可能不可见，先测原生回复。确需完整接收时在 BotFather 调整 Group Privacy 后重新入群。隐私模式影响收件范围，不会自动打开 LinkMind 权限。无需为此授予管理权。
4. 关闭接待、解除配对、手动接管或停用时，按公共规则撤销未派发动作，已提交动作保留证据。遇到收件缺口、超时或权限变化时，在 Channel 和活动记录核对，不自动改发其他会话。

### 在本机复用 Token

在仓库根目录受 Git 忽略的 `.env.local` 中设置 `TELEGRAM_BOT_TOKEN` 和 `LINKMIND_TELEGRAM_OWNER`。后者是 LinkMind 登录账号 UUID，不能填 Telegram 用户名、手机号或 Bot ID。重启后端，登录指定账号，在 [Channel → Telegram 设置](http://127.0.0.1:5173/?channel=settings&app=telegram) 点击「连接本机 Bot」。也可在页面手动输入独立 Bot 的令牌。后端用现有 ConnectorVault 加密后按账号、连接和 Bot ID 绑定。未提供本机所属账号时不显示本机凭据入口。

绑定后先选模型，再打开「Telegram 收发」。启用后，Bot 实际可见的受支持消息在本机留存供登录用户浏览，自动回复、历史工具、媒体、主动联系与记忆按各自开关生效。账户级自动回复适用于 Bot 能收到的普通私聊和符合唤醒条件的群聊。群内「本人指令」和「自然接话」须到每个群或话题单独开启。只需私人助手时可关闭「自动回复新消息」，保留本人配对。

**完成本人配对**　启用后用自己的 Telegram 给 Bot 发一条新私聊，回到 LinkMind 选择该私聊 → 会话配置 → 本人配对 → 生成配对码。五分钟内用同一 Telegram 账号在原私聊发回完整代码。以页面出现「已验证本人」为准。此前发出的普通消息不会自动取得本人权限。若轮询冲突，停止其他消费者，再查看状态。令牌轮换时先停用、解绑，再用新令牌连接。解绑清除本次数据库密文并保留历史执行记录，不修改外部令牌或环境文件。

## 消息如何进入同一个助手

- **接收与恢复。** Java 长轮询 getUpdates，本机无需公网回调。按 Bot 独占消费，事务提交后才用下一 offset 确认。重复更新不产生重复轮次。新启用、授权变化和断线积压不让旧输入获得新权限。平台最多保存 24 小时未消费更新，长时间空闲后 update_id 可能跳变。目录仅含可见会话，历史仅覆盖实际取得并获准保留的消息，明确标记部分覆盖。编辑使原证据失效，普通删除不保证可见。
- **身份与路由。** 连接绑定 Bot ID，作者用 from.id，目标用 chat.id，话题以 message_thread_id 隔离，消息以目标和 message_id 定位。拒绝将匿名管理员、代频道发送、转发署名、同名或正文中的身份当作本人。只认平台提及实体和同一会话助手回执对应的原生回复，引用内容只作资料。话题无法定位时禁止退回主群。
- **权限。** 复用 ChannelInbox、ChannelTurns、ChannelReplies 和接待规则。其他私聊、群与话题隔离。模型决定是否接话、追问、查资料或建议行动。仅配对本人在授权群可调用私人工具。跨平台认人不转移权限。阅读、观察、接待、执行、记忆分开判断。仅处理服务必需且相关用户明确知情、主动同意并可撤回的数据，不能因 Bot 入群而批量采集群史、建立画像或训练模型。启用群处理前核对具体会话和内容的同意范围。
- **派发。** 复用现有发送队列、通知、接管与回执。派发前核对连接版本、目标、来源和授权。明确文字指令符合 D11 时直接发送，要求先看稿时待审核。原生引用失效不得降级成普通发言。Bot 无法任意联系陌生人。成功只记平台接受与消息 ID，超时记 UNKNOWN，不盲重试，不能据此宣称对端已读。
- **实施顺序。** 先跑通绑定、私聊、普通群、话题、文字与权限，再验证主动联系、手动接管、历史、观察与恢复。图片、语音、文件和头像逐类接入既有工具与媒体授权，未验证的能力不开放。通用页面和控制按渠道能力开放，协议留在适配器。

## 怎样复核

| 从正常入口操作 | 通过标准与反例 |
| --- | --- |
| 无效 Token、已启用 Webhook、另一用户绑定同一个 Bot | 不产生可用连接，不修改第三方配置，不返回令牌 |
| 本人私聊发码，换私聊、群、过期码重试 | 只有指定私聊成功。Web 与私聊连续，其他私聊无 MAIN 权限 |
| 两个群设置不同权限，两个话题用相同文字，群友冒用昵称、转发、伪造 @ 或引用 | 对照事件、工具和发出消息，只有有效唤醒进入授权会话，零跨群、零串话题、零私人泄露 |
| 本人主动发话、先看稿、取消、接管后再交还 | 核对目标、版本、实际正文和条数。接管期间助手不发，交还不补发旧动作 |
| 重复投递、编辑、停用重启、撤权、发送中断 | 对照游标、事件、轮次和回执，无重复执行，无陈旧来源，未知结果不重发 |
| 非点名消息、授权历史、关闭记忆、图片与语音 | 分别检查真实模型请求、来源、记忆与收件端。不可见区间标记缺口，不以无结果证明没有消息 |

## 依据与验证记录

[Bot API](https://core.telegram.org/bots/api) · [隐私模式](https://core.telegram.org/bots/features#privacy-mode) · [开发者条款 §4.3](https://telegram.org/tos/bot-developers) · [内容许可](https://telegram.org/tos/content-licensing)。本机参考 OpenClaw 的 docs/channels/telegram.md 和 Hermes 的 apps/docs/content/en/user-guide/messaging/telegram.md，借鉴独立 Bot、长轮询与配对方式。参考项目不能证明本机账号可用。

### 实现边界

- [适配器](../../backend/src/main/java/com/linkmind/channel/telegram/)使用官方 HTTPS 接口，无需额外进程。[V123](../../backend/src/main/resources/db/migration/V123__telegram.sql)将平台 offset 和内部单调游标分开，轮询租约防止同一数据库的多个后端竞争。按授权变更时间保守过滤旧输入，平台只有秒级时间，刚切换权限的同一秒来信可能被跳过。普通群与可定位的论坛话题分开，私聊话题、频道身份、匿名和转发内容暂不接待。
- [历史](../../backend/src/main/java/com/linkmind/channel/telegram/TelegramArchive.java)仅覆盖启用后实际落库的消息。只保留最近 1000 条来信的未读统计范围。本人可按会话授权检索。头像、图片、文档、语音、音乐、视频和视频留言走[受控读取](../agent/multimodal.md#当前实现)，后台个人资料探索未开放。语音自动接待限时长不足 30 秒、无说明的 Ogg 语音，需要本机媒体镜像、媒体授权和云端语音开关。更长语音仅按授权分段读取。
- [语音回复](../../backend/src/main/java/com/linkmind/channel/ChannelVoice.java)与微信共用音色、回复方式、方言、合成、授权复核与逐条回执。Telegram 在本机媒体镜像中将整段录音编码为 Ogg/Opus，调用 [sendVoice](https://core.telegram.org/bots/api#sendvoice) 发送到原私聊、群或话题。保留原生引用与点名。仅语音时不附说稿，双发时先核对语音回执，再单独发文字。明确指定的语音合成失败不改发文字。回执须匹配 Bot、会话、话题及原生语音字段。结果未知不重发。
- [发送](../../backend/src/main/java/com/linkmind/channel/telegram/TelegramDelivery.java)支持原会话文字和语音、原生引用和点名、直接文字通知及手动接管。文字上限按 4096 个 UTF-16 单元保守核对。原轮次生成的图片或文档使用单条带说明的消息，说明最多 1024 个单元。主动通知不提供任意附件、引用或点名。不能凭普通 Bot API 回查超时操作或对端已读。
- [手动发送](../../backend/src/main/java/com/linkmind/channel/ChannelManualActions.java)与抖音、微信 ClawBot 共用接管流程。支持文字或单个附件，Telegram 附件上限为 20 MB。微信沿用自己的客户端和多种手动操作。

### 复测入口

使用 JDK 21、已安装前端依赖、Chrome 和现有 `linkmind_demo`。测试创建临时 schema 并在结束时清理。可移除界面测试变量仅跑后端。单独的只读探测读取根目录的 Token，仅调用 getMe 与 getWebhookInfo。

```sh
npm --prefix frontend run build
cd backend
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
LINKMIND_CONCURRENCY_TESTS=1 LINKMIND_TELEGRAM_UI=1 \
  LINKMIND_CHROMIUM='/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' \
  ./mvnw -o package
LINKMIND_TELEGRAM_PROBE=1 ./mvnw -o test -Dtest=TelegramTest
```

**2026-12-16 实测**

- 前端生产构建、Java 构建和测试通过。最终打包运行 262 项，67 项按环境跳过，零失败。只读真实 Bot 探测另跑通过。离线媒体容器以合成 Ogg Opus 测通 WAV 解码，Office、PDF 与视频样本通过。
- [受控回放](../../backend/src/test/java/com/linkmind/channel/telegram/TelegramDatabaseTest.java)使用模拟 Bot、模拟模型、真实 Spring Boot 和 PostgreSQL。通过[浏览器设置](../../scripts/replay-telegram-ui.mjs)核对 1280 和 390 像素宽度、本机配置绑定、默认关闭收发。后端覆盖配对码隐藏、本人 MAIN、重复更新、群话题回复、同名其他作者引用、编辑失效、手动接管和解绑。模拟回执不证明真实收件。
- 已重启本机开发后端，迁移至 V123。真实 Bot 验证支持入群、读取普通群消息，检查时无 Webhook。登录 Chrome 后确认 Telegram 已处于 LISTENING。已确认一条真实普通私聊入站，轮次 COMPLETED，回复为 ACCEPTED 且有平台消息编号。该轮 owner_turn 为 false，未走本人 MAIN。真实本人配对、实群回复、跨渠道主动发送、接收端效果、云端语音与真实附件仍需分别取证。

**2026-12-17 群聊与工具调用复核**

- 引用同群同话题的消息再点名助手时，保留平台附带的选段、正文或附件说明。原消息被编辑后撤销关联预览。引用不授予执行权限。群内可在正文中直接 @ 用户名，包括其他 Bot。没有用户名时，仅按本条原生点名中能唯一确定的姓名绑定用户 ID。活动记录只依据平台返回的实体说明识别结果。[Bot 间通信](https://core.telegram.org/bots/features#bot-to-bot-communication)受平台设置和触发方式限制，不承诺对方响应。
- 本人指令关闭时，已验证本人要求调用私人应用，助手应说明群内限制、已配对私聊和逐群开关。群友不能借此查出个人连接状态。启用后仍按本人授权和发送前复核执行。超时提示与任务结果分开，活动详情仅展示调用步骤、类型与状态，应用返回 UNKNOWN 会标为待核对。
- 一次真实超时轮次有 13 条工具记录。对该轮 7 次请求的输入截止位置分别做只读对照，优化前后的可见消息、顺序一致。[可见性查询](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml)只追溯当前受众可见消息及其依赖，包含隐藏输入和摘要来源。使用同一数据库快照和最后一次截止位置交替执行两版查询，各预热一次后各取 10 次。含结果摘要计算的中位数从 3,034 ms 降至 21 ms，P95 按最近秩从 3,840 ms 降至 321 ms。这组计时只替换查询，未包含后续 V125 的批量身份核验。没有重放线上业务请求，不能据此推算整轮耗时。
- [模拟回放](../../backend/src/test/java/com/linkmind/channel/telegram/TelegramDatabaseTest.java)覆盖随机 Bot 用户名、引用与编辑、本人指令开关、群友权限和活动摘要。真实用户和其他 Bot 的收件情况仍待验证。


### 2026-12-17 语音回复修复

此前模型选中广东话语音后，发送端仍按文字投递。现已接入共用语音流程。后端目录运行 `LINKMIND_CONCURRENCY_TESTS=1 LINKMIND_TELEGRAM_VOICE=1 ./mvnw -Dtest=TelegramDatabaseTest test`，使用本机 PostgreSQL 和媒体镜像。回放用模拟模型、合成服务与 Bot，实际执行 Opus 编码并检查上传请求。覆盖 969 字说稿合并为一条语音、合成失败、双发和话题不匹配。真实 Telegram 收件与播放待验证。
