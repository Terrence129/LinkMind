# LinkMind

[English](README.md) · [贡献指南](CONTRIBUTING.md) · [私下报告安全问题](SECURITY.md) · [第三方声明](THIRD_PARTY_NOTICES.md)

LinkMind 是一项个人研究项目，探索私人助手怎样保留可追溯的记忆、按授权调用工具，并把工作的依据和结果交还给用户。网页与数据库可在本机运行。启用外部模型、搜索、语音或渠道后，相关数据可能发送给对应服务商并产生费用。

## 无密钥体验

从干净克隆开始。准备 JDK 21、Node.js 22.12 以上的 22 系列或 24 系列、npm、Python 3.10+ 和带 [pgvector](https://github.com/pgvector/pgvector#installation) 的 PostgreSQL 18。将同一安装里的 `initdb`、`pg_ctl`、`psql` 加入 PATH。首次构建会下载公开依赖。请使用普通系统账号和没有个人密钥、专项测试变量的终端。

```sh
git clone https://github.com/Terrence129/LinkMind.git
cd LinkMind
(cd backend && ./mvnw -B clean verify)
(cd frontend && npm ci --ignore-scripts --no-audit --no-fund && npm run build)
python3 -I scripts/local-demo.py
```

Windows PowerShell 的分步命令见[英文启动指南](README.md#quick-start-without-api-keys)。在隐私窗口打开终端最后显示的回环地址，点「注册」创建临时账号。使用独立的测试口令，至少 15 个字符。可查看工作区、设置和更新记录。没有配置模型时，列表为空。

[临时启动脚本](scripts/local-demo.py) 创建独立数据库和随机端口，不继承模型密钥或根目录的 `.env.local`。请只输入合成数据，不连接个人服务。按 Ctrl+C 退出，临时数据随之清理。加 `--check` 可自动检查首页、健康接口、未登录状态和空库注册后退出。它不会阻断网络。

## 项目与文档

[文档导航](docs/README.md) · [产品决策](docs/product-decisions.md) · [跨模块验收](docs/acceptance.md) · [Dots 能力清单与技术调研](docs/agent/dots.md)

当前版本 [1.6.0 · 利润涨了，现金跟上了吗？](backend/src/main/resources/releases/1.6.0/whats-new.md)。侧栏 **What's New** 提供产品更新和创建者技术档案。参见[版本维护与验收](docs/releases.md)。

侧栏的「私人助手」固定打开主会话，「新建对话」开启独立话题。普通聊天仍可使用已授权的助手能力和持续委托。页面通过 Vite 同源代理访问 Spring Boot，消息、轮次、工具回执和可重放的流事件保存在 PostgreSQL。登录后可选择模型、发送消息，在生成期间补充要求，从历史中继续对话。`GET /api/health` 继续用 MyBatis 检查 PostgreSQL 连通性。

在原对话安排单次提醒、按日历重复或按授权持续关注。在「活动」查看事项、实际时刻、最近结果和操作记录。参见[定时与持续跟进](docs/agent/automation.md)。

后端的启动、登录、一次模型调用及各文件的方法解释见[后端源码走读](docs/backend-walkthrough/README.md)。

## 本机启动

以下为保留数据的开发方式。先完成上面的构建，再从项目根目录分别打开两个终端。示例使用 macOS。

**1. 连接本机 PostgreSQL。** V56 起需要服务端安装 [pgvector](https://github.com/pgvector/pgvector)。本机使用 PostgreSQL 18，首次迁移由有权限的账号在 `public` 创建 `vector` 扩展，或请管理员预先创建。关闭本地语义模型仍需要扩展。

请新建专用数据库和非超级用户角色，授予该角色在目标库 public 下创建对象的权限。请让管理员在该库运行 `CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;`。Flyway 会修改目标库，请勿指向日常工作库或生产库。将根目录 [.env.example](.env.example) 复制为 `.env.local`，填写本地连接信息。前端目录禁止存放密钥。

```sh
psql -X -h 127.0.0.1 -p 5432 -U your_local_role -d your_new_database -c 'SELECT 1;'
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
| `LINKMIND_DB_USER` | 默认使用运行后端的系统账号。推荐显式指定专用数据库角色 |
| `LINKMIND_DB_PASSWORD` | 空。启用数据库密码认证时，在后端进程环境中设置 |
| `LINKMIND_INITIAL_ADMIN_PASSWORD` | 默认空。仅在[初始化管理员并迁移旧数据](docs/local/account-system.md#初始化管理员与迁移)时设置一次。已存在的管理员不会重设密码 |
| `LINKMIND_RELEASE_CREATOR` / `LINKMIND_DOUYIN_OWNER` | 分别指定创建者和抖音所属账号的内部 UUID。[内置微信](docs/channel/wechat-client.md)由登录用户确认绑定。默认留空，按需独立配置。抖音首次[扫码后确认绑定](docs/channel/douyin.md#当前实现怎样复测)，无需预填抖音 UID |
| `TELEGRAM_BOT_TOKEN` / `LINKMIND_TELEGRAM_OWNER` | 可选的本机 Bot 令牌和获准绑定该 Bot 的 LinkMind 账号 UUID。也可从 [Telegram 设置](docs/channel/telegram.md) 手动绑定。两种方式均需另行启用和配对。 |
| `LINKMIND_WEB_ORIGIN` | `http://127.0.0.1:5173`，必须与浏览器地址匹配 |
| `OPENAI_API_KEY` | 启用 OpenAI。对话页从该账号的官方目录加载全部可见的 GPT‑6 及以后型号，通过 Responses API 使用 |
| `DEEPSEEK_API_KEY` | 启用 DeepSeek Pro（`deepseek-v4-pro`）与 Flash（`deepseek-flash`），在同一对话页选择 |
| `LINKMIND_MODEL_URL` / `LINKMIND_MODEL_PROVIDER` / `LINKMIND_MODEL_ID` / `LINKMIND_MODEL_KEY` | 可选的显式端点、显示名、模型 ID 和后端凭据。第二组使用 `LINKMIND_ALT_MODEL_*` |
| `LINKMIND_MODEL_PROTOCOL` / `LINKMIND_ALT_MODEL_PROTOCOL` | `compatible-text`（默认）、`openai-responses` 或 `deepseek-chat` |
| `LINKMIND_STREAM_IDLE_SECONDS` | 默认 300 秒，上游连接的读取超时 |
| `LINKMIND_MAX_STEPS` / `LINKMIND_TURN_TIMEOUT_SECONDS` | 本人预算默认 1000 步、1800 秒。还受[各类会话的单轮上限](docs/agent/README.md#预算和思考强度)约束 |

后端 HTTP 和 JDBC 默认使用 `127.0.0.1`。后端配置位于 [application.properties](backend/src/main/resources/application.properties)。

开发模式启动后端时会自动读取仓库根目录下受 Git 忽略的 `.env.local`。使用普通的 `KEY=value` 配置，两家模型也可通过启动进程的环境变量配置。用 IntelliJ 直接运行 `LinkMindApplication` 时工作目录设为仓库根目录，`spring-boot:run` 已配置该目录。修改凭据后重启后端并刷新页面。

打开或刷新对话页会读取模型目录。生成中的轮次保留原模型，选择另一模型并发送会创建排队的新轮。

**3. 启动前端。**

```sh
cd frontend
npm ci
npm run dev
```

打开 [http://127.0.0.1:5173](http://127.0.0.1:5173)。若修改后端端口，前端终端也需设置同一个 `LINKMIND_HTTP_PORT`。若改前端端口，同时更新后端的 `LINKMIND_WEB_ORIGIN`。使用用户名和密码登录，或点击「注册」创建独立账号。点击侧栏用户名进入「账号与安全」，可改密并生成一次性恢复码。原工作区由管理员接收，普通注册不会认领历史数据。回放启动的 `replay-a`、`replay-b` 分别使用每次运行生成的密码。配置模型后，点击「新建对话」，选模型并发送。

语音为可选功能。当前接入阿里云百炼国际站（新加坡），中国站（北京）方案待适配。见[两套方案的开通、配置与试用](docs/voice/README.md#开通与配置)。

## 联网与来源

> 以下为进阶开发和回放记录。包含 `--live`、`*-live`、`--catalog` 等模式的命令可能会向外发送数据、触发计费或写入配置的数据库。请使用单独的测试库和已获授权的测试账号。默认体验无需执行。文中的模型标识与环境版本为记录时的示例，以实际服务商和账号可用范围为准。

新对话优先使用账号可选的 `gpt-6.1-terra` 和高思考强度。若不可用，沿用现有可用模型顺序。续聊保留上一轮的模型和强度，可在输入框调整。

Web 私人助手和普通对话在支持工具调用的模型上共用 [DeepSeek Search 与 Fetch](https://api-docs.deepseek.com/zh-cn/guides/search/)。后端配置 `DEEPSEEK_API_KEY` 后，输入框默认「自动联网」。选「联网搜索」表示本条主动要求查证，发送后恢复原设置。「关闭联网」在当前浏览器按账号和对话保存，停用新轮次的网页搜索和读取，其他应用权限保持不变。在途任务保留原选择，需立即停下可使用停止按钮。

搜索词或公开网址会发送给 DeepSeek，即使用的是 GPT。搜索、页面读取按服务商规则另计费，未计入模型 Token 费用上限。桌面悬停引用可预览，点击打开原文。手机点按预览后打开原文。「来源」分列回答引用和其他返回的网页，并可展开搜索记录。网址匹配回执只说明来源确实返回过，仍需对照原文判断结论。

配置两家密钥后，执行 `./scripts/run-conversation-replay.sh --web-live`，用隔离的合成用户验证开关、请求、引用和响应式布局。此命令调用真实模型和搜索服务，产生费用。已有服务运行时可通过 `LINKMIND_REPLAY_HTTP_PORT` 和 `LINKMIND_REPLAY_WEB_PORT` 另选端口。

## 在真实 Chromium 中回放对话第 1–3 步

先在隔离测试实例新建 `linkmind_demo` 并确保可连，以及端口 `5173`、`5174`、`8080`、`8082`、`8083`、`9091` 空闲。首次使用时，从仓库根目录安装前端开发依赖和 Chromium。

```sh
npm --prefix frontend ci
frontend/node_modules/.bin/playwright-core install chromium
```

之后运行 `./scripts/run-conversation-replay.sh --text`。脚本会在启动服务前检查 Playwright 和 Chromium。已有其他安装时，可以通过 `LINKMIND_PLAYWRIGHT` 或 `LINKMIND_CHROMIUM` 分别指定包目录或浏览器可执行文件。脚本生成两套合成身份凭据，启动可控模型端、同库竞争领取的两个回放后端以及常规配置的文本后端。全部服务只监听回环地址。浏览器依次验证流式首段、重复提交、丢回执后的重试、刷新与订阅间隙、A/B 会话、跟进顺序、排队取消、跨身份拒绝及异常流。临时目录保存执行日志和截图，`EVIDENCE` 行列出可在 `linkmind_demo` 核查的会话和轮次 ID。脚本退出时停止自己启动的进程。回放身份的合成记录保留，常规配置的注册、登录、恢复与停用测试使用独立的临时 schema，结束后自动清理。 [Agent Runtime 设计与验收](docs/agent/README.md)

## 回放双模型、工具与在途纠正（第 4 步）

- `./scripts/run-conversation-replay.sh --tools` 启动两种模型流夹具，验证分片、回执配对、在途纠正、派发竞争、结果未知、授权变化、换模型和超时。
- `./scripts/run-conversation-replay.sh --catalog` 用两家 API Key，在常规对话页逐项检查 OpenAI 账号可见的 GPT‑6 及以后型号，以及 DeepSeek Pro、Flash。
- `LINKMIND_OPENAI_MODEL=gpt-6.2-astra LINKMIND_DEEPSEEK_MODEL=deepseek-v4-pro ./scripts/run-conversation-replay.sh --live` 使用两家真实模型与本机只读会议室夹具。将 DeepSeek 型号改为 `deepseek-flash` 可回放 Flash。运行前在环境中配置两家 Key。

若开发服务已占用默认端口，使用 `LINKMIND_REPLAY_WEB_PORT`、`LINKMIND_REPLAY_HTTP_PORT`、`LINKMIND_REPLAY_PEER_HTTP_PORT` 和 `LINKMIND_REPLAY_FIXTURE_PORT` 指定隔离端口。`--text` 的常规对照实例也支持 `LINKMIND_REPLAY_NORMAL_WEB_PORT` 与 `LINKMIND_REPLAY_NORMAL_HTTP_PORT`。真实回放使用合成消息及独立账号，请求证据保存在运行时打印的临时目录，内容经过推理字段处理，凭据头不进入记录。

真实回放脚本需要在其进程环境中显式配置授权的测试凭据。请通过安全的环境注入方式提供，勿将 Java 属性文件当成 shell 脚本执行。

## 回放停止、进程恢复和长历史（第 5–6 步）

- `./scripts/run-conversation-replay.sh --runtime` 使用真实 Chromium、受控模型和本机数据库。覆盖执行设置、双页停止、断线重试、分片合并和过期回放、进程退出、重复恢复、摘要预算、来源变化以及受控超窗。退出测试会终止这次回放自己的后端进程。清理验收限定为本次创建的合成会话。
- `LINKMIND_EVENT_MERGE_MILLIS=0 LINKMIND_REPLAY_CASE=stream ./scripts/run-conversation-replay.sh --runtime` 以相同的 400 个密集分片建立逐片写入对照。
- 配置两家凭据后运行 `LINKMIND_OPENAI_MODEL=gpt-6.2-astra LINKMIND_DEEPSEEK_MODEL=deepseek-v4-pro ./scripts/run-conversation-replay.sh --compact-live`。这是合成对话的真实模型验收，测试窗口会人为缩小以触发两次滚动压缩。设置 `LINKMIND_REPLAY_REVERSE=1` 可从 DeepSeek 开始，再切到 OpenAI。输出包含会话、摘要轮次和换模型轮次的 ID。用 `LINKMIND_REPLAY_CASE=stream` 可单跑短问写入量与首段显示基线。真实模型回放使用共享合成身份，应依次运行。

对话页的「执行设置」保存本人预算及所选模型的上下文配置。部署默认值在 [application.properties](backend/src/main/resources/application.properties) 中，新轮创建时保存当时的有效设置。费用是依据供应商用量和已配置费率得出的估算。使用未附公开规格的模型或自定义端点时，可通过 `LINKMIND_MODEL_CAPABILITIES` 提供精确模型 ID 及容量，例如 `[{"provider":"example","model":"text-a","capacity":{"window":131072,"maxOutput":16384}}]`。费用上限需要填写 `inputPerMillion` 和 `outputPerMillion`，也可选填 `maxInput` 和 `cachedInputPerMillion`。分片合并默认启用，事件删除需显式设置 `LINKMIND_EVENT_CLEANUP=true`，默认回放期限为 24 小时。升级已有后端时先停掉旧版执行进程，再启动支持租约和回放水位的版本。

## 回放三种在途发送方式

生成过程中可以选择「当轮改向」「排队发送」和「打断后发送」。待发队列支持编辑、重排和撤回。

- `./scripts/run-conversation-replay.sh --inflight` 回放两种模型协议的暂停、队列和丢确认时序。
- 配置两家凭据后，运行 `LINKMIND_OPENAI_MODEL=gpt-6.2-astra LINKMIND_DEEPSEEK_MODEL=deepseek-v4-pro ./scripts/run-conversation-replay.sh --inflight-live`，从普通聊天页验证两家真实模型。 [在途消息设计](docs/agent/README.md#在途消息怎样送达)

私人助手的事项卡片也可以直接补充要求、排队、暂停或继续指定事项。用 `LINKMIND_REPLAY_PART=work-controls ./scripts/run-conversation-replay.sh --delivery` 回放两个独立事项。在配置了两家模型凭据时，`--delivery-live` 可检查真实模型理解主聊天里的定向要求。 [事项控制设计](docs/agent/README.md#事项控制和恢复)

## 回放记忆

从普通对话或私人助手说出偏好，再开一个对话做相关任务。可在对话中询问依据、纠正或要求忘记。后台整理默认开启，日期按主机时区解释，可用 `LINKMIND_MEMORY_TIME_ZONE` 指定时区。给特定读者拟稿时，可在「执行设置」登记受众，也可以在消息输入框选中允许用于本次草稿的原文。

本机语义检索可选。在 Apple Silicon 上从仓库根运行 [`./scripts/setup-memory-models.sh`](scripts/setup-memory-models.sh)，需要 uv 和 Python 3.12。脚本校验并安装 [E5](https://huggingface.co/Xenova/multilingual-e5-small) 与 [mMARCO](https://huggingface.co/cross-encoder/mmarco-mMiniLMv2-L12-H384-v1) 的量化权重到 Git 忽略的 `.memory-models`。后端默认从工作目录读取，`LINKMIND_MEMORY_MODELS` 可指定受信任的绝对目录，设为空只用词项。运行时只在本地做向量计算和重排，正常对话与 Dreaming 仍用所选模型。

- `./scripts/run-conversation-replay.sh --memory` 使用 Chromium、两种受控模型协议和现有 PostgreSQL，覆盖跨会话取用、更正、遗忘、历史依赖及草稿授权。
- 配好两家模型凭据和型号后运行 `./scripts/run-conversation-replay.sh --memory-live` 验证真实模型生命周期，运行 `./scripts/run-conversation-replay.sh --memory-quality-live` 检查相反偏好、无偏好和无关任务。脚本打印本次合成账号的证据目录。
- 在 backend 下运行 `LINKMIND_MEMORY_DATABASE_TESTS=1 ./mvnw verify` 验证数据库行为并生成 JAR，再从仓库根运行 `node scripts/replay-memory-dreaming.mjs` 检查后台整理、协作来源及重启恢复。后者在同一数据库中使用本轮专属 schema。

- `LINKMIND_REPLAY_CASE=personal-learning ./scripts/run-conversation-replay.sh --memory-live` 从两种入口分别学习新目标，再换会话与模型检验接续、纠正及遗忘。
- `LINKMIND_REPLAY_CASE=menu-attribution ./scripts/run-conversation-replay.sh --memory-live` 核验吃素的是本人还是来宾，并在纠正归属后分别订餐。
- `LINKMIND_REPLAY_PART=worker-memory ./scripts/run-conversation-replay.sh --delivery` 从事项等待开始，核对纠正、撤权和重复唤醒后的实际请求。
- `./scripts/benchmark-memory-turns.sh --memory` 比较记忆接入前后的受控首字和终态耗时。改用 `--memory-live` 对照真实供应商，并增加后台整理开启时的一组数据。每组使用本地数据库中的临时 schema。

- `LINKMIND_SOCIAL_CASE=journey node scripts/replay-memory-dreaming.mjs OpenAI` 跟踪同一个条目从自然交代到两群隔离、重启换模型、撤权和遗忘。起始供应商换为 `DeepSeek` 可检验反向流程。两家凭据和型号均通过环境变量配置。使用 `LINKMIND_SOCIAL_CASE=domain` 可核对跨来源维修和指定日期取用。
- `LINKMIND_DREAMING_LOAD=1 LOGGING_LEVEL_COM_LINKMIND_MEMORY_DREAMING=DEBUG node scripts/replay-memory-dreaming.mjs` 测同一用户在 1 千、1 万和 10 万条历史下的后台积压。

要将所有私聊质量用例固定在同一后端构建，先执行一次 `backend/mvnw -f backend/pom.xml verify`，然后在仓库根运行下列命令。每组使用新账号，证据目录的 `backend.sha256` 可核对实际运行版本。个人学习与饮食回放也可通过 `LINKMIND_REPLAY_JAR` 指定同一构建。

```sh
export LINKMIND_QUALITY_JAR="$PWD/backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar"
failed=0
for sample in cup radio lessons booklet rehearsal backups expenses tickets kiln bike negatives; do
    LINKMIND_QUALITY_SAMPLE="$sample" ./scripts/run-conversation-replay.sh --memory-quality-live || failed=1
done
test "$failed" -eq 0
```

验收判据见[记忆设计与验收](docs/memory/README.md#9-怎样验收整个模块已经成型)。

## 构建和检查

两端可独立构建。Maven 的 `verify` 验证编译、默认测试和打包。上面的记忆验收命令另启用 PostgreSQL 集成测试。

```sh
(cd backend && export JAVA_HOME=$(/usr/libexec/java_home -v 21) && ./mvnw clean verify)
(cd frontend && npm ci && npm run build)
```

两端启动后，运行 `curl -i http://127.0.0.1:5173/api/health` 检查代理响应。登录页与工作区侧栏会在连接故障时提示并提供重试。收到 `503` 时，用上文的 `psql` 命令检查数据库连接。结束后在前后端终端按 Ctrl-C，本机 PostgreSQL 可继续运行。

## 已验证版本

| 环节 | 本机实测 |
| --- | --- |
| 前端 | Node 22.20.0、npm 10.9.3、React / React DOM 19.3.1、TypeScript 6.0.3、Vite 8.3.5 |
| 后端 | Corretto 21.0.4、Maven Wrapper 3.3.4、Maven 3.9.16、Spring Boot 4.1.2、MyBatis 3.5.19、MyBatis-Spring 4.1.0 |
| 数据库 | Homebrew PostgreSQL 18.7、pgvector 1.0.0、PostgreSQL JDBC 42.7.14 |

终端无法解析 Maven Central 和 npm registry，本次使用已有 Maven Wrapper 发行包、Maven 依赖和 npm 缓存完成构建。由于本机缺少 Spring Boot 4.2 和适用于 Boot 4 的 MyBatis Starter 构建缓存，阶段 00 采用 Spring Boot 4.1.2 和显式 `SqlSessionFactory` 配置。MyBatis 官方文档列出的 Spring 7、Java 17+ 兼容基线支持这条集成路径。未来引入 Spring AI 时需重新验证版本组合。Spring AI 2.1 基于 Spring Boot 4.2。 [Spring Boot 4.1 要求](https://docs.spring.io/spring-boot/4.1/system-requirements.html) · [MyBatis-Spring 要求](https://mybatis.org/spring/) · [MyBatis Starter 兼容表](https://mybatis.org/spring-boot-starter/mybatis-spring-boot-autoconfigure/) · [Spring AI 2.1 发布说明](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/) · [Vite 的 Node 要求](https://vite.dev/guide/)

本机从 npm 缓存执行 `npm ci`，随后执行 `npm run build`，均通过。Maven Wrapper 直接执行 `clean verify` 通过。临时 PostgreSQL 日志确认执行了 `SELECT 1`。在 Chromium 156.0.8078.4 的 390×844 视口上，验证了后端未启动时代理返回 `502`，数据库尚未启动时返回 `503`，以及数据库正常、停止、恢复时返回 `200 → 503 → 200`。页面显示了对应的连接状态。

开发代理随 `npm run dev` 启用。静态构建只输出前端资源，独立部署需配置同源 `/api` 转发。上表和连接故障回放来自阶段 00。当前对话验收以本节前面的 Chromium 回放为准。

### 持续委托和历史验收

- 私人助手用主会话接单，每个事项独立执行。主对话中的事项卡片显示已接单、待答、结果及实际回执；从事项问题直接答复会投递给对应 Worker。
- 普通聊天支持修改旧问题、重新生成分支、引用原文选区及按标题和正文找回。归档后仍可搜索。
- `LINKMIND_REPLAY_RESTART=OpenAI ./scripts/run-conversation-replay.sh --delivery` 从 Web 页面回放两种模型协议，包含后端重启、重复事件、双页答复、分支、搜索和断流恢复。
- 配置两家凭据后，运行 `LINKMIND_OPENAI_MODEL=gpt-6.2-astra LINKMIND_DEEPSEEK_MODEL=deepseek-v4-pro LINKMIND_REPLAY_EXTENDED=1 ./scripts/run-conversation-replay.sh --delivery-live`。这个模式使用真实模型和合成对话，工具及外部事件均来自本地夹具。断流由回放配置在真实模型收到工具回执后注入。
