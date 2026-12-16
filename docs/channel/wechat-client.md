# LinkMind 内置微信客户端

> 我在 LinkMind 打开「聚会群」，看见小王刚问能不能改到四点。助手正在准备回复。我点「我来接管」，引用小王的消息说“先别改，我来确认场地”。等我把事情说清楚，再让助手继续接待。

**已定范围 · 方案 B**　只启动 LinkMind，就能在「侧栏 → Channel → 微信」登录助手的独立微信号、浏览好友和群聊、查看聊天记录、手动发送并接管会话。**本人可随时交还，当前会话空闲 30 分钟后助手自动接回。** 用户无需另装或打开 Agent WeChat、导出密钥或编辑配置。好友关系管理、建群和踢人、朋友圈、音视频通话、表情商店不在本次范围。

**已定交付方式 · 2026-12-13**　退役独立 Agent WeChat 应用和外接服务。LinkMind 随包携带固定版本的 Agent WeChat 原生程序 `wx`，由 Spring Boot 按需启动 `wx serve`。用户只安装、启动和更新 LinkMind，仍能用 Agent WeChat 提供的微信协议、登录、历史、媒体和收发能力。独立桌面端、全局 CLI、OpenClaw、Tauri 和参考仓库都不参与正式运行。开发时仍可对照上游源码，升级随 LinkMind 发布。

