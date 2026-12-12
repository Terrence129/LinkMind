# 启动、登录与数据库连接

[回到走读目录](README.md)

点击方法名可直接打开源码。带类名前缀的是内部类或回调接口的方法。

[LinkMindApplication](#linkmindapplication) · [HealthController](#healthcontroller) · [HealthMapper](#healthmapper) · [AccountController](#accountcontroller) · [AccountAccess](#accountaccess) · [AccountWebConfiguration](#accountwebconfiguration) · [ConversationSchema](#conversationschema) · [MyBatisConfiguration](#mybatisconfiguration) · [PostgresUuidTypeHandler](#postgresuuidtypehandler)

## LinkMindApplication

程序如何开始接电话？JVM 调入口方法一次，Spring 从 com.linkmind 往下装配受管理对象，Web 容器接下来的每次请求按网址分派。另一个注解 @EnableScheduling 让后台即使没有浏览器请求也能按周期领取任务。

[打开 LinkMindApplication.java](../../backend/src/main/java/com/linkmind/LinkMindApplication.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`main(args)`](../../backend/src/main/java/com/linkmind/LinkMindApplication.java#L10) | JVM 从这里进入。把启动类和命令行参数交给 Spring，让它装配组件、登记 HTTP 路由和定时任务，进程随后可以等待请求。 |

## HealthController

这个接口回答一个很窄的问题：一个请求打到 Java 以后，它能让 PostgreSQL 当场回答吗？进程活着而数据库断开时它能回答 503；直接访问没有进程监听的端口，连这个控制器都到不了。HealthStatus 只装一个状态字符串，Spring 将它写为 JSON。

[打开 HealthController.java](../../backend/src/main/java/com/linkmind/health/HealthController.java)

文件内的相关类型：[HealthStatus](../../backend/src/main/java/com/linkmind/health/HealthController.java#L31)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`HealthController(mapper)`](../../backend/src/main/java/com/linkmind/health/HealthController.java#L13) | Spring 把能执行数据库查询的 Mapper 传进来，控制器保存引用，收到请求时再查询。 |
| [`health()`](../../backend/src/main/java/com/linkmind/health/HealthController.java#L18) | 访问 GET /api/health 时执行 SELECT 1。返回 1 就发 HTTP 200 和 up，数据库访问异常就发 503 和 down。两条路径都要求缓存放弃保存本次结果。 |

## HealthMapper

一个只有方法签名的接口也能访问数据库，因为 MyBatis 为它提供运行时代理。执行 mapper.selectOne() 的实际效果取决于 @Select 中的 SQL。

[打开 HealthMapper.java](../../backend/src/main/java/com/linkmind/health/HealthMapper.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`selectOne()`](../../backend/src/main/java/com/linkmind/health/HealthMapper.java#L11) | MyBatis 代理执行注解里的 SELECT 1，让 PostgreSQL 返回整数；语句超时设为两秒。这条 SQL 连业务表都不用，因此只能证明这次查询成功。 |

<a id="localsessioncontroller"></a>
## AccountController

浏览器先请求 `GET /api/session`。未登录返回 401，注册或登录成功后取得 `owner`、`username` 和 `role`。正式账号使用稳定的用户 ID 作为数据归属，用户名用于登录和展示。以下路径都以 `/api/session` 开头。

[打开 AccountController.java](../../backend/src/main/java/com/linkmind/account/AccountController.java) · [请求类型](../../backend/src/main/java/com/linkmind/account/AccountController.java#L29) · [账号存储](../../backend/src/main/java/com/linkmind/account/AccountMapper.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`current(request)`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L41) | 用已有登录会话取当前身份。 |
| [`register(request, input)`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L47) | `POST /register` 校验用户名和密码，创建账号并登录。重名返回 409。 |
| [`login(request, input)`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L63) | `POST /api/session` 核对已启用账号与密码。回放环境只检查[专用测试身份](../../backend/src/main/java/com/linkmind/account/ReplayAccounts.java)。 |
| [`logout(request)`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L84) | `POST /logout` 使当前登录会话失效，返回 204。 |
| [`changePassword`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L90) · [`recoveryCode`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L98) · [`recover`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L109) | 改密和生成恢复码先核对当前密码。用恢复码重设密码时，一并清除恢复码并使旧登录版本失效。 |
| [`members`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L120) · [`setEnabled`](../../backend/src/main/java/com/linkmind/account/AccountController.java#L127) | 仅管理员可查看普通账号列表或启停账号。 |

<a id="localaccess"></a>
## AccountAccess

浏览器的 `LINKMIND_ACCOUNT` Cookie 对应服务端的 `HttpSession`。同一个登录身份可以打开多段聊天，每段聊天另有自己的会话 ID。

[打开 AccountAccess.java](../../backend/src/main/java/com/linkmind/account/AccountAccess.java) · [身份与登录版本](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L20)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`owners()`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L32) · [`active(owner)`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L37) | 供后台查找和核对可服务的账号。回放身份与正式账号分开。 |
| [`start(request, identity, version)`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L51) | 使原会话失效，在新会话中保存身份与版本。 |
| [`current(session)`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L58) · [`owner(session)`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L75) | 检查会话期限。正式账号还要[核对启用状态、版本与角色](../../backend/src/main/java/com/linkmind/account/AccountMapper.java#L40-L43)。校验失败返回空。 |
| [`require(request)`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L80) · [`requireOwner(request)`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L93) | 从登录会话解析身份，同一请求复用核验结果。无有效会话或请求头 `X-LinkMind-Owner` 与实际账号不符时返回 401。 |
| [`requireAdmin(request)`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L97) | 在已核验身份上检查管理员角色，权限不足返回 403。 |
| [`requireWorkspace(request)`](../../backend/src/main/java/com/linkmind/account/AccountAccess.java#L103) | 先核验账号，再按需初始化会话库。初始化失败返回 503，入口可指定错误提示。 |

<a id="localwebconfiguration"></a>
## AccountWebConfiguration

[`addInterceptors`](../../backend/src/main/java/com/linkmind/account/AccountWebConfiguration.java#L28) 为 `/api/**` 注册拦截器。[`preHandle`](../../backend/src/main/java/com/linkmind/account/AccountWebConfiguration.java#L31) 设置 `Cache-Control: no-store`。除 GET、HEAD 和 OPTIONS 外，请求来源必须匹配配置。健康检查与 OAuth 回调的 GET，以及登录、注册和账号恢复的 POST 可在没有登录会话时进入控制器。其他请求先核验登录身份。

## ConversationSchema

健康检查即使在库未准备好时也要能回答。首次调用 `ensureReady()` 时执行迁移。若配置了初始管理员密码，[管理员初始化](../../backend/src/main/java/com/linkmind/account/AdminSetup.java#L40)会在启动时触发迁移。后台领取前检查就绪标记。

[打开 ConversationSchema.java](../../backend/src/main/java/com/linkmind/conversation/ConversationSchema.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`ConversationSchema(dataSource)`](../../backend/src/main/java/com/linkmind/conversation/ConversationSchema.java#L12) | 用应用数据源创建 Flyway 对象。构造时只准备迁移工具。 |
| [`ensureReady()`](../../backend/src/main/java/com/linkmind/conversation/ConversationSchema.java#L17) | 第一次需要对话库时串行执行迁移，全部成功才标记 ready。失败后仍可由后续请求重试。 |
| [`isReady()`](../../backend/src/main/java/com/linkmind/conversation/ConversationSchema.java#L25) | 读取跨线程可见的 ready 标志。后台定时任务在库结构准备好之前直接返回。 |

## MyBatisConfiguration

Mapper 本身是一份 Java 接口。@MapperScan 从启动类所在包寻找标有 @Mapper 的接口，SqlSessionFactory 把代理需要的 JDBC 数据源和类型转换接起来。

[打开 MyBatisConfiguration.java](../../backend/src/main/java/com/linkmind/persistence/MyBatisConfiguration.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`sqlSessionFactory(dataSource)`](../../backend/src/main/java/com/linkmind/persistence/MyBatisConfiguration.java#L19) | 用同一数据源装配 SQL 会话工厂，注册 PostgreSQL UUID 处理器，把缓存范围限制为单条语句。同一事务先读、再加锁、再读时，后一次能看见锁后的数据库状态。 |

## PostgresUuidTypeHandler

浏览器里的 ID 像一串文字，Java 已经把它变成 UUID，数据库列也有 uuid 类型。这里规定 MyBatis 在 JDBC 读写边界怎样保留该类型。

[打开 PostgresUuidTypeHandler.java](../../backend/src/main/java/com/linkmind/persistence/PostgresUuidTypeHandler.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`setNonNullParameter(statement, index, value, jdbcType)`](../../backend/src/main/java/com/linkmind/persistence/PostgresUuidTypeHandler.java#L14) | 把 Java UUID 原样绑定为 JDBC 参数，交给 PostgreSQL 驱动处理类型。 |
| [`getNullableResult(ResultSet, String)`](../../backend/src/main/java/com/linkmind/persistence/PostgresUuidTypeHandler.java#L20) | 按列名从查询结果读取 UUID，数据库 NULL 会得到 Java null。 |
| [`getNullableResult(ResultSet, int)`](../../backend/src/main/java/com/linkmind/persistence/PostgresUuidTypeHandler.java#L25) | 这里第二个参数是 int，按列序号读取 UUID。映射器可按所掌握的列信息选用这个重载。 |
| [`getNullableResult(CallableStatement, int)`](../../backend/src/main/java/com/linkmind/persistence/PostgresUuidTypeHandler.java#L30) | 这个重载从 CallableStatement 的输出位置读取 UUID，覆盖 JDBC 调用语句的读取入口。 |

## 合上源码想一想

直接访问后端端口，数据库断开和 Java 进程退出有什么区别？前一种情况下 health() 还能发出 503。后一种情况下控制器没有运行。换一个场景，两个标签页共用同一 Cookie，其中一个退出，另一个刷新时 requireOwner() 就会返回 401。
