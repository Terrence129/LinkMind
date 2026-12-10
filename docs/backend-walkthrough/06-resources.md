# 构建、配置与数据库迁移

[回到走读目录](README.md)

## 从终端到 Java 进程

在仓库的 `backend/` 目录执行 `./mvnw spring-boot:run`。这里有三层分工。操作系统先执行启动脚本，脚本找到项目指定版本的 Maven，Maven 再读取 POM 并调用 Spring Boot 插件来启动 Java 应用。若只编译打包，可以走 `./mvnw verify`。当前项目采用 Java 21。

| 打开文件 | 读它时问什么 | 代码怎样回答 |
| --- | --- | --- |
| [mvnw](../../backend/mvnw) | 为什么 Mac 上无需先装相同版本的 Maven？ | Shell 脚本从相邻配置读发行包地址，在用户缓存中查找。命中直接启动；缺失则下载到临时目录，核对配置的校验和，解压并找到真正的 Maven 可执行文件，再传递原命令行参数。 |
| [mvnw.cmd](../../backend/mvnw.cmd) | 在 Windows 上谁做同样的事？ | 批处理段调用随文件分发的 PowerShell 代码；后者解析配置、查缓存，必要时下载、校验并解压，再把 Maven 命令路径交给批处理段执行。 |
| [maven-wrapper.properties](../../backend/.mvn/wrapper/maven-wrapper.properties) | 谁锁定下载版本？ | wrapperVersion 为 3.3.4，distributionType 为 only-script，distributionUrl 指定 Maven 3.9.16，distributionSha256Sum 用于验证新下载的发行包。 |
| [pom.xml](../../backend/pom.xml) | 编译依赖是什么，启动时从哪里读取相对路径？ | 父 POM 使用 Spring Boot 4.1.2。Web MVC 接 HTTP，JDBC 提供数据源，MyBatis 和 mybatis-spring 映射 SQL，Flyway 管迁移，PostgreSQL 驱动在运行时提供连接。Boot 插件将运行工作目录设在 backend 的上一级，仓库根目录的相对配置路径因此有效。 |

**跟进 Shell 脚本里的函数。** `native_path` 在普通 Unix 环境原样传路径，在 Cygwin/MinGW 转换成 Windows 路径。`set_java_home` 用 JAVA_HOME 或 PATH 找 java 和 javac，给备用下载器使用。`hash_string` 对下载地址算缓存目录名；校验下载内容另用 SHA-256。`trim` 清理配置值里的空白，`verbose` 按开关输出过程，`die` 写错误并退出。`clean` 清理本次下载临时目录，`exec_maven` 清掉包装器专用变量后把进程控制交给 Maven。若走内嵌 Java 下载器，其 `getPasswordAuthentication()` 从包装器环境取下载凭据，`main()` 将远端内容复制到目标文件。

## application.properties

表中按配置段给出仓库默认值。同一份代码可由环境变量覆盖这些值。例如 `${LINKMIND_HTTP_PORT:8080}` 表示优先使用环境中的端口，未提供时使用 8080。阅读配置无需打开私有凭据文件。[打开 application.properties](../../backend/src/main/resources/application.properties)

