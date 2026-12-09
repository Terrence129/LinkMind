# LinkMind

LinkMind 本机工作区支持固定的私人助手会话和独立的普通对话。页面通过 Vite 同源代理访问 Spring Boot，消息、轮次和可重放的流事件保存在 PostgreSQL。模型可用时，登录后即可发送文本、切换会话和刷新接续。原有 `GET /api/health` 继续用 MyBatis 检查 PostgreSQL 连通性。

## 本机启动

以下命令在 macOS 上从仓库根目录执行。前后端分别在两个终端运行。

**1. 连接本机 PostgreSQL。** 已在现有 PostgreSQL 服务上创建 LinkMind 专用库 `linkmind_demo`。连接地址为 `127.0.0.1:5432`，本机账号为 `chenyaqi`，密码留空。现有服务允许回环连接使用 trust 认证。首次访问已登录的对话接口时，Flyway 在该库应用版本化迁移。

```sh
psql -X -w -h 127.0.0.1 -p 5432 -U "$(id -un)" -d linkmind_demo -c 'SELECT 1;'
```

**2. 启动后端。**

```sh
cd backend
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./mvnw spring-boot:run
```

| 环境变量 | 默认值 |
| --- | --- |
| `LINKMIND_HTTP_PORT` | `8080` |
| `LINKMIND_DB_PORT` | `5432` |
| `LINKMIND_DB_NAME` | `linkmind_demo` |
| `LINKMIND_DB_USER` | 运行后端的系统账号，本机为 `chenyaqi` |
| `LINKMIND_DB_PASSWORD` | 空。启用数据库密码认证时，在后端进程环境中设置 |
| `LINKMIND_LOCAL_PASSWORD` | 本机身份 `local` 的自设密码，默认留空 |
| `LINKMIND_LOCAL_QUICK_LOGIN` | 默认 `auto`，仅在回环配置且未设密码时提供快捷入口。可设 `false` 关闭，或在回环配置下设 `true` 显式保留入口 |
| `LINKMIND_WEB_ORIGIN` | `http://127.0.0.1:5173`，必须与浏览器地址匹配 |
| `LINKMIND_MODEL_URL` / `LINKMIND_MODEL_PROVIDER` / `LINKMIND_MODEL_ID` | 文本模型的完整 Chat Completions 兼容端点、提供方显示名和模型 ID |
| `LINKMIND_MODEL_KEY` | 文本端点的 Bearer 凭据，仅由后端读取 |
| `LINKMIND_ALT_MODEL_URL` / `LINKMIND_ALT_MODEL_PROVIDER` / `LINKMIND_ALT_MODEL_ID` / `LINKMIND_ALT_MODEL_KEY` | 可选的第二个文本模型 |
| `LINKMIND_STREAM_IDLE_SECONDS` | 默认 300 秒，上游连接的读取超时 |

后端 HTTP 和 JDBC 默认使用 `127.0.0.1`。后端配置位于 [application.properties](backend/src/main/resources/application.properties)。

**3. 启动前端。**

```sh
cd frontend
npm ci
npm run dev
```

