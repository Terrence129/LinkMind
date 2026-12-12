# LinkMind 正式账号体系提案

提案 v0.1 · 2026-12-09（新加坡时间） · 待评审

[产品决策](product-decisions.md#决策台账) · [后端架构](backend-architecture.md#前后端接口草图) · [整体验收](#怎样验收替换完成)

**交付目标是替换现有 `com.linkmind.local` 临时登录模块。** 用户通过正式账号注册、验证、登录和找回账号。重新登录后可以继续自己的聊天和私人助手。已有本机数据按明确的归属迁入，注册新账号本身不会取得旧历史或工具授权。

当前已定范围仍是本机 Demo。本提案定义替换后的行为、账号与业务数据的边界，以及怎样验收。注册开放方式、部署形态、身份服务、框架、凭证和会话存储实现均待定。下文涉及邮箱密码和 OIDC 的内容是候选方案及各自需要满足的条件。

## 替换范围

| 当前实现 | 替换后的要求 |
| --- | --- |
| `LocalAccess` 从配置读本机或回放身份，把固定用户名写入 `HttpSession` | 正式登录验证凭证后取得 LinkMind 内部用户 ID。对话、任务和工具校验使用这个可信 ID。 |
| `LocalSessionController` 提供快捷登录、密码登录、会话查询和注销 | 由正式账号入口承接注册、验证、登录、恢复和退出。可保留 `GET /api/session` 的当前身份查询契约，避免工作区绑定具体认证方式。 |
| `LocalWebConfiguration` 对写请求检查 `Origin`，对 API 响应设置 `no-store` | 正式实现接管认证和请求防护，并保留私密响应的缓存控制。若采用 Cookie 会话，验证 CSRF 防护覆盖需要保护的写请求。 |
| 执行器启动时缓存 `LocalAccess.owners()`；工具可见性也有本机和回放身份配置 | 新账号生效后无需重启就能领取其轮次。由持久化的账号归属和明确的工具授权共同决定可执行操作。 |

替换完成时，正式前后端入口、会话鉴权和执行器均已脱离 `com.linkmind.local`。移除正式入口中的本机快捷登录、固定密码账号及其配置依赖。需要继续跑回放时，用正式身份边界下的测试账号或仅测试环境的身份替身，并验证正式运行无法启用该替身。现有会话列表和聊天 API 可继续复用 `owner_id` 归属查询。 [本机会话入口](../backend/src/main/java/com/linkmind/local/LocalSessionController.java) · [本机认证](../backend/src/main/java/com/linkmind/local/LocalAccess.java) · [请求拦截器](../backend/src/main/java/com/linkmind/local/LocalWebConfiguration.java) · [后台执行器](../backend/src/main/java/com/linkmind/agent/ConversationExecutor.java)

## 用户如何注册、登录和找回账号

| 用户操作 | 建议的产品行为与检查点 |
| --- | --- |
| 注册与验证 | 根据产品决定接受邀请或开放注册。采用邮箱时，先验证控制权再开放私人工作区。验证过期可以重发。重复提交和并发验证只激活一个账号。界面提示用户检查邮箱，公开响应避免暴露地址是否已注册。 |
| 登录和恢复页面 | 登录成功后进入自己的私人助手或上次有权打开的会话。刷新可恢复有效会话，失效则引导重新登录，并保留安全的站内返回位置。登录错误使用统一提示，按账号与请求来源限制自动化尝试。 |
| 找回访问权限 | 采用密码时，通过已验证渠道发送短期、单次、与账号及用途绑定的重置令牌。重复使用或过期时提供重新申请入口。重置成功后通知用户、撤销旧登录会话并要求重新登录。外部身份服务路线需要验证其找回流程及 LinkMind 本地会话的撤销衔接。 |
| 修改认证信息 | 改邮箱、密码或绑定登录方式前要求近期认证。新邮箱验证成功后才生效，并通知原地址。绑定外部身份需要明确证明控制权，同邮箱的新登录不会自动合并旧账号。 |
| 退出和停用 | 退出使当前服务端会话失效。停用或全端撤销阻止新的受保护请求和未领取轮次。既有 SSE 连接在约定时限内关闭，后台执行在下一次授权检查时拦住已失效的权限。已在外部生效的操作按原回执记录。 |

如果采用自管密码，按 NIST 密码基线评审长度、泄露密码检查和密码管理器兼容性，按 OWASP 建议使用带盐的自适应哈希。验证和重置秘密需要安全存储、短期有效及原子消费，日志避免记录密码和令牌。若采用 Web Cookie 会话，登录后更换会话标识，确定空闲与绝对过期时间，以及 `Secure`、`HttpOnly`、`SameSite` 和 CSRF 策略。 [NIST SP 800-63B-4](https://pages.nist.gov/800-63-4/sp800-63b/authenticators/) · [OWASP Authentication](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html) · [密码存储](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html) · [密码找回](https://cheatsheetseries.owasp.org/cheatsheets/Forgot_Password_Cheat_Sheet.html) · [会话管理](https://cheatsheetseries.owasp.org/cheatsheets/Session_Management_Cheat_Sheet.html)

## 如何保住对话和工具的归属

建议引入稳定的 LinkMind 用户 ID。邮箱、登录方式和第三方账号可以变动，业务数据仍由同一个内部 ID 持有。采用 OIDC 时，用经过验证的 `(issuer, subject)` 定位外部身份，再映射到内部用户 ID。`conversation.owner_id` 可沿用，写入和查询使用服务端解析出的身份。消息、轮次和事件继续按现有会话或轮次 ID 关联。 [OIDC 标识规则](https://openid.net/specs/openid-connect-core-1_0.html#ClaimStability) · [对话表结构](../backend/src/main/resources/db/migration/V1__conversations.sql)

后台领取从持久化的轮次及账号状态判断可运行性。现有同一会话最多一个运行中轮次的约束继续适用。账号停用、授权撤回等变化应在适用的领取或实际外部操作前检查。对话访问、Agent 工具可见性和外部动作授权分别校验。正式注册只建立账号，工具权限由业务授权决定。 [轮次查询与领取](../backend/src/main/resources/com/linkmind/conversation/ConversationMapper.xml) · [当前工具可见性](../backend/src/main/java/com/linkmind/agent/tool/ToolRegistry.java) · [对话存储](../backend/src/main/java/com/linkmind/conversation/session/SessionService.java)

## 如何迁移旧数据和停用旧入口

1. **确认历史归谁。** 部署者确认 `local` 历史应由哪个已验证账号认领；若选择不认领，按约定保留为独立归档。回放身份及其数据需要与正式账号区分。并发注册、相同邮箱或第一个登录账号都不会触发自动认领。
2. **先演练映射和冲突。** 核对涉及的会话及关联记录数量，保留原会话、消息、轮次和事件 ID。目标账号已有 `MAIN` 时，在迁移前显式选定保留为主会话的一条，并确定另一条历史如何继续访问。无冲突时可以只更新受影响会话的归属字段。对仍排队或运行的轮次，先按商定规则完成、暂停或取消，避免切换期间以旧身份继续派发。
3. **切换并验收。** 把正式账号接到 Web、SSE 和轮次领取，失效旧会话，退出临时登录路径。核对迁移前后会话与消息数量，并验证其他账号无权访问。如果切换失败，按事先验证的备份和回退流程恢复账号映射与服务状态，避免留下部分迁移的数据。

当前 `MAIN` 由数据库的 `conversation_private_main` 部分唯一索引约束。迁移范围以实际环境的持久化记录为准，额外核对运行环境中以用户名标识的工具授权或配置，逐项确认其目标和范围。 [归属约束](../backend/src/main/resources/db/migration/V1__conversations.sql) · [工具配置](../backend/src/main/java/com/linkmind/replay/RoomTools.java)

## 技术选型需要决定什么

| 候选路线 | 谁承担账号生命周期 | 评估重点 |
| --- | --- | --- |
| 托管身份服务 | 服务商提供注册、验证、找回及会话管理能力。LinkMind 做身份映射、应用会话和业务授权。 | 数据和运行环境要求、可用性、迁出方式、邮件和会话撤销的实际闭环。 |
| 自托管身份服务 | 使用已有实现并由部署者运营。Keycloak 是可评估的开源实例。 | 部署、升级、邮件投递、备份、密钥与账号恢复的维护成本。 |
| 应用内账号模块 | LinkMind 自己维护账号、凭证及恢复流程，复用所选框架的认证和会话原语。 | 有无必须应用内控制的需求，能否承担密码策略、邮件投递、运维与完整验收。 |

先确认注册面向邀请用户还是公开开放，正式部署是否允许依赖外部身份服务，以及旧 `local` 数据认领对象。之后用同一组验收场景评估候选的用户体验和运行依赖。Keycloak 官方指南提供自注册、邮件和找回能力的参考。Spring Security 的官方文档提供 Spring Web 应用接入 OIDC 和 CSRF 的参考。实际版本组合和环境适配在选型时验证。 [Keycloak 管理指南](https://www.keycloak.org/docs/latest/server_admin/) · [Spring Security 登录](https://docs.spring.io/spring-security/reference/servlet/oauth2/login/index.html) · [Spring Security CSRF](https://docs.spring.io/spring-security/reference/servlet/exploits/csrf.html)

**体验参照。** OpenAI Dots 的官方说明以登录后的 ChatGPT 账号与工作区为私人助手入口，并有独立的外部网站登录环节。这支持 LinkMind 把产品账号、个人助手归属和外部工具授权分开。官方资料描述的是托管产品体验，底层凭证实现无法由该资料确认。本地参考里的 FreeHand 登录实现服务于模型请求授权，DSH 原型的授权设计说明了允许名单和动作委托的边界。两者分别为 LinkMind 的外部身份和动作授权提供参考，正式注册与工作区会话仍需单独验证。 [Dots 入门](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot)

## 怎样验收替换完成

用正常 Web 入口，在接近正式部署的环境里准备账号 A、账号 B，以及一份可安全迁移的旧 `local` 测试数据。涉及邮箱或身份服务的项，用所选方案和可访问的测试邮箱走完整闭环。

| 做什么 | 怎样算通过 |
| --- | --- |
| 注册 A、完成验证并登录 | 验证前不能访问私人工作区，验证后可创建主会话。重复提交只产生一个账号。 |
| A 在服务启动后注册并发消息 | 无需重启，轮次可从 `QUEUED` 推进并通过 SSE 返回回复。刷新能读到同一个会话的历史。 |
| B 使用 A 的会话 ID、轮次 ID 请求历史、订阅或取消 | 服务端拒绝访问。A 的记录和状态保持原样，B 得不到任何私有事件。两账号的工具授权按各自配置核对。 |
| A 从另一标签页退出、重置密码，或由管理员停用 | 失效范围与会话策略一致，旧 Cookie 不能继续访问对应会话；已打开的 SSE 在约定时限内终止。过期或已消费的重置链接无法再次使用。 |
| 迁移旧 `local` 历史并核对 `MAIN` 冲突 | 指定账号能打开原历史和轮次，其他账号看不到。无数据丢失或自动合并，已演练回退。 |
| 检查旧入口和回放模式 | 正式前端没有本机快捷登录入口，旧快捷登录路由和旧会话不能建立正式身份。测试身份只在预期测试环境可用。 |

**通过口径。** 真实浏览器请求、持久化归属、轮次执行及相应测试邮箱或身份服务日志能相互印证。模拟回放可验证边界和失败分支，邮件送达、提供方认证与注销联动需用实际选定的集成确认。

## 变更记录

- 2026-12-09 · 建立替换临时 `local` 登录模块的提案，记录迁移与验收标准。技术选型待定。