**Agent 读取能力。** 客户端没有朋友圈时间线。本人可让助手按需读取[可见头像、朋友圈正文和图片](README.md#个人头像)。保存的昵称、别名和签名走好友资料授权。获准的后台探索只记文字，设置与验证结果见[社交探索](../memory/exploration.md#完成度与证据)。

[产品决策 D04、D09、D14](../product-decisions.md#决策台账)界定产品范围，[Channel](README.md)定义身份、授权和交付，[秘书行为草案](secretary.md)讨论助手怎样参与。这里按本机、一位 LinkMind 用户选用一个助手微信号设计。**正式运行已切换到内置组件。** 旧版用户先备份、迁入、核对实收，再决定卸载。本文区分代码、离线验收和本人实测。

[实现进度](#已经实现了什么) · [登录与身份](#怎样把微信连进来) · [聊天窗口](#怎样查看和发送微信) · [人工接管](#我来接管以后谁能发言) · [服务与迁移](#怎样随-linkmind-运行并保留旧数据) · [接口与数据](#怎样接到现有系统) · [安全核查](#上游安全核查) · [退役验收](#怎样验收)

## 已经实现了什么

2026-12-13，目标为 macOS Apple Silicon。下面的入口都在 LinkMind 仓库。普通构建允许不带微信资源，此时页面会提示组件缺失。交付微信版本使用[构建和迁移手册](../../channels/wechat/README.md)。

| 用户操作 | 代码与边界 | 验收依据 |
| --- | --- | --- |
| 启动 LinkMind | [构建](../../channels/wechat/build.py)固定源码、补丁和锁文件。[进程](../../backend/src/main/java/com/linkmind/channel/wechat/WechatProcess.java)验证摘要、能力、监听地址、PID 和存储身份，使用私有目录和随机端口 | 真实原生程序、空白目录。未使用已登录账号 |
| 连接助手号 | [账号页](../../frontend/src/WechatDevice.tsx)调用 [设备管理](../../backend/src/main/java/com/linkmind/channel/wechat/WechatHost.java)，确认身份才授予账号级读写令牌。新绑定默认关闭接待、记忆和主动联系 | [模拟扫码与真实数据库](../../backend/src/test/java/com/linkmind/channel/wechat/WechatHostTest.java)，手机授权由本人验收 |
| 查目录、翻历史 | [列表](../../frontend/src/ChannelView.tsx)、[消息](../../frontend/src/ChannelMessages.tsx)和 [ChannelBrowser](../../backend/src/main/java/com/linkmind/channel/ChannelBrowser.java)按账号和会话隔离。会话查找覆盖已加载页，可以继续加载更早记录 | 合成资料和浏览器回放。目录、头像和旧附件覆盖范围以实际 Profile 为准 |
| 本人发言 | [输入框](../../frontend/src/WechatComposer.tsx)、[消息操作](../../frontend/src/ChannelActions.tsx)和 [发送接口](../../backend/src/main/java/com/linkmind/channel/wechat/WechatActions.java)支持文字、成员提及、图片、文件、引用、转发和收藏。仅发言操作接管实际目标 | 以操作标识回查。平台接受和对端实收分开。未决消息不自动重发 |
| 接管、续期、交还 | [控制权](../../backend/src/main/java/com/linkmind/channel/ChannelControl.java)和 [V86](../../backend/src/main/resources/db/migration/V86__channel_control.sql)保存每个会话的交接历史。接待、事项和主动联系提交前按同一连接锁复核 | [合成回放](../../scripts/replay-wechat.py)验证过期、迟到、并发和隔离。交接记录在目标聊天窗口 |
| 迁入旧版 | [离线准备](../../channels/wechat/migrate.py)备份和验证单个托管账号，[导入](../../backend/src/main/java/com/linkmind/channel/wechat/WechatMigration.java)匹配原绑定、版本和游标。原件不变 | 只在合成目录演练。未迁移个人资料、卸载或修改旧应用 |

## 怎样把微信连进来

打开 Channel 就能看到当前微信号、连接状态和助手是否在工作。三件事分开显示，用户可以只登录微信，先手动聊天。

| 本人操作 | 页面应该发生什么 | 系统以什么为准 |
| --- | --- | --- |
| 首次点击「连接微信」 | 提示“请用助手的微信号扫码”。显示二维码、等待手机确认、已过期或重新扫码。刷新页面能继续当前登录 | 由后端准备本机微信服务和账号资料。按同一次登录操作获取当前二维码，过期换码，取消后旧结果不得重新绑定 |
| 手机确认 | 显示实际头像、昵称和可核对的账号标识。显示同步进度，先列出已找到的好友和群，无需等第一条来信 | 重新核实微信身份和在线状态。扫码成功、目录可用、正在自动接待分别判断。扫错号能退出，不把旧授权带过去 |
| 在「助手设置」开启需要的能力 | 可选择回复模型、思考强度、联网、接待对象与回复范围，以及历史、媒体、主动联系、关注和记忆权限 | 沿用[微信回复设置](README.md#微信回复设置)和[五种权限](README.md#五种权限分别判断)。新连接默认只供本人使用，开启前展示会影响哪些人。已核实的原连接尊重原有选择 |
| 需要从本人微信指挥助手 | 在与本人微信的私聊生成配对码，用本人微信把配对码发给助手，成功后显示「已验证本人」 | 配对验证的是发指令的人。只有通过验证的本人私聊才接入网页私人助手的同一个 `MAIN` 会话。本人在群里的指令仍看该群授权 |
| 关闭网页，再从手机发来消息 | 后端运行且授权有效时，助手仍能工作。回到页面能看到当前状态、消息与结果 | 微信登录、后台接待和浏览器会话各有生命周期。模型暂不可用时提示自动接待受限，本人仍可手动聊天 |

**三个身份要看得见。** LinkMind 登录用户拥有这条连接。助手微信号是对外发送者。配对的个人微信号是本人从手机进入私人助手的入口。用助手微信号扫码不会导入个人微信号的历史。本人在网页手动发出的消息，对方看到的依然是助手微信号。

## 怎样查看和发送微信

**入口建议。** 沿用现有「Channel」，连接后默认进入聊天列表，账号和权限放在同一页的「助手设置」。桌面左侧列表、右侧会话，窄屏依次进入并可返回原位置。「活动」里的来信、请示和发送记录可跳到对应消息。私人助手和普通聊天的列表保持原样。

| 区域 | 本人看到什么 | 关键交互 |
| --- | --- | --- |
| 会话列表 | 好友或群、名称、最近消息、时间、[Agent 未读数](README.md#agent-已读与未读)、接管状态 | 搜索会话，从联系人或群目录打开还没有消息的对话。同名时可核对头像、成员和稳定标识，发送目标不随列表重排变化 |
| 会话顶部 | 当前会话、对外使用的微信号、助手正在处理或本人接管至几点 | 点击「我来接管」可先阻止助手发言再打字。仅打开、阅读或起草不会发起接管。接管期间可点「继续接管」或「交还助手」 |
| 聊天记录 | 作者、时间、原生引用、Emoji、表情包、撤回、附件、Agent 输入占位及发送进度。本人手动和助手自动发言在本地分别标注 | [消息流与操作栏](README.md#消息流与操作栏)沿用 LinkMind 现有样式。向上翻页保留阅读位置，底部跟随新消息。翻看旧记录时提示有新消息。允许在本会话查找和跳到原文，找不到时说明原因 |
| 输入区 | “以助手微信号发送到「聚会群」”、引用预览、提及对象、附件和正文 | 建议支持文字、原生引用、群内选择成员 @、图片和文件。本人手动回复、转发和收藏都在点确认后执行。Agent 在私人入口的直接执行授权内不需要逐次确认。失败保留可编辑草稿，结果不明时提供「核对状态」 |

**手动发送和委托助手发送分开。** 在微信输入框打“帮我看看明天的日历”，会把这句话发给当前会话。要让助手执行，回到私人助手或已配对入口。手动操作只使用当前登录本人的权限，无需打开助手的主动联系或免审核发送。模型工具、外部来信和后台任务都不能调用本人的手动发送入口。

**浏览与授权分开。** 本人通过自己的有效连接查看该微信号实际保存、允许本人访问的记录，包括未点名消息。查看本身不触发模型、事项、记忆提炼或微信已读。Channel 只在 Agent 看到具体来信后移除该条未读。单独的「标记微信已读」按微信版本核对，不改变 Agent 的阅读记录。后续助手要使用这些内容，仍按当时的来源、历史权限和实际读者核验。聊天页只显示微信中实际存在的消息及明确标注的本地状态，私下请示、未发草稿、工具回执和思考过程留在私人侧。

**信息缺失时仍能判断。** 新资料目录可能只有登录后的消息。部分同步显示“部分记录暂不可用”，保留上次可靠目录。退群、好友关系失效或身份无法确认时禁止发送，仍有权查看的旧记录可只读。语音、视频或其他暂不支持的内容要显示类型和可用状态。未关联到 LinkMind 发送凭证的本号发言标为“本账号发出，来源未确认”，不能猜是人还是助手。

## 我来接管以后谁能发言

**已定。** 接管只影响选中的好友私聊或群聊。接管时开始计时。本人每次在该会话编辑、发送或点击「继续接管」，都从那次操作再计 30 分钟。本人可提前点击「交还助手」。到期自动交还，助手按届时仍有效的权限工作。群友来信、浏览记录、页面轮询和在别的群发言都不延长时间。

以聚会群为例，14:00 接管，14:08 本人手动发言，页面显示“你已接管，14:38 自动交还”。14:18 群友再次 @ 仍由本人答。14:38 如果本人没有继续操作，助手自动接回。如果本人在 14:37 修改了草稿，自动交还时间改为 15:07。

**交互建议。** 后端按确认收到本人操作的时间更新到期点。编辑时只合并上报活动信号，不上传草稿内容，临近到期立即上报。到期前提醒，网络中断时提示续期未确认。重新联网后先取最新状态，保留草稿供本人决定。

```mermaid
flowchart LR
    A[按现有权限接待] -->|我来接管| B[本人处理]
    B -->|编辑、发送或继续接管| C[重新计时 30 分钟]
    C --> B
    B -->|提前交还或空闲满 30 分钟| D{当前允许助手接待吗}
    D -->|允许| A
    D -->|已关闭或已撤权| E[保持静默]
    E -->|本人手动接管| B
```

| 场景 | 对当前会话的处理 |
| --- | --- |
| 只是打开看看 | 自动接待维持原状。助手正在准备回复时显示进度，不对外发送草稿 |
| 点「我来接管」 | 后端确认后显示“你已接管，助手暂停在这里发言”。若直接写好第一条，按钮为「接管并发送」，先取得控制权再发送。消息操作栏的手动回复、转发也在确认时对实际发送目标执行同一检查。发送失败仍保留接管 |
| 接管期间又有人 @，或本人从另一个入口要求助手发到这里 | 微信保留真实来信，助手不在此回复。指向这里的主动通知、事项外发和群内本人指令回送同样暂停。只在私人侧向本人说明已接管，不改投其他会话。本人手动发送不受影响 |
| 已有事项正在关注这个群 | 仍可按原授权观察和私下汇报，不能借事项向本群发言。若被接管的恰是配对私聊，发往该私聊的自动提醒同样暂停，本人仍可在 Web 查看。其他群和事项继续运行 |
| 关网页、重启或换浏览器 | 原到期时间保留。未到期继续由本人处理，已到期则核对连接后恢复。另一个标签页操作时先检查版本，旧页面不能夺回控制权或发出过期草稿 |
| 点「交还助手」或到期 | 两种方式经过同一检查，只处理恢复后的新来信或新委托。旧回复、旧请示、接管期间的积压都不补发。关闭的权限保持关闭。响应丢失时先回查实际状态 |

### 助手和本人同时点发送怎么办

以**后端记录派发的时刻**划界。提交前后可能有网络延迟，界面只承诺自己能证明的结果。

1. **本人先接管。** 同一事务内锁定当前连接和目标会话，核对版本，写入接管人和新版本，使该会话旧的待发、请示及尚未完成的自动发言失效。后到的模型结果也过不了派发校验。其他会话版本不变。
2. **助手先取得派发资格。** 这条消息可能已发出。展示正文、目标和回执状态，保留人工草稿，暂停这一次「接管并发送」的发送部分。查清后让本人决定是否仍发。接管不承诺撤回已经发出的消息。
3. **手动发送时丢失响应。** 每次发送操作使用同一操作标识核对。双击、刷新和重连都回到原记录。只有明确失败后本人重新提交，才创建新操作。上传完成后等待发送回执，成功后显示「已发送」。
4. **交还时有延迟事件。** 以交还生效时间为界，手动交还用服务端确认时间，自动交还用原到期时间。交还前记录的来信即使延迟处理也不补答。恢复后，助手可在已有历史授权内参考本人刚才公开说过的话，避免重复询问。未授权时不把整段聊天塞进模型。
5. **到期恰逢本人继续输入。** 以服务端时间、同一会话的接管版本和预期到期点为准。续期先成功，旧计时任务失效。交还先成功，旧页面必须重新确认接管才能发送。恢复一次只写一条记录，注明手动或超时。

聊天窗口的「接管」作用于整个目标会话。向私人助手说“这次订场地我自己来”时，模型按上下文理解这项委托，沿用[事项改向与接管](../connector/external-interactions.md#4-如何持续跟进)。不能凭一句示例话术停掉整群，群友也无权切换控制权。

## 怎样随 LinkMind 运行并保留旧数据

**只有一条正式运行路径。** 页面经 LinkMind 后端访问随包的 `wx serve`，再由它连接微信。 Rust 服务继续负责微信协议、登录、同步、Profile（账号资料与聊天记录）和平台发送。Java 负责用户归属、控制权、授权与派发。前端沿用 LinkMind 的 React 工作区。前后端保持独立构建，微信未启用时不要求本机安装微信组件。

| 操作或故障 | 本机行为 |
| --- | --- |
| 全新安装 | 发布包按目标系统和架构携带固定版本的 `wx`，校验来源、摘要、执行权限和支持的能力，附[上游声明](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/LICENSE)及[第三方清单](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/cli/THIRD_PARTY_NOTICES.txt)。只为实际开放的媒体处理配套依赖。参考[抖音服务的托管方式](../../backend/src/main/java/com/linkmind/channel/douyin/DouyinProcess.java#L94)，使用随包绝对路径。缺件或校验失败时仅微信不可用，不下载替代程序、不退回外接模式 |
| 首次连接或重启 | 首次连接时按需启动。此后对仍应在线的账号恢复服务，即使助手接待关闭也可保持手动聊天。绑定本机回环地址，使用应用安装目录之外的私有数据目录。通过标准输入传入控制凭据，子进程只继承必要环境。用 `/v1/status` 校验版本、能力、进程、目录及实例归属 |
| 端口已占用、子进程意外退出 | 不接管陌生进程，不让两个服务同时写同一 Profile。冲突时提示处理已有连接。只对自己启动的服务有限次退避重启，仍失败则允许本人重试。普通对话、记忆和其他应用继续可用 |
| 关网页、停助手接待、停后端 | 关网页不改变微信连接。停接待仍可手动聊天，独立授权的事项另行控制。停止后端时核对进程 ID、服务 ID 和本次启动标识，只关闭自己的子进程，保留登录资料和待核对记录 |
| 临时掉线或登录失效 | 短暂断线按原账号续读。需要手机确认时显示「重新登录」，暂停发送，草稿不自动发。事件位置失效时按[既有权限回查](README.md#入站接纳与分发)，保留缺口提示后续收新消息 |
| 断开、退出或移除 | 「断开」暂停连接并保留登录资料，等待主动恢复。「退出微信」另行核对微信退出结果，停止自动登录。「移除连接」解除 LinkMind 绑定、清除当前展示，保留历史凭证。删除本机文件和清除登录凭据需要独立的明确操作 |

### 老用户怎样迁入并卸载独立应用

先按照[本机迁移步骤](../../channels/wechat/README.md#迁入旧连接)准备离线副本，再点「迁入 LinkMind」。可以关闭页面暂不迁移。暂不迁移保留原件、提示当前微信未迁入，其他功能照常使用。需要继续用旧服务时保留原版或回退。新版不同时维护外接和内置两种接待方式，也不自动卸载程序、注销账号或删除数据。

1. **盘点并停写。** 核对原服务版本、资料路径、账号、配置的外部调用方、未决发送及启用的能力。暂停 LinkMind 新派发，核对已提交操作。由原管理者停止独立服务及自动拉起机制。确认没有写入者后，一并备份服务数据目录（含注册信息、`control.sqlite`、凭据、媒体与回执）、全部相关 Profile 和 LinkMind 连接、会话、配对、授权、订阅、接管期限及事件位置。外置目录单独核对。备份含敏感数据，限制访问。
2. **隔离验证副本。** 原件保持不变。先断开对外网络，防止副本恢复登录、发送队列或写回原路径。核对目录引用不指向原件，校验服务存储身份、`accountId`、`ownUsername`、历史和附件抽样、待核对操作及事件连续性。外置 Profile 无法独立复制、混有其他账号或仍有未决发送无法对账时，停止切换并列出原因。重新扫码不等于迁移成功，无法证明连续性时不带入旧授权、游标或待发。
3. **隔离旧访问权。** 在副本上使用新控制凭据，核对并撤销随库带入的旧 API 令牌，按账号和用途重发。确认旧 CLI Key 不能读取或发送。旧应用的其他调用方不会自动获得 LinkMind 权限。只在确认原连接连续时保留本人配对、有效授权、接管期限和原游标，不重新调用会跳到最新事件的首次开启流程。
4. **单独切换。** 确认只有新服务写入、只有 LinkMind 接待，再开放联网。核对登录、好友和群、历史附件、收发和回执，记录切换前后最后一个事件及未决操作。发现缺口时暂停受影响的自动动作并提示本人。完成下方退役验收后才提示可以卸载独立应用，卸载不清除备份。
5. **失败回退。** 先停止新实例。尚未对外操作时恢复原版及配套备份。已有新消息或派发时，保留新记录，按原操作标识对账，补齐增量再恢复。不能将升级后的资料直接交给旧程序，也不能重放旧队列。回退期间仍只允许一个写入者。

**退役时同步清理。** 正式运行移除 `AGENTWECHAT_CLI_KEY`、`LINKMIND_WECHAT_PORT`、`LINKMIND_WECHAT_OWNER`、`LINKMIND_WECHAT_ACCOUNT` 的依赖。归属从已认证用户及持久绑定取得，不能让另一用户接收旧连接。同步更新设置页、空状态、错误文案、启动文档和助手能力说明。回放脚本改用受控测试配置，保留模拟服务能力，正式包不接受任意服务地址。保留历史迁移文件、来源标识和上游许可。

## 怎样接到现有系统

**复用现有入口。** `GET /api/channel/inbox` 和 `GET /api/channel/threads/{id}/messages` 已经负责列表和正文，`GET /api/channel/threads/{id}` 仍返回活动。现有 `POST /api/wechat/threads/{source}/actions` 要求有源消息，新增主动手写入口时共用派发检查及操作记录，不伪造引用。服务地址、凭据和有效账号统一来自后端当前受管实例。实例变化时废弃旧连接与流，核对身份后按原游标续读。

### 由谁保管哪些数据

| 归属 | 保存与核对 | 边界 |
| --- | --- | --- |
| 内置 Agent WeChat 的 `wx` | 微信登录资料、联系人、聊天记录、媒体、原生发送任务和事件日志 | 只经受支持的 API 访问。LinkMind 不直接写 Profile，不额外全量复制聊天库 |
| LinkMind 后端 | 登录用户、服务归属、账号绑定、本人配对、会话 ID、助手权限与订阅、接管人和到期时间、操作来源和回执 | 复用 [Channel 连接与资源](../../backend/src/main/resources/db/migration/V58__channel_resources.sql)。在单个资源上维护控制权、版本和恢复位置。手动操作保存独立的操作标识、目标、内容校验值和必要凭证，不伪造模型轮次或入站消息 |
| Web 页面 | 当前账号和会话下的展示、输入草稿、阅读位置、发送进度 | 切换会话隔离草稿和迟到响应。注销、换号、断开授权时清理敏感视图、临时媒体和二维码。服务令牌、Profile 路径及后台管理能力不下发给页面或模型 |

**权限要分开校验。** [Channel 入口](../../backend/src/main/java/com/linkmind/channel/ChannelController.java#L29)通过 [AccountAccess.requireWorkspace](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L103) 核验登录身份并确保会话库就绪，再按用户 ID 核对微信连接。账号管理只开放给该连接的本人。日常读写使用限定账号和能力的凭据。页面查询和手动发送由后端独立校验，不依赖是否存在可用模型。新账号由 [WechatStore](../../backend/src/main/java/com/linkmind/channel/wechat/WechatStore.java) 在确认后写入，明确关闭助手权限，历史授权只随核验通过的原连接保留。

### 关键调用与校验

设备操作用 `/api/wechat/device`。本人发送、接管、成员、附件和操作回查走 `/api/wechat/threads/{source}/actions` 及其 `control`、`members`、`file`、`{id}` 子路径。下表对照上游契约。上游路径中的 `{a}` 由后端从当前绑定或本人发起的登录操作取得，页面不能指定任意账号、服务地址、文件路径或 HTTP 操作。

| 从哪里发起 | 复用 Agent WeChat 4.7.1 源码契约 | LinkMind 补齐什么 |
| --- | --- | --- |
| 微信账号页 | [登记账号和开始登录](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L3024-L3027)、[操作与二维码](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L2946-L2949)、[退出](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L3056) | 服务端保存本次登录的账号、请求标识和操作 ID。轮询登录状态，按 `qrGeneration` 取当前图片。仅本人可看，不缓存、不记录二维码。扫码登录独立于本人配对 |
| 会话列表与聊天窗口 | [会话和消息分页](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L3010-L3012)、[消息快照](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L1781-L1785)、[事件流](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L2965-L2966) | 保持现有活动接口含义。沿用已有浏览接口并补齐增量更新。用 `nextCursor` 翻页，`coverage.partial` 提示缺口。用 `asOfEventCursor` 衔接快照与变化，缺失时重新核对最新页。页面刷新不推进后台接待游标 |
| 消息变化 | [新增、撤回和更新](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/events.txt#L94-L112) | 按连接、会话和消息 ID 合并。撤回后更新原文、引用预览及失效草稿。沿用 [WechatMessage](../../backend/src/main/java/com/linkmind/channel/wechat/WechatMessage.java) 区分实时来信、历史回补和本号回声。界面可展示的消息不一定能唤醒助手 |
| 手动发送 | [引用与提及](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L319-L331)、[上传与发送](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L3074-L3081)、[按原操作查询](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L3000-L3001) | 复用 [WechatDispatch](../../backend/src/main/java/com/linkmind/channel/wechat/WechatDispatch.java) 的目标及载荷校验。重查好友或在群资格、原文、真实成员和附件所属账号。不能引用时保留原稿，不静默降为普通文字。本人操作与助手工具分开进入同一发送校验和回执处理 |
| 状态与来源 | [发送事件](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/events.txt#L146-L176) | 同一操作标识绑定原账号、目标和内容。相同标识不同内容拒绝。将操作与 `localMessageId` 或字符串 `serverId` 关联，回声先到和回执先到都只显示一条。`needs_review`、超时或凭证冲突显示“待核对”，按原标识读取结果，不重复提交 |

**接管检查放在哪里。** 在 [ChannelInbox.receive](../../backend/src/main/java/com/linkmind/channel/ChannelInbox.java#L109) 分开判断接待和已授权事项观察。接管期间不启动该会话的新自动接待。普通回复、[主动通知](../../backend/src/main/java/com/linkmind/conversation/notice/NoticeService.java)、[事项提醒](../../backend/src/main/java/com/linkmind/channel/wechat/WechatChannel.java)在取得派发资格时都复查目标会话的控制权和版本。手动发送也复查本人和接管版本。已派发的回执继续核对。接管不能借用全账号停用开关，否则会误伤其他会话。

**续期和恢复。** 在会话上持久化“到期时间 = 服务端确认的最近一次本人操作时间 + 30 分钟”。后台按到期时间检查，接纳新来信和派发前也核对，浏览器倒计时只负责展示。计时变更与交还使用同一会话的版本校验，过期工作不能在再次接管后生效。恢复只解除人工暂停，不授予接待、历史、记忆、联网或主动发送权限。保持[通用轮次循环](../backend-architecture.md#同一轮次执行契约)不感知微信协议和计时规则。

**怎样识别交还后的第一条来信。** 本机服务按[事件记录时间和游标](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L1277-L1281)判断。保留原接收游标，按序去重处理事件。以本机微信服务记录实时入站事件的 `createdAt` 与该会话最近一次交还生效时间比较，早于交还的事件不触发接待，等于或晚于交还的再核对授权。不能用网页显示时间、后台任务实际运行时间或消息正文中的时间。不要在单个会话交还时把整个账号的游标跳到最新。时钟、来源或事件连续性无法核实时标明缺口，暂停不确定的自动回复。

### 上游哪些实现可以复用

以本次快进拉取后的 [Agent WeChat main · 95a1232e（源码版本 4.7.1）](https://github.com/thisnick/agent-wechat/tree/95a1232ed4e0a531cbe1a45596921816dfe2ba66) 为依据。下表引用的是仓库代码和测试断言。未运行上游桌面端，未验证本机正在使用的微信服务版本。产品体验沿用[项目记录的 Dots 持续关注方式](../connector/external-interactions.md#接入与扩展边界)，让本人能离开页面、回看进展和修改委托。微信控制权及 30 分钟规则由 LinkMind 定义。

| 可定位的参考 | 支持的判断及取舍 |
| --- | --- |
| [桌面端启动和退出](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/desktop/src-tauri/src/hub.rs#L398-L546) · [端口冲突测试](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/openclaw-extension/src/native-host.test.ts#L79-L115) | 参考 `wx serve` 的凭据管道、父进程退出联动和实例核对。复用原生可执行文件，Java 承担本机管理，无需引入 Tauri、OpenClaw 或第二套助手 |
| [扫码界面](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/src/login.tsx#L152-L245) · [登录恢复测试](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/test/login-attempt.test.mjs#L53-L119) | 复用登录操作和换码机制。请求结果丢失时保持原请求标识与登录策略，刷新后续查同一操作，不能无限重复创建登录 |
| [客户端依赖](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/package.json#L1-L31) · [聊天记录](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/src/conversation-messages.tsx#L44-L90) · [翻页测试](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/test/history-paging.test.mjs#L5-L62) | 上游 React 客户端依赖内部工作区包和桌面 API。参考列表、引用预览、待发与历史合并，优先复用独立翻页逻辑。把读写入口换成 LinkMind 本人接口，避免整套客户端绕过授权 |
| [加载后标已读](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/src/session.ts#L735-L759) · [版本冲突测试](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/test/session.test.mjs#L296-L376) | 上游历史加载后会尝试清未读。LinkMind 按 Agent 实际阅读更新角标，单独操作微信已读时继续复用版本核对 |
| [发送及引用校验](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/src/session.ts#L1304-L1364) · [事件先到与丢回执测试](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/client-ui/test/session.test.mjs#L827-L890) | 核心断言是只提交一次、最终只保留一条消息、核对使用原键。接管与助手并发还需 LinkMind 自己验证 |
| [资料备份](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/docs/src/content/docs/zh-cn/use/maintain.mdx#L9-L37) · [故障恢复](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/docs/src/content/docs/zh-cn/how-it-works/sends.mdx#L40-L60) | 升级前停写并备份。旧版可能无法打开新版数据。上游回执有保留期限，过期后不能把查不到当作发送失败 |

## 上游安全核查

**2026-12-13 静态检查结果。** 从 `thisnick/agent-wechat` 拉取 `main`，从 `271c0d79` 快进 7 个提交至 [95a1232e](https://github.com/thisnick/agent-wechat/tree/95a1232ed4e0a531cbe1a45596921816dfe2ba66)，本地 HEAD 与本次拉取的 origin/main 一致。[原生工作区](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/Cargo.toml#L6)标记为 4.7.1。这个提交是审查基线，发布时另行确认具体产物。

核对 2,181 个 Git 跟踪文件的常见可执行文件头，未命中所查的 ELF、Mach-O、PE 或 WebAssembly 格式。对源码、配置和脚本做模式检索，人工追踪安装、构建、`serve` 启动、网络、令牌、媒体子进程以及本次新增的红包路径。**在核查的路径中，未发现明确证据表明程序植入后门、收集无关凭据、向无关第三方上传聊天记录或擅自设置开机自启。** 本机从固定源码构建 `wx`，核对了媒体组件来源和随包字节。尚未逐行审计全部依赖、核验上游完整发行版与源码的一致性或监测真实登录后的流量，不能据此排除恶意行为。

| 核查点 | 源码显示的行为 | LinkMind 采取的限制 |
| --- | --- | --- |
| 安装和构建 | [npm 安装钩子](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/cli/package.json#L20)会运行安装器。[原生启动器](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/cli/scripts/native-runtime.mjs#L335-L356)允许显式指定其他可执行文件。[Rust 构建脚本](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wechat-protocol/build.rs)编译随源提供的 SILK C 代码 | 仅交付核准的原生文件，不运行 npm 安装钩子，不接受外部二进制覆盖或自动更新。核对包含原生依赖的构建来源 |
| 本机进程和网络 | [命令分派](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wx/src/run_startup.rs#L109-L171)区分反馈、常驻服务管理和 `serve`。[启动函数](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wx/src/main.rs#L1742-L1789)支持额外网络监听。[协议传输](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wechat-protocol/src/native_transport.rs#L215-L303)有不同的连接策略。媒体处理会按名称调用 [FFmpeg](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wechat-core/src/media.rs#L2925) 和 [FFprobe](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wechat-core/src/media.rs#L3105) | 只启动 `serve`，用独立配置和回环地址，不加载用户原有服务配置。子进程环境只传所需项，媒体程序搜索路径只含可信随包目录。不得继承模型密钥、数据库口令和代理凭据 |
| 旧令牌与资料 | [鉴权代码](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wechat-api/src/lib.rs#L221-L247)同时检查进程控制令牌和存储里的授权令牌。仅替换启动密钥可能保留旧客户端的访问权 | 迁移副本先隔离本机其他调用方，使用[列举](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L3015)、[撤销](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L2944)和[签发](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L3084)接口处理旧令牌。不能保证隔离就暂停迁移。禁止吊销原服务上的令牌或把原控制密钥带进正式配置 |
| 联系人分类数据 | [分类代码](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wechat-core/src/contact_classification.rs#L4-L45)按用户名摘要查表。核对两个 `.bin` 分别包含 2,772 和 442 条有序、互异的 32 字节记录。未见把它们作为程序加载的调用 | 只能说明表的结构和用途，未核实原始名单。LinkMind 不用这些分类决定本人身份、授权或可信对象 |
| 本次新增的红包功能 | [红包路由](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/crates/wechat-api/src/red_packets.rs#L5-L30)的查看请求需要 `read`，打开需要 `admin`。[转账接收和退回](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/interfaces/http/routes.txt#L3067-L3068)也需要 `admin`。未见 `serve` 收到普通消息后自动领取的调用 | 红包和转账仅展示已同步的消息类型。浏览不触发红包查询。本人接口、模型工具和后台任务均不开放红包及转账操作。日常凭据不给 `admin`，后端仅开放明确列出的账号和操作，禁止任意转发 HTTP 请求 |

### 依赖公告与发布条件

本地比对[原生 Cargo.lock](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/packages/native-client-rust/Cargo.lock)与 [RustSec 公告库快照 9af89d8d](https://github.com/RustSec/advisory-db/tree/9af89d8dc6de67777f9d58b78106c8add835ea2b)。409 个外部包版本均来自 crates.io 且有校验值，本次拉取前后这些条目相同。用脚本按包名和版本范围初筛，排除已撤回、已修复和标明不受影响的版本，得到 **11 个包、25 条候选公告**，含维护状态与安全性提醒。未执行 `cargo audit`，未按目标平台、启用特性和实际调用路径判定适用性。命中公告不能证明作者植入恶意代码，也不能直接计作 25 个可触发漏洞。

| 优先复核的部分 | 锁定版本与 RustSec 编号（表内省略 `RUSTSEC-`） |
| --- | --- |
| 外部消息、JSON 和 URL 解析 | `quick-xml 0.38.4`（[2026-0194](https://github.com/RustSec/advisory-db/blob/9af89d8dc6de67777f9d58b78106c8add835ea2b/crates/quick-xml/RUSTSEC-2026-0194.md)、2026-0195），`serde_json 1.0.154`（2026-0649、[2026-0650](https://github.com/RustSec/advisory-db/blob/9af89d8dc6de67777f9d58b78106c8add835ea2b/crates/serde_json/RUSTSEC-2026-0650.md)、2026-0659），`url 2.5.8`（2026-0592） |
| 压缩、存储和本机文件 | `zstd-safe 7.3.0`（2026-0395 至 2026-0406，共 12 条），`zstd 0.13.3`（2026-0391），`libsqlite3-sys 0.30.1`（2026-0459，需核对实际 SQLCipher 构建），`rustix 1.1.5`（2026-0486） |
| 密码库、运行时和维护状态 | `crypto-bigint 0.5.5`（2026-0387），`rsa 0.9.10`（2023-0071），`tokio 1.54.0`（2026-0384），`chrono 0.4.45`（2026-0543，维护状态提醒） |

**内置版本的处理。** [补丁](../../channels/wechat/linkmind.patch)移除红包和转账 HTTP 路由，限制回环监听，启动前撤销旧令牌，拒绝多个账号和外置资料，并调整升级依赖的 API。[新锁文件](../../channels/wechat/Cargo.lock)用同一份公告快照及版本区间重筛，剩余 `chrono 0.4.45` 的维护状态提醒。P-224 依赖锁定 `0.14.0-rc.15`，需持续跟踪正式版。该筛查不涵盖所有 C 库、编解码器和运行路径。组件摘要用于发现文件损坏，发行时仍需独立验证整个安装包的签名。

**发布证据还需覆盖三类情况。**

1. **构建来源。** 对每个目标平台记录提交、锁文件、产物 SHA-256 和第三方清单。使用上游二进制时核验[发布流程生成的来源证明](https://github.com/thisnick/agent-wechat/blob/95a1232ed4e0a531cbe1a45596921816dfe2ba66/.github/workflows/native-release.yml#L245-L249)与目标仓库、工作流、提交和实际文件一致。无法核实时改在受控环境从已复核提交锁定构建。`wx` 与配套媒体程序分别核验，校验异常不启动。
2. **实际依赖。** 在构建环境按 [RustSec 的审计方法](https://rustsec.org/)重新检查锁文件，结合 `wx-native` 的目标平台和特性逐项记录是否打包、是否调用、修复版本或排除依据。优先检查不可信消息解析、媒体解压和旧库导入。对实际可达的高风险项先修复或隔离并回归，再分发。
3. **隔离运行。** 使用测试资料核对启动、扫码、消息、媒体、断线和退出期间的进程树、监听地址、外联目的、文件访问与日志。保留脱敏证据，不保存正文、令牌和二维码。遇到无法解释的外联、读取无关凭据、额外常驻进程或旧令牌仍有效时停止交付，先查清原因。

## 怎样验收

### 何时可以卸载独立 Agent WeChat

下表是发布前的整体验收标准。先在测试机上验证全新安装和卸载后的行为，再用获准的真实微信账号回归。发布包、旧版升级和真实回归全部通过后，项目才能宣布退役。老用户还要在自己的机器上核实数据迁移和收发结果，再卸载独立应用。

| 验收动作 | 必须观察到的结果 |
| --- | --- |
| 在没有独立应用、全局 `wx`、旧环境变量和参考仓库的 Mac 上安装，关闭助手权限 | 只启动 LinkMind 就能扫码、看好友和群、翻历史、主动手写文字和发送图片或文件。模型没有收到聊天内容。关网页后服务按设置运行，停后端无遗留子进程 |
| 核对随包文件，再用损坏的测试副本或缺失媒体组件启动 | 产物来源与摘要可核对。`wx` 校验失败时微信停止，其他功能可用。媒体组件缺失时相关能力明确不可用，绝不回退到系统程序。动态检查符合[发布条件](#依赖公告与发布条件) |
| 在副本上迁入、回退、再切换，模拟旧自动启动项和旧令牌仍存在 | 确认冲突时阻止双写。迁移后旧凭据访问被拒，配对、授权、会话、历史附件和接管期限保持一致。延迟回执可按原标识核对，无重复发送。失败能回到明确的单实例状态 |
| 在测试机卸载独立应用、移除旧 CLI 和旧配置后重启 LinkMind | 新进程路径属于 LinkMind，只有一个服务使用新目录。登录恢复或可在 LinkMind 重新扫码，仍能查迁移前历史。完成下方贯穿场景，既有语音、转发、收藏、记忆和事项能力按原授权回归 |
| 核对发布配置、文案和验收记录 | 没有要求另装、导出密钥或手动启动的正常路径。记录应用和 `wx` 版本、平台、迁移前后核对项、回退结果及实机证据。任一项未通过都不宣称已完成退役 |

### 从扫码到交还助手

**贯穿场景。** 准备未安装 Agent WeChat 的目标 Mac、一个获准的助手微信号、一个用于配对的本人微信号、好友小王和两个都叫「聚会群」的测试群。用稳定标识区分甲乙，分别预置已公开的地点甲楼和乙楼。测试专用材料不含私人真实信息。

1. 只启动 LinkMind。从「Channel → 微信」扫码，确认账号，找到好友和两个群。保持助手权限关闭，查看未点名的普通消息，手动给好友发一条文字。核对手机显示的发送者，确认没有启动模型。回到页面查看原消息和发送状态。
2. 配对本人，授权两个群接待并读取各自的相关历史。本人在私人助手交代“两个群都可以回答会议地点，时间变更先问我”。小王在甲群真实 @ 助手问能否改到四点，趁助手尚未派发时接管，引用原话手动发送开篇内容。甲群只出现本人手动的一条，乙群零发送，私下指示未公开。
3. 在 14:08 完成最后一次手动发言。14:18 甲群再次 @ 时助手保持安静，乙群有人真实 @ 询问地点，助手在乙群答“乙楼”。关网页并在到期前重启后端，确认接管仍到 14:38。让窗口保持关闭，14:38 后甲群再有真实 @ 问地点，助手在甲群答“甲楼”，只回复新问题一次。
4. 再次接管甲群并提前交还。只对新的有效来信恢复接待。回到「活动」核对接管人、时间、手动或超时交还、发送来源、目标和实际回执。对照两群与好友手机上的原文、引用、发件账号和条数。

### 哪些结果可以推翻设计

| 改变一个条件 | 通过标准与核对位置 |
| --- | --- |
| 二维码过期、扫码后刷新、双标签页取消后旧成功响应迟到 | 登录记录只有一个当前有效操作。旧响应不能绑定账号。页面、浏览器存储和日志无服务端令牌，二维码不进入模型或活动记录 |
| 模型不可用，助手无历史、接待、主动发送和记忆权限 | 本人仍可浏览和手动发送。检查模型请求、事项输入、记忆来源、微信已读请求均无新增。另一 LinkMind 用户不能靠复制链接读消息、接管或发信 |
| 桌面与 390 像素宽窗口，翻页中切群，图片晚到或原文撤回 | 会话、草稿和引用不串群，阅读位置稳定。旧引用失效，不能悄悄改发普通文字。上传未发送时对端无消息 |
| 14:37 本人编辑、手动发送或点「继续接管」，分别测试 | 三次独立测试都延至 15:07。旧的 14:38 定时检查无效。仅群友发言、在乙群编辑、查看甲群或刷新时仍按原时间交还 |
| 三次独立回放分别在 14:37:59、14:38:00、14:38:01 记录同样的真实点名，统一延至 14:39 处理 | 从 14:08 起本人无操作，连接和授权有效。第一次不补答，后两次分别只接纳一次。重放同一事件不重复入队，乙群的事件位置不被跳过 |
| 本人续期、手动交还、自动到期在两个窗口并发，或接管期间撤权 | 同一版本只有一个有效结果。旧页面需刷新状态，过期动作零提交。撤权后即使交还也不恢复未获准能力 |
| 在普通回复、主动通知、事项提醒派发前后分别接管 | 逐类检查派发记录及上游请求。接管先成功则取消旧的未派发动作。派发先成功则核对原操作，人工草稿不抢发。私下观察仅按已有授权继续 |
| 手动发送双击、回声先到、请求超时、重启或同一操作换内容 | 一次操作只提交一次，回执与原消息合并。同键换内容被拒绝。未知时只查原操作，不能显示对端已收到 |
| 用合成红包、转账和普通文字分别测试浏览、转发菜单及 Agent 可用工具 | 仅使用模拟服务。核对请求记录，红包详情、开红包、接收或退回转账均为零调用。普通文字按原权限可用。日常令牌不含 `admin` |
| 旧服务占用端口、子进程崩溃、资料升级失败、换微信号 | 原进程不被误停，原资料可恢复，其他 LinkMind 功能正常。原身份成功迁移才保留原会话、配对和授权，换号后旧记录和待发不进入新账号 |

### 如何取证

- **受控回放。** 在现有 `linkmind_demo` 用合成账号和可控时间，扩展[微信回放](../../scripts/replay-wechat.py)与[渠道契约测试](../../backend/src/test/java/com/linkmind/channel/wechat/ChannelContractTest.java)。固定派发前后顺序，记录前端状态、微信请求次数、实际模型输入、数据库版本与回执。把“改到四点”换成“往后推一小时”再测，字面内容不决定控制权。
- **本机安装。** 使用打包产物、独立测试资料和真实原生服务验证无需单装 Agent WeChat 即可启动，检查扫码、重启、冲突与恢复。另用已存在的资料副本验证迁移和回退，不在日常账号上做破坏性测试。
- **真实微信。** 按[普通微信群接入条件](README.md#普通微信群接入条件)与[实群验收](README.md#真实微信群验收)在获准环境由本人核对。分别记录服务版本、平台接受、手机实收、没有误发的对照组及未验证项。既有[单聊记录与合成回放](README.md#单聊与本地回放验收)不能证明本次内置客户端已通过验收。

### 2026-12-13 本机验收记录

macOS Apple Silicon，Agent WeChat 4.7.1 源码提交 `95a1232e`，使用 LinkMind 补丁与依赖锁。[复测命令](../../channels/wechat/README.md#离线复测)在本机数据库的临时 schema 运行，微信消息、账号和模型响应使用测试数据。

| 检查 | 观察结果 |
| --- | --- |
| 后端 | Java 21 打包通过，188 项中首轮通过 134 项、跳过 54 项。补测通过 51 项，记忆检索有一次嵌入值为空，另两项规模测试默认跳过。这三项单独重跑全部通过 |
| 原生与迁移 | Rust 微信协议库 770 项、合成迁移 3 项通过。用真实 `wx` 和空白目录验证进程启停、双实例互斥、拒绝错误目录和损坏组件、旧令牌失效、账号令牌不能管理授权、红包与转账路由不可用 |
| 人工接管 | 验证 1,800 秒期限和重启持久化，再调整测试记录模拟到期。到期前一秒不补答，当秒与后一秒可接待。并发续期和交还、过期草稿、双群隔离、未决回执与不重复提交通过 |
| 消息和浏览器 | 关闭助手后手动发送、引用、提及、文件、撤回和跨会话隔离通过。本人配对并发、授权撤销、主动通知及未知回执回查通过。桌面和 390 像素宽 Chromium 回放通过。前端类型检查及构建通过，有大分块提示 |

本地构建快照保存在 `channels/wechat/target/`，不随 Git 提交。下列 SHA-256 仅供核对这次产物，后续构建会产生新摘要。

| 文件 | SHA-256 |
| --- | --- |
| `linkmind-wechat.jar` | `eba2c85cc49709f366e180d2e7a7e862cc1b375dbac982807c238c32b3ee8782` |
| JAR 内的 `wx` | `6552dcb9e442359c617cf02734d3b28a3684a4d6572b4b87941809b4312c8f3c` |
| `linkmind-web.zip` | `535b1d6d4ab9eba596ad660b308e0e63e415e32d2e55fc5cfffad11c3a1da6b5` |

**保留给本人的实机验收。** 本轮未扫码、发真实消息、迁移个人资料或卸载旧应用。好友与双群实收、历史和附件连续性、实际迁移回退、干净机器及卸载后重启仍待核对。正式分发前另需完成[发布检查](#依赖公告与发布条件)及安装包签名。
