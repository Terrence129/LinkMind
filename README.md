# LinkMind

[中文说明](README.zh-CN.md) · [Architecture](docs/backend-architecture.md) · [Documentation in Chinese](docs/README.md) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)

LinkMind is a personal research project about building an AI assistant that can explain what it remembers and what it actually did. It runs as a local web app with a Chinese interface. You host the application and database. You choose which model providers and services, if any, receive data.

Consider a request to compare a company's profit with its operating cash flow. A useful answer should let you distinguish the retrieved figures from a calculation, inspect the source and see what evidence is missing. LinkMind uses a shared conversation loop, scoped tool calls and persisted results to explore that workflow. See the [financial research example](backend/src/main/resources/releases/1.6.0/whats-new.md) and its [coverage limits](docs/finance/coverage.md).

## What you can try

| In the app | What to expect |
| --- | --- |
| Accounts and workspace | Register, sign in, browse settings and read release notes without a model key. The assistant sidebar returns to one ongoing conversation. New chats keep separate histories. |
| Conversations and delegated work | With a configured model, send follow-ups during generation, queue or interrupt a turn, revisit a branch and follow a delegated task through its questions and results. |
| [Reminders and follow-ups](docs/agent/automation.md) | Ask for a one-time reminder, a recurring schedule or ongoing monitoring with your permission. Open **活动** (Activity) to see when a task ran, its latest result and its action history. |
| Memory | Inspect the basis for remembered information, correct it or request forgetting. Background consolidation and local semantic ranking have separate configuration. |
| Tools and channels | Explore scoped connectors, evidence-backed financial analysis and optional channel integrations. Actual actions require capabilities, access and service-specific setup. |

This is a research workspace with evolving interfaces and database migrations. The [decision log](docs/product-decisions.md) contains goals as well as implemented behavior. Check the [acceptance record](docs/acceptance.md) for the difference between a simulated replay and a live service test. The source tree does not ship a model, connected accounts or a turnkey public server.

## Quick start without API keys

Use a clean clone and a terminal without provider credentials or LinkMind test variables. The first build downloads public dependencies from Maven Central and npm.

- Install **JDK 21** and set `JAVA_HOME`. The repository includes the Maven Wrapper.
- Use **Node.js 22.12+ or 24** with npm, and **Python 3.10+** for the optional disposable preview.
- For the preview, install **PostgreSQL 18** with [pgvector](https://github.com/pgvector/pgvector#installation) for that same installation. Put `initdb`, `pg_ctl` and `psql` on PATH. No existing database service is needed. Use a regular OS account. The vector extension is required for migrations even when local inference is off.

```sh
git clone https://github.com/Terrence129/LinkMind.git
cd LinkMind
cd backend
./mvnw -B clean verify
cd ../frontend
npm ci --ignore-scripts --no-audit --no-fund
npm run build
cd ..
python3 -I scripts/local-demo.py
```

On Windows PowerShell use `.\mvnw.cmd -B clean verify`, `npm.cmd` and `python -I scripts/local-demo.py`. To run a noninteractive smoke test instead, append `--check` to the last command.

Open the printed **loopback URL** in a private browser window. Choose **注册** (register), enter a temporary username and a unique passphrase of at least 15 characters, then select **创建账号** (create account). Try **设置** (settings) or **What's New**. An empty model list is expected. **退出** signs out.

The [preview script](scripts/local-demo.py) creates a temporary cluster, a limited database login and random loopback ports. It starts the built JAR and Vite preview with a fresh home directory, without reading the root `.env.local` or forwarding provider keys. It disables background memory consolidation. Use synthetic data and leave external services disconnected. **Ctrl+C discards the preview database.** The helper does not block outbound network access.

## Keep a workspace or connect a model

1. Create a new database on your own local PostgreSQL server with a dedicated non-superuser owner. Ask the database administrator to run `CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;` in that database. Make sure the owner can create objects in the public schema. Flyway changes the database, so keep experiments away from shared or production databases.
2. Copy [`.env.example`](.env.example) to `.env.local` at the repository root. Set the database name, role and password. The backend reads Java properties from its working directory. Never put a secret under `frontend/` or in a `VITE_*` variable.
3. From `backend/` run `./mvnw spring-boot:run` and from `frontend/` run `npm run dev` in another terminal. Open [127.0.0.1:5173](http://127.0.0.1:5173). The frontend proxies `/api` to port 8080. The shared JetBrains **run dev** configuration starts the frontend only.
4. To opt in to generation, supply your own `OPENAI_API_KEY` or `DEEPSEEK_API_KEY` to the backend and restart it. For an explicit endpoint, use the [model settings](README.zh-CN.md#本机启动). Leave all provider keys and endpoint settings empty to keep generation off. Check inherited process variables too.

A configured provider can receive prompts, files, memory or tool results. Provider calls may incur charges. With a DeepSeek key, web search and fetch can send queries or URLs to DeepSeek even when another chat model is selected. Speech, account linking and external channel delivery are separate opt-ins. Review [channel setup](docs/channel/README.md) before connecting anything. The optional native WeChat component requires a separate Apple Silicon build. Keep the app on loopback.

## How the pieces fit

```text
Browser  →  React / TypeScript  →  Vite /api proxy  →  Spring Boot
                                                        ├─ accounts and conversations
                                                        ├─ agent loop → models and tools
                                                        └─ MyBatis → PostgreSQL + pgvector
```

The model proposes actions. The server checks identity, visibility and permissions, then records results for replay and review. Start with the [backend walkthrough](docs/backend-walkthrough/README.md), [memory design](docs/memory/README.md), [connector guide](docs/connector/README.md) or [frontend notes](docs/frontend/README.md). Most engineering notes are in Chinese.

## Testing and troubleshooting

- `clean verify` compiles, runs the default tests and packages the backend. Database suites, benchmarks and live probes have separate opt-ins. Read the skipped count before reporting coverage.
- `npm run build` runs TypeScript checks and Vite. `python3 -I scripts/local-demo.py --check` then checks the UI entry point, proxied health endpoint, anonymous session and registration against a fresh database.
- For a persistent workspace, open [the proxied health endpoint](http://127.0.0.1:5173/api/health). A 503 indicates a database connection problem. A 200 confirms a basic query, while registration also exercises migrations. If `vector` is missing, check `pg_config --sharedir` against the server installation.
- See [CONTRIBUTING.md](CONTRIBUTING.md) before running replay scripts. Some modes contact paid providers or write to a configured database.

## License

Original LinkMind contributions are available under the [MIT License](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md) and [connector credits](CONNECTOR_NOTICES.md) for upstream code, icons, dependencies and separate distribution considerations.
