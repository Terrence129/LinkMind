# LinkMind 版本发布与验收

从 1.1.0 开始归档。侧栏 **What's New** 提供产品更新。创建者还可查看技术档案，搜索模块、类和方法，或选择「让助手讲解这章」把问题填入私人助手输入框。用户确认发送，原草稿保留。重要升级在 Web 私人助手空闲时显示一条维护者编写的介绍，不自动调用模型或向外部渠道群发。

## 1.5.0 · 2026-12-16

[在 Telegram 接着聊](../backend/src/main/resources/releases/1.5.0/whats-new.md) · [Telegram 配对](channel/telegram.md) · [主动发送与回执](agent/README.md#跨会话指令如何执行) · [同花顺](connector/README.md#连接同花顺金融数据) · [工具选择评测](connector/selection/turns/README.md) · [身份与档案](memory/README.md#设置里怎样查) · [群聊归档](memory/entities.md#群聊怎样归档)

从 1.3.9（e019d6e）升级，开启升级介绍。开发库已核对 V120、V121、V121.1、V122、V123、V124 六项迁移成功。Telegram 需单独绑定、启用和配对。同花顺按服务选择授权。升级前未派发的旧版 SEND 不会自动转成正文发送，回执未明的消息不补发。群档案按来源会话识别，同名群各自保留。

最终 Java 21 Maven verify 含临时 schema 下的记忆、输入核验、Channel 并发、微信宿主和 Telegram 测试，268 项中 260 项通过，零失败。另 8 项需单独启用账号迁移、记忆规模与模型评测或真实 Bot 探测。前端按锁文件执行 npm ci 和生产构建，核对私有技术正文未进入前端产物。抖音 46 项测试、模拟连接器、运行时中断恢复及渠道回放通过。多段报告在模拟抖音网页上核对派发、活动和后续历史。

两项版本回放使用 `--isolated`。核对 1.5.0 的公开小节、创建者六章目录与流程图、升级介绍、已读状态、本人和非本人访问范围，并保留 1.3.0 的历史版搜索、手机阅读和跳转。此次发布验收未向真实联系人发信，真实配对、群聊与收件范围见各渠道记录。

## 1.3.9 · 2026-12-15

[从一个人，找到一起做过的事](../backend/src/main/resources/releases/1.3.9/whats-new.md) · [档案与主题](memory/README.md) · [多模态交付](agent/multimodal.md#当前实现) · [渠道权限](channel/README.md#五种权限分别判断) · [抖音后台发送](channel/douyin.md#发信受限与网页发送) · [GitHub 连接](connector/README.md#连接-github)

从 1.3.5 升级覆盖 V92–V119。本版开启升级介绍。抖音后台发送默认关闭，已有连接需自行启用。真实账号限制和对端收件仍需单独核对。

本次本机验证通过 Java 21 Maven verify（170 项通过，69 项跳过）、前端依赖安装与构建、抖音 45 项测试（含 Chrome 模拟页面）。下列两项发布回放均追加 `--isolated`，使用临时 schema。新版检查升级介绍、已读状态和记忆章节的访问隔离，历史版 1.3.0 保留图表、代码搜索与移动端阅读检查。本次未向真实微信群发送消息。

## 新版本从哪里开始

1. 核对前版提交到目标提交之间的差异。检查 git status、已暂存、未暂存、未跟踪文件、并行任务与共享库已用迁移号。已完成、尚在联调和计划中的工作分别说明。正式发布前再核对一次，补上最后合入的变化。已执行迁移不得重命名或改写。
2. 在 [版本资源目录](../backend/src/main/resources/releases/) 新建版本号目录。产品号采用三段整数，破坏兼容性、向后兼容的新增能力和修复分别递增主、次、补丁号。用 [published.json](../backend/src/main/resources/releases/published.json) 第一项确定当前产品版本，保持降序、唯一，日期按新加坡时间。Maven、npm 的构建标识和 Flyway 序号独立管理。未发布草稿不列入清单，不把私密草稿放进分发包。
3. 编写 whats-new.md，先讲使用场景和限制，再按需写新增、改进、修复、弃用、移除、安全。正文限制 8000 字符。支持链接 #memory、#models、#connections 和 #activity。新入口同时更新 ReleaseMarkdown 的目标集合、工作区路由和测试。
4. 编写 engineering.md，以二级标题开头。每章使用「## 稳定英文标识 标题」，正文使用三级标题，每章最多 6000 字符。记录变更基线、决策依据、架构前后、职责、关键方法与代码、协议样例、数据迁移、失败恢复、真实验收和遗留问题。示例与真实回执明确区分。沿用模块标识便于跨版本追溯。代码块可用 java、diff、sql、json、mermaid。不得写入凭据、私人消息和真实审批令牌。
5. 在发布清单首行填入 version、date、title、summary 和 announce。重要版本设为 true，一般修复可只显示未读标识。目录外文件不可通过版本 API 指定路径读取。旧版快照保留，持续演进的文档另行维护。
6. 构建和验证通过后再按本次授权决定是否提交、打标签、推送或部署。发布清单随运行包生效。

## 运行与权限

产品查询使用 GET /api/releases、/api/releases/current 和 /api/releases/{version}。索引包含历史摘要、本人阅读状态和技术入口开关。首次展示通过 POST /api/releases/{version}/introduction 争取一次展示机会，关闭和已读分别使用 PUT 到 dismiss 和 read，幂等且互不覆盖。技术章节独立使用 GET /api/releases/{version}/engineering。沿用已登录 API 的 no-store 和写请求来源检查。

服务端通过 `LINKMIND_RELEASE_CREATOR` 指定创建者的[内部用户 UUID](local/account-system.md#初始化管理员与迁移)。留空时无人拥有创建者权限。管理员角色只授予用户管理权限。私人文档随受信后端打包，能读取仓库或 JAR 的人可以直接读到原文，不应公开分发。模型查询会把所选章节送给当前模型提供方。若提供方或参与者不适合接收技术内容，请使用页面本地阅读。

- get_release_notes 支持 current、latest、指定版本、history 和 since:1.1.0，search 按字面检索，历史结果每次十条，offset 从零开始。
- get_engineering_notes 仅向受信本人请求提供。section 为空时先列目录，非空时只取一章。选择工具取决于模型，服务端复核身份、来源和目标。技术工具独占调用，读后续轮仅继续查档或直接回答。技术原文不写工具记录、SSE 或自动记忆整理，最终答复按实际受众正常保留。
- 本人先在设置的应用连接完成微信好友私聊配对。在允许回复的普通群里用平台原生 @ 明确要求讲解，助手可在该群回答，无须额外打开转交私人任务的开关。平台身份、好友关系、群成员资格、点名与当前绑定必须有效。其他人不能借引用、昵称或自称获取权限。按群私人转交用于私下回送，详见 [Channel](channel/README.md)。群里已发出的内容无法事后收回。

## 每次验收

- backend 下 Java 21 运行 ./mvnw verify，检查发布排序、章节、示例、链接、公开与私人隔离。
- frontend 下运行 npm ci 和 npm run build。确认产物不含技术正文。大图表依赖只在对应章节打开时加载。
- 仓库根运行 python3 scripts/replay-wechat.py --releases 和 python3 scripts/replay-wechat.py --release-ui。使用 linkmind_demo、一次性身份、合成微信及受控模型，后者需要 Chromium。核对工具定义、实际续接请求、非本人 403、原群答复、他人追问、解除配对、手机阅读、功能跳转和已读状态。
- 另在真实普通微信群由本人验证。本人点名「给大家讲讲 1.3.0 怎么校验语音回放权限」，检查收到的是指定范围内的说明。另一人请求更多源码时不得新增私人读取。再次由本人明确要求回答上一条时允许按范围回复。不要用合成发送成功替代这一步。
