# LinkMind

## Scope

- Keep the frontend and Spring Boot backend independently buildable. Do not create nested Git repositories.
- Work only on the requested scope. Do not add frameworks, generic connector infrastructure, or placeholder packages without a concrete need.
- Keep secrets, private exports, databases, and chat transcripts out of Git. Commit only safe defaults and environment-variable placeholders.

## Read and update project decisions only as needed

- `docs/product-decisions.md`: Consult it for product scope, user-facing behavior, or demo acceptance.
- `docs/backend-architecture.md`: Consult it for backend boundaries, persistence, models, channels, or configuration.
- Neither document is required reading for every task. Find the relevant heading with a targeted search and read only that section. Read both only when work affects both scopes.
- Update the relevant section only when the user confirms a decision or asks for a documentation change. Keep proposals and unverified results labeled; append a short changelog entry for material changes. Do not copy the same detail into both documents.
- Treat these repository copies as the local working references. Do not read or edit the Space originals by default. If current user direction differs, follow it; do not silently synchronize or overwrite either copy.
