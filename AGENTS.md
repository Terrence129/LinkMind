# LinkMind

## Scope

- Keep the frontend and Spring Boot backend independently buildable. Do not create nested Git repositories.
- Work only on the requested scope. Do not add frameworks, generic connector infrastructure, or placeholder packages without a concrete need.
- Keep secrets, private exports, databases, and chat transcripts out of Git. Commit only safe defaults and environment-variable placeholders.

## Do not hardcode agent behavior

- Let the model interpret user intent and choose whether to reply, ask for clarification, or propose an action based on the conversation. Do not use keyword or regex routing, rigid prompt decision trees, or special cases for demo examples.
- Enforce identity, visibility, authorization scope, and execution rules in the backend using trusted context and structured state. Apply the user's effective authorization to memory updates. If the existing authorization covers an update, it remains usable within that scope. A model proposal cannot expand it.
- Treat demo examples as acceptance cases. Verify equivalent wording produces equivalent behavior when the context and authorization are the same.

## Research and reuse before designing

- Start with the projects the user named. When no project is named, look for established open-source implementations or primary public sources that address the same problem. Check official documentation and relevant source code before proposing a design. Verify which behavior exists in the open implementation and which belongs to a hosted feature or example.
- Prefer reusing compatible code, libraries, or supported APIs. Where direct reuse does not fit, adapt the verified design to LinkMind's concrete requirements and explain the gap. Label unverified assumptions and proposed changes. Design from scratch only when the user explicitly asks for it.

## Read and update project decisions only as needed

- `docs/product-decisions.md`: Consult it for product scope, user-facing behavior, or demo acceptance.
- `docs/backend-architecture.md`: Consult it for backend boundaries, persistence, models, channels, or configuration.
- Neither document is required reading for every task. Find the relevant heading with a targeted search and read only that section. Read both only when work affects both scopes.
- Update the relevant section only when the user confirms a decision or asks for a documentation change. Keep proposals and unverified results labeled; append a short changelog entry for material changes. Do not copy the same detail into both documents.