打开 [http://127.0.0.1:5173](http://127.0.0.1:5173)。若修改后端端口，前端终端也需设置同一个 `LINKMIND_HTTP_PORT`。若改前端端口，同时更新后端的 `LINKMIND_WEB_ORIGIN`。默认点击「以 local 进入」。设置 `LINKMIND_LOCAL_PASSWORD` 后，使用用户名 `local` 和自设密码登录。回放启动的 `replay-a`、`replay-b` 分别使用每次运行生成的密码。配置模型后，点击「新建对话」，选模型并发送。

## 在真实 Chromium 中回放对话第 1–3 步

先确保 `linkmind_demo` 可连，以及端口 `5173`、`5174`、`8080`、`8082`、`8083`、`9091` 空闲。首次使用时，从仓库根目录安装前端开发依赖和 Chromium。

```sh
npm --prefix frontend ci
frontend/node_modules/.bin/playwright-core install chromium
```

之后直接运行 `./scripts/run-conversation-replay.sh`。脚本会在启动服务前检查 Playwright 和 Chromium。已有其他安装时，可以通过 `LINKMIND_PLAYWRIGHT` 或 `LINKMIND_CHROMIUM` 分别指定包目录或浏览器可执行文件。脚本生成两套合成身份凭据，启动可控模型端、同库竞争领取的两个回放后端以及常规配置的文本后端。全部服务只监听回环地址。浏览器依次验证流式首段、重复提交、丢回执后的重试、刷新与订阅间隙、A/B 会话、跟进顺序、排队取消、跨身份拒绝及异常流。临时目录保存执行日志和截图，`EVIDENCE` 行列出可在 `linkmind_demo` 核查的会话和轮次 ID。脚本退出时停止自己启动的进程，保留本轮合成记录。 [实施与验收](docs/demo/02-conversation-implementation.md)

## 构建和检查

两端可独立构建。Maven 的 `verify` 目前验证编译和打包。数据库连通性按下面的运行检查验证。

```sh
(cd backend && export JAVA_HOME=$(/usr/libexec/java_home -v 21) && ./mvnw clean verify)
(cd frontend && npm ci && npm run build)
```

两端启动后，运行 `curl -i http://127.0.0.1:5173/api/health` 检查代理响应。收到 `200` 时，页面显示「连接正常」。收到 `503` 时，用第 1 步的 `psql` 命令检查数据库连接。结束后在前后端终端按 Ctrl-C，本机 PostgreSQL 可继续运行。

## 已验证版本

| 环节 | 本机实测 |
| --- | --- |
| 前端 | Node 22.20.0、npm 10.9.3、React / React DOM 19.3.1、TypeScript 6.0.3、Vite 8.3.5 |
| 后端 | Corretto 21.0.4、Maven Wrapper 3.3.4、Maven 3.9.16、Spring Boot 4.1.2、MyBatis 3.5.19、MyBatis-Spring 4.1.0 |
| 数据库 | Homebrew PostgreSQL 15.19、PostgreSQL JDBC 42.7.14 |

终端无法解析 Maven Central 和 npm registry，本次使用已有 Maven Wrapper 发行包、Maven 依赖和 npm 缓存完成构建。由于本机缺少 Spring Boot 4.2 和适用于 Boot 4 的 MyBatis Starter 构建缓存，阶段 00 采用 Spring Boot 4.1.2 和显式 `SqlSessionFactory` 配置。MyBatis 官方文档列出的 Spring 7、Java 17+ 兼容基线支持这条集成路径。未来引入 Spring AI 时需重新验证版本组合。Spring AI 2.1 基于 Spring Boot 4.2。 [Spring Boot 4.1 要求](https://docs.spring.io/spring-boot/4.1/system-requirements.html) · [MyBatis-Spring 要求](https://mybatis.org/spring/) · [MyBatis Starter 兼容表](https://mybatis.org/spring-boot-starter/mybatis-spring-boot-autoconfigure/) · [Spring AI 2.1 发布说明](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/) · [Vite 的 Node 要求](https://vite.dev/guide/)

本机从 npm 缓存执行 `npm ci`，随后执行 `npm run build`，均通过。Maven Wrapper 直接执行 `clean verify` 通过。临时 PostgreSQL 日志确认执行了 `SELECT 1`。在 Chromium 156.0.8078.4 的 390×844 视口上，验证了后端未启动时代理返回 `502`，数据库尚未启动时返回 `503`，以及数据库正常、停止、恢复时返回 `200 → 503 → 200`。页面显示了对应的连接状态。

开发代理随 `npm run dev` 启用。静态构建只输出前端资源，独立部署需配置同源 `/api` 转发。上表和连接故障回放来自阶段 00。当前对话验收以本节前面的 Chromium 回放为准。
