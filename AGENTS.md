# LinkMind

## 大道至简 · Simplicity first

Choose the simplest solution that fully meets current needs. Every added layer must solve a concrete problem.

Organize code by capability. Keep related behavior, persistence and internal types together. Expose only what other packages need.

## Do not hardcode agent behavior

- The model decides whether to answer, clarify or propose an action. No keyword or regex routing, prompt decision trees or demo-specific branches.
- The backend enforces identity, visibility, permissions and execution from trusted state. Honor existing memory grants within scope. Model proposals cannot expand them.
- Treat demos as acceptance tests. Equivalent wording should yield equivalent behavior under the same context and permissions.

## Keep the runtime business-agnostic

- Run every session through the same turn loop. Keep tool names, business decisions, channel protocols and replay fixtures out of the loop.
- Let each provider declare its context, tool contract and execution constraints. Recheck trusted inputs and permissions at dispatch. Preserve evidence through cancellation and recovery.

## Design references

- Start with named projects and relevant code in `../reference/`. Benchmark user-visible behavior against OpenAI Dots. Distinguish observed behavior, source evidence and LinkMind proposals.
- Prefer reuse. Design from scratch only on explicit request.

## Project boundaries

- Keep the frontend and Spring Boot backend independently buildable in one repository.
- [Product decisions](docs/product-decisions.md) govern scope, behavior and demo acceptance. [Backend architecture](docs/backend-architecture.md) governs implementation boundaries. Record only confirmed decisions or requested edits in the relevant document.

## Version releases

- For each release, follow [the release checklist](docs/releases.md). Reconcile the release range, active parallel changes, untracked files and verification evidence before finalizing both the public notes and creator-only engineering chapters.
- Keep the product version in the published catalog. Never expose private chapters through public assets, user memory or inherited tool receipts.
