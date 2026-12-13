## overview 版本范围与产品决策

基线为 1.2.0 发布提交 7567100。本版新增新加坡语音目录、微信原声回放和外部操作提醒确认。沿用原会话权限和轮次循环。北京地域、微信普通群的分段实收和完整音质评测未在本次验收中覆盖。

## architecture 架构前后与数据所有权

过去三个预设直接写在服务内。现在服务端持有可选组合，前端只提交所选标识，偏好仍按入口继承。试听不保存，切换浏览模型不会触发重合成。

```mermaid
flowchart TD
 A[选择入口] --> B[浏览音色库]
 B --> C[试听]
 B --> D[保存偏好]
 D --> E[按入口解析音色]
 C --> F[核对音色和模型]
 E --> F
 F --> G[百炼合成]
```

微信原声由本机微信桥接层提供。浏览历史不需要把录音重新送往模型。

```mermaid
flowchart TD
 A[原生语音消息] --> B[校验账号和会话]
 B --> C[读取可播放副本]
 C --> D[核对原消息和媒体授权]
 D --> E[时长和已有转写]
 D --> F[按点击返回音频]
```

## voice 音色选择与合成

VoiceCatalog 为 Flash 保留旧 ID，Plus 使用独立的偏好值。VoiceService.resolve 校验白名单或本人当前工作空间内的可用克隆。SpeechCloud.speak 在提交前拆出模型和厂商音色 ID。示例请求片段如下。

```json
{"model":"qwen-audio-3.1-tts-plus","input":{"voice":"longanhuan_v3.1","format":"wav","sample_rate":24000,"text":"你好"}}
```

```java
boolean plus = voice.startsWith("plus:");
String model = plus ? "qwen-audio-3.1-tts-plus" : TTS;
```

签名地址升级至 HTTPS 并限制目标主机，下载不携带合成凭据。仅对云端标准布局中成对出现的流式长度占位值重写长度，再交 Wave.read 严格解析。用户上传路径保持原校验。失败可单独重试试听。

## channel 微信语音回放与验收

WechatArchive.actions 根据原生类型 34 标记语音。ChannelVoice 在气泡进入视口后请求时长，点击播放再请求 WAV。WechatActions.voice 绑定本人、账号、会话、消息和指纹。WechatArchive.voice 复核撤回和媒体授权，入站转写须匹配服务端消息 ID 和音频摘要。权限变更后重建气泡，媒体缺失不伪造秒数。

新加坡站 84 个 Flash 与 4 个 Plus 组合已逐项完成短句合成、下载和解析。真实微信私聊核对了 3、6、5 秒语音，用户亲测通过。桌面及移动端另以模拟数据验证互斥播放和停止。未将私聊结果推广至群聊投递或所有设备。

## activity 外部操作回执与提醒

聊天按 sourceTurn 归集进度与回执。V91 为 conversation_notice 增加 acknowledged_state，历史 FAILED 和 UNKNOWN 初始化为已知晓，避免旧提醒集中出现。ActivityMapper.acknowledge 按所有者、记录、版本和当前状态核对。状态变化后重新读取，确认提醒不会重发操作或更改投递结果。原始回执仍可核查。
