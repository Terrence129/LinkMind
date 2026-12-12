# 启动、登录与数据库连接

[回到走读目录](README.md)

点击方法名可直接打开源码。带类名前缀的是内部类或回调接口的方法。

[LinkMindApplication](#linkmindapplication) · [HealthController](#healthcontroller) · [HealthMapper](#healthmapper) · [LocalSessionController](#localsessioncontroller) · [LocalAccess](#localaccess) · [LocalWebConfiguration](#localwebconfiguration) · [ConversationSchema](#conversationschema) · [MyBatisConfiguration](#mybatisconfiguration) · [PostgresUuidTypeHandler](#postgresuuidtypehandler)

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

## LocalSessionController

首次访问 GET /api/session 会因为没有身份得到 401。页面查询 options，用户点击后 POST /local，服务端成功返回 {"owner":"local"}。之后浏览器带 LINKMIND_SESSION 再查同一个 GET，后端才找得到身份。下表各路径都包含类头上的 /api/session 前缀。

[打开 LocalSessionController.java](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java)

文件内的相关类型：[LoginOptions](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java#L46)、[Credentials](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java#L48)。

| 方法 | 执行过程与结果 |
| --- | --- |
| [`LocalSessionController(access)`](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java#L15) | 保存 Spring 提供的 LocalAccess，让五个入口共用同一套登录判断。 |
| [`current(request)`](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java#L20) | GET /api/session 从已有会话取身份，包成只有 owner 的 JSON。未登录会在取值时结束，返回 401。 |
| [`options(request)`](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java#L25) | GET /api/session/options 分别计算本次请求能否快捷登录、环境是否提供密码登录。页面用这两个布尔值画按钮。 |
| [`quickSignIn(request)`](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java#L30) | POST /api/session/local 再检查一次当前连接，成功后建会话并返回固定身份 local。 |
| [`signIn(request, credentials)`](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java#L35) | POST /api/session 把 JSON 读成 Credentials，把用户名、密码交给 LocalAccess，成功后返回已核对的身份。 |
| [`signOut(request)`](../../backend/src/main/java/com/linkmind/local/LocalSessionController.java#L41) | POST /api/session/logout 先确认当前用户已登录，再让会话失效，返回无正文的 204。其他标签页用旧 Cookie 查身份时也会失效。 |

## LocalAccess

HTTP 每一次请求都是独立的。服务端用 HttpSession 把多次请求连起来，OWNER 是属性名，local 是属性值。登录会话可以打开多段聊天；每段聊天另有自己的会话 ID。这里的签入方法负责把身份第一次写进去。

[打开 LocalAccess.java](../../backend/src/main/java/com/linkmind/local/LocalAccess.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`LocalAccess(environment, origin, local, …)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L32) | 启动时读取配置。普通模式按密码与 auto/true/false 开关以及本机地址决定快捷登录；两种验收模式各用两个不同密码的固定身份并关闭快捷入口。 |
| [`owners()`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L63) | 给后台领取器返回本进程可以服务的身份集合。快捷模式为 local，其他情况取已配置的账号名。 |
| [`checkOrigin(request)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L67) | 把请求的 Origin 与配置的页面来源逐字比较，缺失或不同就抛 403。来源匹配后仍须走各接口自己的登录检查。 |
| [`canQuickSignIn(request)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L73) | 要求开关已开、连接两端都在回环地址集合，且转发链里每个地址也都符合条件。没有转发头时只剩前面的检查。 |
| [`hasPasswordLogin()`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L85) | 账号密码表有条目就返回 true。登录页用它决定是否显示表单。 |
| [`quickSignIn(request)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L89) | 重新检查当前连接，拒绝返回 403，通过就以固定的 local 调 startSession。 |
| [`signIn(request, username, password)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L96) | 找配置中的用户名并比较 UTF-8 密码字节。缺少密码配置返回 503，凭据不匹配返回 401，成功才创建该身份的会话。 |
| [`startSession(request, owner)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L108) | 找到旧会话就使它失效，然后在新会话的 OWNER 属性保存身份。容器管理会话编号与 Cookie，刷新后仍能找到这份数据。 |
| [`loopbackOrigin(origin)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L118) | 拆开 URI，限 http/https 和认可的本机主机名或回环地址，还要求没有用户信息、路径、查询串或片段。 |
| [`requireOwner(request)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L127) | 从已有会话读取身份，找不到就结束请求并返回 401。false 参数使匿名读取不会顺手创建新会话。 |
| [`owner(session)`](../../backend/src/main/java/com/linkmind/local/LocalAccess.java#L135) | 读会话属性；会话不存在，或读取时已被其他请求注销，均返回 null。事件流可借此停止向已退出的用户推送。 |

## LocalWebConfiguration

来源检查有两个时刻：Spring 初始化时登记规则，实际收到请求时执行规则。POST /api/session/local 先过这里，再检查本次连接是否允许快捷登录；GET /api/session 仍要由控制器核对身份。

[打开 LocalWebConfiguration.java](../../backend/src/main/java/com/linkmind/local/LocalWebConfiguration.java)

| 方法 | 执行过程与结果 |
| --- | --- |
| [`LocalWebConfiguration(access)`](../../backend/src/main/java/com/linkmind/local/LocalWebConfiguration.java#L17) | 保存 LocalAccess，让同一个来源检查可以供多个接口使用。 |
| [`addInterceptors(registry)`](../../backend/src/main/java/com/linkmind/local/LocalWebConfiguration.java#L22) | 启动时给 /api/** 登记拦截器。登记一次，后续匹配请求会经过它。 |
| [`匿名实现.preHandle(request, response, handler)`](../../backend/src/main/java/com/linkmind/local/LocalWebConfiguration.java#L25) | 在控制器前写 no-store，除 GET、HEAD、OPTIONS 外都检查来源。通过才返回 true 继续处理。 |

## ConversationSchema

健康检查即使在库未准备好时也要能回答。应用先构造迁移工具，访问需要对话库的接口时才真正执行迁移；后台领取前只查看就绪标记。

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
