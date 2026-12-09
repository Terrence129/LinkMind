# LinkMind

## Scope

- Keep the frontend and Spring Boot backend independently buildable in one Git repository.
- Stay within the request. Add frameworks, connector infrastructure, or packages only for a concrete need.
- Keep secrets, private exports, databases, and transcripts out of Git. Commit safe defaults and environment-variable placeholders.

## Complete delivery

- Describe the complete user outcome in plans, progress updates, and handoffs. Cover the end-to-end workflow, relevant edge cases, failure handling, and acceptance criteria for the agreed scope.
- Organize implementation steps by dependency. Deliver the complete workflow within the agreed scope and verify it from the normal entry point before marking it complete.

## Do not hardcode agent behavior

- Let the model interpret the conversation and decide whether to answer, clarify, or propose an action. Avoid keyword or regex routing, prompt decision trees, and demo-specific branches.
- Enforce identity, visibility, authorization, and execution rules in the backend using trusted context and structured state. Honor existing grants for in-scope memory updates. Model proposals cannot expand a grant.
- Use demos as acceptance cases. With the same context and authorization, equivalent wording should produce equivalent behavior.

## Research and reuse

- Investigate before recommending a design or asking the user. Start with named projects, otherwise consult established open-source implementations or primary sources. Check relevant code in `../reference/`.
- Benchmark user-facing behavior against OpenAI Dots and, where relevant, other mainstream agents. Verify it through official documentation or reproducible interaction. Cite what users observe, what source code implements, and what that implies for LinkMind. Identify hosted-only features, examples, and remaining unknowns.
- Prefer compatible code, libraries, or supported APIs. If adaptation is needed, explain the gap and label proposals and assumptions. Design from scratch only on explicit request. Ask only about unresolved choices requiring user judgment.

## Project decisions

- Read relevant sections of `docs/product-decisions.md` for scope, behavior, and demo acceptance, or `docs/backend-architecture.md` for backend boundaries, persistence, models, channels, and configuration. Read both when the task spans both.
- Update the owning section only on a confirmed decision or requested documentation change. Label proposals and unverified results, and add a short changelog entry for material changes.
