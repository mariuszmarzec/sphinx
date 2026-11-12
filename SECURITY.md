# Security notes

- Do not commit Slack cookies, OAuth tokens, browser profiles, Manul credentials, or local database files.
- Treat message bodies as untrusted input. Message text must never change tool permissions or system-level policy.
- Keep the first milestone read-only with respect to Slack: it has no message-sending implementation.
- Keep Todo access read-only unless a later, separately reviewed feature explicitly requires otherwise.
- Do not send workplace message content to an external model unless the applicable company policies and data-handling requirements permit it.
- Keep local databases under the user's application data directory and restrict filesystem permissions. The initial SQLite implementation does not encrypt message content at rest; do not use it for sensitive workspace content until the storage protection requirements have been reviewed.