| 配置段 | 它控制的具体行为 |
| --- | --- |
| [监听与配置加载](../../backend/src/main/resources/application.properties#L1) | 默认在 127.0.0.1:8080 等请求；允许从进程工作目录读取可选的 .env.local。 |
| [数据源](../../backend/src/main/resources/application.properties#L6) | 默认用本机 5432 端口的 linkmind_demo。用户名、密码可覆盖。连接池允许启动时暂时连不上，最少空闲连接为零；等池中连接 2000 毫秒、验证 1000 毫秒。驱动连接超时为 2 秒，socket 读取超时默认为 15 秒，可通过 `LINKMIND_DB_SOCKET_TIMEOUT_SECONDS` 调整。 |
| [Web 与会话](../../backend/src/main/resources/application.properties#L16) | 开启虚拟线程，MVC 异步请求超时 25000 毫秒。登录 Cookie 名为 LINKMIND_SESSION，HttpOnly 限制页面脚本读取，SameSite 使用 Strict。 |
| [登录来源与密码](../../backend/src/main/resources/application.properties#L22) | 默认页面来源是本机 5173 端口，快捷登录默认 auto。普通本机密码及验收用两份密码各自从环境读取。具体生效条件见 LocalAccess。 |
| [两个模型槽位](../../backend/src/main/resources/application.properties#L29) | primary、secondary 各自指定 URL、供应商、模型 ID、密钥、协议、思考强度列表和默认 thinking 开关。未显式选择协议的自定义槽使用 compatible-text。 |
| [模型与轮次时限](../../backend/src/main/resources/application.properties#L43) | 空闲流默认 300 秒，整轮默认 1800 秒，最大决策步数 1000。分别有 OpenAI、DeepSeek 官方凭据入口，OpenAI 原生改向开关默认开启，最终还受模型路由和预算约束。 |
| [验收环境](../../backend/src/main/resources/application.properties#L50) | 配置模拟工具来源、控制密钥、可选请求追踪路径和断流标记。具体模式限制分别由 RoomTools、IntegrationTrace 等实现。 |
| [工具、费用和租约](../../backend/src/main/resources/application.properties#L55) | 每批只读工具默认并发上限 10。每轮美元上限默认 0，表示关闭费用限制。执行者租约默认 15 秒，后台定期续租。 |
| [事件输出与回放](../../backend/src/main/resources/application.properties#L58) | 首段后的短片段可按 50 毫秒或 256 字节合并。终态事件默认保留 86400 秒的回放窗口；物理清理默认关闭，维护间隔 60000 毫秒，末行 cleanup-scope 可把清理限定在一个会话。 |
| [上下文规划](../../backend/src/main/resources/application.properties#L63) | 默认允许压缩，触发比例 80%，近期保留比例 16%。常规输出、余量、摘要输出分别预留 4096、2048、2048 token。压缩与溢出重试各配置为 1。支持模型能力覆盖表和自定义窗口、最大输出；最终额度由 RuntimeSettings 结合模型容量计算。 |

## ConversationMapper.xml

**为什么要同时打开 Java 和 XML？** 调用 `mapper.findOwnedConversation(owner, id, true)` 时，Java 提供三个参数，XML 中同名语句用 owner、会话 ID、入口类型和可见性过滤记录。最后那个 true 令动态 SQL 加上 `FOR UPDATE`。在事务结束之前，其他要改同一行的操作需要等它。把 true 换成 false，就只读取符合条件的会话。[接口及 88 条 SQL 逐项对照](03-database.md#conversationmapper) · [打开 XML](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml)

文件顶部及后面穿插的 `resultMap` 解决“数据库返回这些列，Java 用什么对象接住”。`conversation`、`message`、`snapshot`、`event` 对应会话、消息、轮次和事件；`existingMessage`、`claimedTurn`、`orphan` 对应去重、领取和失联清理；`toolAccess`、`toolRow` 对应授权与操作记录；`queueItem`、`reasoningPart`、`settings`、`summary` 对应页面或模型所需的其余数据。阅读时对照 `constructor` 内的列名、顺序和类型，就知道 SQL 一行怎样变成 Java record。

再看一个容易忽略的细节。`nextMessageSequence` 在 XML 中写作 `select`，内部执行的却是 `UPDATE ... RETURNING last_sequence`。数据库在同一个操作中完成“加一”和“告诉我新编号”。如果两个请求都先读旧值、各自在 Java 中加一，就可能得到同一个号码。[查看这条 SQL](../../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml#L510)

## 11 个 SQL 迁移文件按什么顺序读？

Flyway 按版本号递增执行。理解现在的表，要从建表一路读到后续的 ALTER。例如只读 V1 会以为入口只容许 CHAT 和 MAIN，读到 V6 才会看到 WORKER。应用在 ConversationSchema.ensureReady 调用 Flyway 后才将对话库标为就绪。

| 文件 | 当时需要解决的问题 | 留下的数据和约束 |
| --- | --- | --- |
| [V1 · conversations](../../backend/src/main/resources/db/migration/V1__conversations.sql) | 一段对话重开后该恢复哪些东西？ | 分开存会话、轮次、消息、事件、模型调用。每人最多一个 MAIN，每个会话最多一轮 RUNNING；消息序号及客户端发送 ID 在会话内唯一。 |
| [V2 · conversation_tools](../../backend/src/main/resources/db/migration/V2__conversation_tools.sql) | 模型提了动作，后来到底执行了吗？ | 会话有工具开关与版本，模型调用保留当时的声明和证据 ID，工具操作保存提议、派发、结算、回执与参数指纹。 |
| [V3 · conversation_required_receipt](../../backend/src/main/resources/db/migration/V3__conversation_required_receipt.sql) | 用户要求基于此前某次结果继续，怎样知道必须取得哪份证据？ | 消息新增外键引用工具操作。执行前能检查该材料是否仍在允许范围。 |
| [V4 · conversation_recovery](../../backend/src/main/resources/db/migration/V4__conversation_recovery.sql) | 进程中途退出、事件过期或历史装不下怎么办？ | 增加 INTERRUPTED、执行租约、恢复来源、回放水位及到期时间；扩展模型调用以保存摘要、重试、估算量和来源；新增用户运行设置与有来源指纹的摘要表。 |
| [V5 · conversation_recovery_requests](../../backend/src/main/resources/db/migration/V5__conversation_recovery_requests.sql) | 客户端多次点恢复，怎样查回同一个后继？ | 给恢复请求单建表，将会话、操作、原轮、后继关联起来，并回填已有恢复记录。 |
| [V6 · delegated_work](../../backend/src/main/resources/db/migration/V6__delegated_work.sql) | 怎么让私人助手把一个长期事项交给独立执行者？ | 加入 WORKER 入口。事项关联主会话、执行会话、授权版本和原始消息。独立的输入表负责去重，交付表保存问题、结果、回复和转交。 |
| [V7 · chat_history](../../backend/src/main/resources/db/migration/V7__chat_history.sql) | 编辑旧消息、引用选区、归档删除后还能追溯什么？ | 保存分支关系、祖先授权版本、继承回执和选区。可见性视图过滤已删除聊天及来源版本不符的分支。 |
| [V8 · conversation_delivery](../../backend/src/main/resources/db/migration/V8__conversation_delivery.sql) | 用户在模型回答期间追加要求，排队顺序与实际执行顺序怎么还原？ | 轮次记录显式延后、位置、版本、执行序号和改向序号，消息另存最初提交的指纹。 |
| [V9 · work_controls](../../backend/src/main/resources/db/migration/V9__work_controls.sql) | 暂停后怎样知道恢复到哪一步，重复控制会怎样？ | 新增 PAUSED 和暂停前状态，收件关联实际消息；命令以事项和操作 ID 组成主键，记录内容指纹。 |
| [V10 · conversation_reasoning](../../backend/src/main/resources/db/migration/V10__conversation_reasoning.sql) | 页面刷新后怎样重建已展示的思考块？ | 按轮次、模型调用号、块名保存预览文字和结束状态；事项可保存后续执行要用的思考强度。 |
| [V11 · native_steer_receipt](../../backend/src/main/resources/db/migration/V11__native_steer_receipt.sql) | 原生改向请求发出后马上掉线，怎样识别尚未确认的投递？ | 在模型调用存 pending_steer_through。下次清理失联轮时，能依据这个标记区分两种故障。 |
