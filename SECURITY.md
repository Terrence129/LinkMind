# Security

## Report privately

Please keep potential security issues out of public issues, pull requests and discussions. If this repository offers **Report a vulnerability** in its [Security tab](https://github.com/Terrence129/LinkMind/security), use that private form. Otherwise use the contact information linked from the [maintainer’s public profile](https://github.com/Terrence129) to request a private channel. Send only a short, non-sensitive introduction until the channel is confirmed.

Include the affected commit, operating system, component, expected security boundary, observed behavior and potential impact. A minimal reproduction using synthetic data from your own isolated instance is helpful. Remove tokens, cookies, personal paths and account identifiers. Do not attach live credentials, raw logs, private messages, database exports, financial records, QR codes or browser profiles.

This is a personal research project. Reports against the current default branch are most useful. There is no guaranteed response time or maintained backport schedule.

## Running the application

- Keep the backend, frontend and PostgreSQL on loopback. Use a fresh database and a dedicated role. Never expose the development proxy, registration flow or test fixtures on the public internet.
- Treat the database, local channel directories, generated files and replay output as sensitive. Restrict access and keep independent backups before migrations. The [temporary preview](README.md#quick-start-without-api-keys) is for synthetic data. Close it with Ctrl+C.
- Store provider credentials in backend-only settings. Review what is sent to the selected model, search, voice or channel provider and what it can do with the account. Leave unused integrations unconfigured. Use test accounts, minimal permissions and a private browser window.
- Application roles restrict what the running UI and API return. Source files and packaged resources can be read directly by anyone with the repository or JAR, including the engineering sections of release notes. Never put private material there.

If a credential may have been published, revoke or rotate it with the provider, review access and notify the maintainer privately. A later commit removing a value does not remove it from history or existing copies.
