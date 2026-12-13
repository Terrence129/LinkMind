## overview 从音色选择到本轮说法

基线为 1.3.0 发布提交 3696bdd。此前选对方言发音，仍可能读出普通话句式。本版让模型在生成说稿前拿到目标方言和口语要求，保留逐字朗读的例外。沿用同一轮次循环，无需额外的改写请求。

## voice 说稿、合成与文字副本

### 本轮选择

VoiceMapper.replyScope 按本人和轮次查找可用会话。VoiceReplyTool 依据生效音色生成方言选项。以下为 reply_format 参数示例。

```json
{"mode":"VOICE","textCopy":"DEFAULT","allowSplit":false,"dialect":"广东话","tone":"轻松自然"}
```

工具校验选择和权限。语音回执中的 NOT_SENT 表示尚未发送，scriptGuidance 引导模型直接写口语说稿。文字副本遵循已存偏好或本轮明确要求。展开转写不触发发送。

### 合成与兼容

SpeechCloud.speak 接收说稿、音色和本轮风格。SpeechStyle 从 dialects.properties 加载音色家族与方言代码。Flash 多语种预设使用 language_hints，Plus 和克隆音色使用 instruction。超出范围的组合会被拒绝。WechatVoiceDelivery.render 分段时传递完整计划，沿用原有授权。回执沿用已有 JSON，历史记录缺失的方言和语气按空值读取，无数据库迁移。

### 验证边界

本地测试覆盖方言参数、说稿指引和文字副本选择。已有微信样本确认广东话选择生效，也暴露了说稿句式问题。改动后的自然度、Plus 和各地口音仍需实际试听。
