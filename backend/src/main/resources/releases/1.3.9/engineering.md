## overview 从一条消息到一次可核对的经历

### 版本范围

基线为 1.3.5 发布提交 c8b01f9。包括截至 028c3a7 的 20 个提交及本次发布批次。此前在多个会话中追踪一件事，需要分别查消息、记忆和发送结果。本版保留三者各自的来源，按对象和主题组织阅读。认出一个人、获准在群里回答、成功向对方发送，分别核验。

### 迁移顺序

V92 保存定时文字，V93 引入媒体。V94–V105 覆盖渠道观察、本人追问、持续接待、监听进度、历史缺口、探索与身份依据。V106–V114 增加主题经历、渐进档案、重置边界、快照学习、档案查证和自我介绍核验。V115–V119 依次处理引用回复、渠道发送详情、整理依据、引用摘要和具体引文的作者。本机 linkmind_demo 已记录 V119 成功。升级按 Flyway 顺序执行，保留既有迁移和回执。

## memory 把发言人与被介绍的人分开

### 为什么一条经历能出现在多份档案

假设甲说「乙来做海报」。甲是来源作者，乙是文字提及，做海报是陈述内容。仅凭这句话无法确认哪个账号属于乙。MemoryOrganizer.processNext 准备候选和参与者，结合已有依据整理。允许审阅后不写新认识。memory_job.covered_by 和 reviewed_version 记录覆盖关系与审阅版本，不能据此读取其他来源。

### 失效与纠错

V115 让带选区的用户回复也能作为纠正依据，只取用户自己输入的正文。V117 分开计算发言人和提及。V119 把作者引用限制在具体修订，下面是 memory_profile_speaker 的核验片段。

```sql
AND p.source_id=s.source_id AND p.source_version=s.source_version
AND memory_origin_passage_visible(t.owner_id,p.source_id,p.source_version,p.quote)
```

撤源后重新检查可见依据。独立来源仍可支持其他认识。重置使用 V111 的清除时间边界。目录先分页，打开档案才核对详情。检索速度和人物归并准确率需要分别测量。

## media 读取材料与交付成品

### 输入和产物

Web 附件由媒体模块持有，RequestContext 组织给模型的图片。ConversationContext.Source.attach 在会话锁外补充当前请求所需的临时材料。read_material 按页、行或时间读取。run_python 负责受限分析，create_document 生成可下载文件。渠道引用须回到原会话定位，读取授权和成品接收人分别核验。

### 改图示例

以下为 create_image 参数示例，前一步已在当轮读到一张获准使用的图片。

```json
{"prompt":"保留海报文字，把背景换成浅蓝色","attachment":"current_image","quality":"high"}
```

ImageCreation.request 按模型支持范围检查质量。工具返回成品后仍需核对渠道发送结果。长视频仅抽帧，Office 文件重新打开不代表版式已逐页检查。云端生图和真实渠道交付仍需单独验收。

## channel 本人指令、定时发送和抖音恢复

### 从哪个入口发给谁

ChannelInbox 核对来信身份和会话，原生点名或本群助手消息引用可用于识别本人交办。引用正文只作为资料。本人明确要求直接发送文字时核对目标和授权，要求先审稿时保留待确认状态。固定文案到期后可直接排队，沿用原始渠道约束。V118 的 quote_digest 支持发送后核对引用，不能代替原文。

### 网页提交后的未知状态

V116 的 douyin_background 默认关闭，send_detail 保存发送详情。DouyinActions 处理人工接管与操作，WebSender 核对登录账号、目标和草稿，Journal 记录提交。SDK 曾出现 3 / 10509 拒绝，网页路径需主动启用。已提交却缺少可靠关联时保留未知，等匹配的迟到回执，避免重启后重复发送。模拟页面已覆盖延迟确认和重启。真实账号扫码、对端可见性和长期登录仍待验证。

## runtime 模型输出和连接失败

### 输出过滤

DeepSeekText.accept 暂存跨流事件的标记前缀，过滤正文内的 DSML。只有结构化 tool_calls 能提出调用。Session.Message.text 读取旧助手消息时去掉孤立结束标记，保留原始修订摘要与执行证据。

### 连接前检查

AppCatalog 以 requiresOAuthClient 标注需预注册的服务。设置页按完整地址检查本机配置。ConnectorOAuth 启动时重新核对服务声明和配置，启动失败保留旧授权。配置存在不能证明凭据有效。GitHub 仍需本人在授权页完成登录。
