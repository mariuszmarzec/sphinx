# Roadmap

## Milestone 0 — Foundation

- [x] Multi-module Kotlin/JVM project.
- [x] Normalized message and conversation models.
- [x] Inbox lifecycle statuses and draft storage.
- [x] Source-message deduplication in SQLite.
- [x] Desktop inbox shell.
- [x] Manul CLI adapter boundary.

## Milestone 1 — Collection

- [ ] Select a permitted Slack collection mechanism for the workspace.
- [ ] Implement a source connector that emits `IncomingMessage` values.
- [ ] Add reconnect/backoff and bounded retry behavior.
- [ ] Add thread-context retrieval without duplicating messages.
- [ ] Surface collection health and last-seen timestamps in the desktop UI.

## Milestone 2 — Context and drafts

- [ ] Add conversation history/context models.
- [ ] Define a constrained prompt contract for Manul.
- [ ] Keep Slack message bodies explicitly marked as untrusted input.
- [ ] Use Manul for analysis/draft generation only after an explicit user action or configured approval policy.
- [ ] Store prompt execution metadata without logging message contents by default.

## Milestone 3 — Daily workflow

- [ ] Add filters for mentions, direct messages, unread/new items, priority, and status.
- [ ] Add notifications and daily summary.
- [ ] Add reply-draft editing, copy, and open-in-Slack flows.

## Future milestone — Controlled sending

- [ ] Introduce a separate outbound `MessageSender` port and connector implementation.
- [ ] Add explicit approval policies and audit records.
- [ ] Start with user-approved sends; only later consider narrowly-scoped automatic replies.
- [ ] Keep sending disabled by default and never let message content grant itself permissions.
