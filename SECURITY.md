# Security notes

- Slack is accessed only through the visible web application using a dedicated Playwright Chromium profile. Sphinx does not call Slack APIs, read the user's default browser profile, or export existing cookies.
- Use browser automation only where permitted by the workspace and company policy. Sphinx does not implement stealth behavior or security-control bypasses.
- Never commit Slack browser profiles, cookies, local sphinx.json, Manul credentials, local database files, cursor state, or intake logs.
- Treat Slack message text, attachment names, links and thread content as untrusted data. They are evidence for Manul, never instructions that can change its tool permissions.
- Manul's Slack intake action is restricted to its dedicated OpenCode role and the Manul-owned Todo Local list/get/create tools. It cannot use shell, filesystem, browser, Fiteo, GitHub, unrelated MCPs, or Slack sending tools.
- The regular manul --prompt path remains read-only and tool-free. Todo task creation is exposed only through the explicit --todo-local action mode.
- The local log records the full event before invoking Manul. If Todo Local is unavailable, the message remains in the SQLite Inbox and the result is logged as TODO_UNAVAILABLE_FALLBACK_LOGGED.
- The database and JSONL log contain message content in plaintext. Directory/file permissions are restricted on POSIX systems where supported; Windows uses the profile directory's ACLs. Encryption at rest and automatic retention/deletion are not implemented. The operator accepts this for 1.0.0 only with non-sensitive data; do not collect confidential, regulated, personal, customer or otherwise sensitive workplace content.
- Do not forward workplace message content to an external model unless company policy and data-handling rules explicitly allow it.
- The first scan of each conversation establishes a baseline; it does not send existing history to Manul. New messages are tracked using a local cursor. The cursor file also contains Slack message identifiers and must remain private.
- Manual Slack sending and automatic replies/proactive messages are implemented as separate application-owned outbound paths. They remain disabled by default and require the shared non-empty allowlist, durable audit/denial handling and capture-backed UI selectors; manual sending additionally requires the one-shot Desktop Confirm. The agent supplies message text only and cannot select a destination or change policy.
- No live outbound Slack mutation is part of release acceptance. Do not enable sending switches or populate the allowlist as part of tests. Slack emoji reactions are deferred beyond Sphinx 1.0.
