# Contributing to LinkMind

English and Chinese reports are welcome. Start with the [quick start](README.md#quick-start-without-api-keys). A normal source build needs no sibling reference repositories, paid API keys or native channel binaries.

## Choose a small change

1. Check existing issues. For a bug, describe what a person saw and how to reproduce it with invented data. For a feature, identify the user decision or task it should improve. Discuss changes to the permission model, database format or supported platforms before a large implementation.
2. Branch from the current default branch in your fork. Keep each commit focused. Link any relevant issue in the pull request.
3. Read [AGENTS.md](AGENTS.md) and the [design principles](docs/simplicity.md). The [documentation index](docs/README.md) leads to module-specific decisions and acceptance cases. For optional upstream comparisons, use public sources with compatible terms and record the revision and attribution. Do not bring in third-party reference trees or private data.

## Engineering boundaries

- The model can propose an action. Keep authority in the backend. Check identity, source visibility and permissions just before dispatch. Include a rejected or revoked case alongside a success case. Never special-case a demo prompt.
- Keep execution evidence through retries, cancellation and recovery. A tool result and the user-visible outcome can differ. Check both.
- Add a new versioned SQL migration instead of editing one already released. Coordinate the next available version with other changes. Exercise an empty database and a disposable upgrade with synthetic data. Never run migration tests on your workspace database.
- For UI changes, try the actual entry point at both desktop and phone widths. Check keyboard access and the empty, error and retry states. Use a synthetic account for screenshots.

## Run checks from the repository root

Use a clean checkout and a fresh shell without inherited provider keys, database variables, live probe flags or local configuration. On Windows use `.\mvnw.cmd` inside `backend`, `npm.cmd` inside `frontend` and `python` for Python 3.

```sh
(cd backend && ./mvnw -B clean verify)
(cd frontend && npm ci --ignore-scripts --no-audit --no-fund && npm run build)
python3 -I scripts/local-demo.py --check
git diff --check
git diff --cached --check
git status --short
```

The preview needs the PostgreSQL tools and pgvector described in the [README](README.md). It uses built assets, so rebuild after changes. It checks the frontend, database health through the proxy, an anonymous session and real registration. It makes no model request. To try the UI, omit `--check`. If you change a specific backend component, you can also run a focused test such as `./mvnw -Dtest=ReleaseCatalogTest test` in `backend/`.

Record the number passed, skipped and failed from Maven and the exact scope you exercised. The default suite intentionally skips conditional database, model, channel and benchmark cases. **Do not enable every environment flag.** Some tests use a configured database when `LINKMIND_DB_PORT` is present. Some [advanced replays](README.zh-CN.md#回放记忆) call external services or incur charges. Inspect their prerequisites first. Use a separate test cluster, a disposable user and synthetic inputs. A simulated protocol test does not establish model quality or real delivery.

## Open a pull request

Describe the behavior change, verification steps and any untested platforms or dependencies. Include migration and recovery notes where relevant. Mention new dependencies, their licenses and whether they enter a shipped artifact. Update [third-party notices](THIRD_PARTY_NOTICES.md) and related guides when appropriate.

Review the staged diff for personal paths, IDE state, credentials and generated outputs. Keep logs, chat exports, contact lists, recovery codes, screenshots of real accounts, model weights and browser profiles out of Git. For suspected security issues, use [private reporting](SECURITY.md).

Submit only work you have the right to contribute under the [project license](LICENSE). Retain upstream attribution and separate terms for third-party materials.
