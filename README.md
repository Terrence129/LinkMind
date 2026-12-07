# LinkMind

阶段 00 提供一个本地对话空页和数据库连接检查。页面打开时通过 Vite 的同源代理请求 `GET /api/health`。也可以点击「重新检查连接」。Spring Boot 通过 MyBatis Mapper 在 PostgreSQL 执行 `SELECT 1`，返回 `200 {"status":"up"}` 或 `503 {"status":"down"}`。后端未启动时，页面也会显示「连接不可用」。

## 本机启动

以下命令在 macOS 上从仓库根目录执行。前后端分别在两个终端运行。

**1. 连接本机 PostgreSQL。** 已在现有 PostgreSQL 服务上创建 LinkMind 专用库 `linkmind_demo`。连接地址为 `127.0.0.1:5432`，本机账号为 `chenyaqi`，密码留空。现有服务允许回环连接使用 trust 认证。阶段 00 只执行 `SELECT 1`。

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

后端 HTTP 和 JDBC 默认使用 `127.0.0.1`。后端配置位于 [application.properties](backend/src/main/resources/application.properties)。

**3. 启动前端。**

```sh
cd frontend
npm ci
npm run dev
```

打开 [http://127.0.0.1:5173](http://127.0.0.1:5173)。若修改后端端口，前端终端也需设置同一个 `LINKMIND_HTTP_PORT`。若 `5173` 被占用，可执行 `npm run dev -- --port <空闲端口>`。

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

开发代理随 `npm run dev` 启用。静态构建只输出前端资源，独立部署需配置同源 `/api` 转发。阶段 00 只验证本地链路，没有消息发送、模型切换、回复生成、认证、记忆、微信、业务表迁移或连接器。全新无缓存环境的依赖下载尚未验证。
