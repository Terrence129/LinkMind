# 微信 ClawBot

[Channel](README.md) · [原微信客户端](wechat-client.md) · [多连接与会话控制](concurrency.md) · [腾讯 iLink 协议说明](https://github.com/Tencent/openclaw-weixin/blob/main/docs/protocol_zh_CN.md)

用自己的手机微信与 LinkMind 私人助手对话。已有的「微信」连接继续处理原账号的好友、群聊、历史和手动操作。两个入口可以同时使用，登录、本人配对、接收范围和主动联系权限各自独立。ClawBot 连接只识别本次扫码的微信身份，不读取普通微信聊天记录。

## 连接和断开

1. 在 **Channel → 微信 ClawBot → 设置** 点「扫码连接」。用自己的微信扫描，按手机提示确认。若微信显示数字验证码，在原设置页输入。二维码过期或取消后可以重新生成。
2. 选择支持工具调用的回复模型，开启「微信 ClawBot 收发」。新绑定默认关闭。需要换模型、调整思考强度或联网搜索时，仍在此页操作。
3. 在「本人配对」点「生成配对码」。五分钟内，把完整配对码作为一条单独的文字发到微信 ClawBot 会话。不要引用、转发或附图。等页面显示「已验证本人」，再发第一条问题。配对前的普通消息不会补进私人助手。
4. 开启「读取附件和语音」后，可发图片、文档、语音和视频，每条最多处理 6 项。看图需要视觉模型。优先使用微信提供的语音文字。没有文字时，开启云端语音后才能转写。音视频、PDF 和 Office 文件需要[媒体处理环境](../agent/multimodal.md#运行与验证)。
5. 「主动联系我」控制额外的文字通知和请示。可在「私下请示」调整偏好。平台需要有效的会话上下文，首次配对、权限变化或会话失效后，先从微信发一条新消息。请示仍可在「活动」中处理。
6. 在「我的微信」预览、播放或下载附件，接管后可发送文字或单个附件。需要助手查旧文件时，在这段私聊的「会话配置」里开启「授权此会话读取历史」。仅限该 Bot 实际保留的消息。要停止使用私人助手，解除本人关联即可。换绑时先关闭收发，再点「解除绑定」并确认。解绑清除连接凭据和媒体访问参数，保留已产生的记录和回执。

## Java 接入与故障恢复

Spring Boot 直接发起 HTTPS 请求，浏览器本地绘制二维码。无需 OpenClaw、微信桌面客户端或外部回调地址。后端需能访问 iLink，媒体传输还需微信 CDN。凭据沿用 ConnectorVault，恢复备份时须使用原密钥。不能把二维码、验证码、Bot 令牌或媒体下载参数贴到日志、工单或群聊中。

- [登录](../../backend/src/main/java/com/linkmind/channel/clawbot/ClawBotSession.java)以当前 LinkMind 账号和本次扫码编号核对确认结果。只接受受信主机。取消、换码或过期后，旧确认不能写入绑定。
- [收取](../../backend/src/main/java/com/linkmind/channel/clawbot/ClawBotChannel.java)沿用 Bot 的租约轮询。加密保存平台批次游标，和本地入站记录一并提交。按连接与平台消息号去重。只接收对应 Bot 的本人私聊。身份、会话和权限版本在入站与发送时分别复核。
- [回送](../../backend/src/main/java/com/linkmind/channel/clawbot/ClawBotDelivery.java)用原消息的会话令牌。有效平台消息号证明平台接受请求，无法证明对端已读。超时或丢失消息号按结果未知处理，先到微信核对，避免重复发送。文字和附件各有回执。登录失效时先关闭收发，解绑后重新扫码。
- [迁移 V187](../../backend/src/main/resources/db/migration/V187__clawbot.sql)只增加 ClawBot 的登录、账号、消息和授权变更处理。原微信和 Telegram 没有数据迁移。
- [迁移 V188](../../backend/src/main/resources/db/migration/V188__channel_attachments.sql)保留既有加密图片引用。模型按需[检索与读取](../agent/multimodal.md#当前实现)，平台原件过期、撤回或解绑后可能无法打开。

## 验收

从仓库根目录运行。数据库测试使用 linkmind_demo 的随机 schema，结束后清理。浏览器和模型只连接本机替身。

```sh
npm --prefix frontend ci
npm --prefix frontend run build
cd backend
LINKMIND_CONCURRENCY_TESTS=1 LINKMIND_CLAWBOT_UI=1 LINKMIND_CLAWBOT_MEDIA=1 \
LINKMIND_CHROMIUM="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" \
JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw test -Dtest=ClawBotTest,ClawBotDatabaseTest
```

[协议测试](../../backend/src/test/java/com/linkmind/channel/clawbot/ClawBotTest.java)覆盖登录请求、错误码、媒体上传下载与撤权。[数据库测试](../../backend/src/test/java/com/linkmind/channel/clawbot/ClawBotDatabaseTest.java)和[浏览器回放](../../scripts/replay-clawbot-ui.mjs)验证扫码、配对、隔离、去重、私人助手、多附件预览与播放、历史检索、撤权、手动发送和解绑。真实微信版本的入口可用性、扫码、媒体投递与手机收件需要另行实测。
