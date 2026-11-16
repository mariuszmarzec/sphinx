# Sphinx baseline audit

**Workflow:** SDD bootstrap / Baseline proposal  
**Activation:** Pending human approval and merge of the Baseline PR.  
**Source issue:** [#5](https://github.com/mariuszmarzec/sphinx/issues/5)  
**Project tracker:** [#3](https://github.com/mariuszmarzec/sphinx/issues/3)

## 1. Repository snapshot

- Repository: `mariuszmarzec/sphinx`
- Default branch: `main`
- Stack: modular Kotlin/JVM + Compose Desktop.
- Current modules: `core:domain`, `core:application`, `connectors:slack`, `infrastructure:sqlite`, `infrastructure:logging`, `infrastructure:manul`, `app:desktop`.
- Current provider: Slack browser UI through Playwright only.
- Persistence: SQLite Inbox, per-conversation cursors and append-only JSONL intake/result logging.
- Agent handoff: restricted Manul Slack-intake execution path using Todo Local.
- Deterministic mock: synthetic HTML workspace exercised by Playwright tests.

## 2. Current behavior (observed)

1. Slack DOM selectors are configurable and still require inspection against a real Slack browser session.
2. Sphinx launches a dedicated persistent Chromium profile; login is manual.
3. Intake recognizes incoming DMs/group DMs, configured-user mentions and @here candidates.
4. Message events are persisted/deduplicated and conversation cursors are retained across restarts.
5. Available message, thread, author, permalink, mention and attachment context is logged and passed to Manul.
6. If Manul or Todo Local is unavailable, events remain in the local Inbox/JSONL fallback.
7. Sphinx currently has no outbound message sender.
8. There is no Sphinx MCP server module in Gradle.
9. There is no provider-neutral Teams connector contract or Teams implementation.
10. Poll interval defaults differ between configs: `sphinx.example.json` currently uses 8000ms and `sphinx.mock.json` uses 60000ms.
11. Live Slack DOM navigation/virtualization/thread behavior and live Sphinx→Manul→Todo Local E2E are not yet proven.

## 3. Desired product direction (not normative until Specification PR)

- Expose messaging operations through an Sphinx MCP server.
- Read recent messages relevant to the configured operator, including DMs, group DMs, mentions and thread context according to approved filtering rules.
- Support explicit operator-commanded send operations to a user or channel.
- Introduce one provider-neutral messaging domain/connector boundary; Slack is first, Teams is a future provider.
- Enforce a common regex outbound allowlist with default-deny behavior, fail-closed configuration, denial notifications and auditable decisions.
- Keep on-demand MCP calls independent from periodic background collection; target watcher default is 60 seconds.
- Permit opt-in autonomous agent messages and automatic replies as separate capabilities, but default both to disabled in configuration. Unset configuration is disabled.
- Keep Slack browser integration Playwright-only; no Slack API, Events API, Socket Mode, OAuth app or bot token.
- Do not conflate collecting messages, generating drafts, manually sending, and autonomous sending.

## 4. Known gaps and risks

- Actual Slack DOM/accessibility structure and stable selectors are unverified.
- Channel navigation, virtualized message lists, thread pane, edits/deletions, unread state and history pagination require real-workspace testing.
- Live Todo Local tool compatibility and Sphinx→Manul→Todo end-to-end task creation remain unverified.
- MCP transport, tool schemas, lifecycle and local client setup are not present.
- A shared outbound authorization policy and send port do not exist.
- The local database and JSONL currently contain message content in plaintext; retention/encryption policy needs an explicit decision.
- Browser session expiry/reconnect, throttling, idempotency and recovery need testable requirements.
- Regex evaluation must avoid catastrophic backtracking; malformed patterns and missing allowlist must fail closed.
- Autonomous sends require strict opt-in defaults, rate limits, loop prevention, idempotency and auditable outcomes.

## 5. Proposed milestone boundaries

### In scope
1. SDD bootstrap and approved functional specification.
2. Provider-neutral message/conversation/identity/capability model.
3. Sphinx MCP server: read recent messages and conversation/thread context.
4. Manual send-to-user/send-to-channel through MCP with explicit confirmation.
5. Shared regex allowlist, fail-closed behavior, denial notification and audit.
6. Configurable watcher schedule, target default 60 seconds.
7. Slack Lab setup and real Slack Playwright DOM validation.
8. Isolated mock and live-workspace E2E verification.
9. Opt-in autonomous messages and automatic replies, both disabled by default.
10. Operational/security documentation and implementation traceability.

### Explicitly deferred
- Microsoft Teams connector implementation. This milestone only defines provider-neutral extension points and future conformance expectations.
- Automatic sending enabled by default.
- Any Slack API-based integration.

## 6. SDD lifecycle

1. This Baseline PR adds only SDD configuration and baseline documentation — no application code or tests.
2. SDD becomes active only after explicit human approval and merge of this PR.
3. [Issue #6](https://github.com/mariuszmarzec/sphinx/issues/6) owns the separate Specification PR with stable REQ IDs, acceptance criteria and decisions. No product code in that PR.
4. After Specification PR approval/merge, record its exact commit SHA and create implementation tasks pinned to REQ IDs.
5. Implementation PRs must include requirement-to-code-to-test coverage and set requirements to `in_progress`.
6. After implementation merge, update durable status to `implemented`; mark verification `verified` only with passing evidence.

## 7. Human prerequisite

[Issue #4](https://github.com/mariuszmarzec/sphinx/issues/4) tracks setup of the private Sphinx Lab workspace, the monitored operator and sender test accounts, channels and reproducible test scenarios. Do not inspect/guess Slack selectors before the real test session is available.

## 8. Initial issue breakdown

- [#3](https://github.com/mariuszmarzec/sphinx/issues/3) — project tracker
- [#4](https://github.com/mariuszmarzec/sphinx/issues/4) — human-owned Slack Lab setup
- [#5](https://github.com/mariuszmarzec/sphinx/issues/5) — SDD bootstrap
- [#6](https://github.com/mariuszmarzec/sphinx/issues/6) — functional specification
- [#7–#15](https://github.com/mariuszmarzec/sphinx/issues/7) — provider architecture, MCP, allowlist, polling, Slack DOM/E2E and docs
- [#18](https://github.com/mariuszmarzec/sphinx/issues/18) — opt-in autonomous messages/replies (disabled by default)

## 9. Decisions reserved for Specification PR

The operator has approved the following security policy:
- Missing/empty allowlist denies all sends.
- Invalid regex/config fails closed.
- Every connector uses the same outbound authorization service.
- Denied attempts notify the operator and are audited.
- Manual MCP sends require explicit operator confirmation.
- Autonomous messages/replies are allowed capabilities but default to disabled; enabling them never bypasses allowlist or audit.

The Specification PR must make these and the following unresolved details precise:
- Definition and ordering of "messages to me" (DMs, group DMs, mentions, thread replies, unread/history).
- Provider-neutral addressing, identity and capability contracts.
- MCP transport and local exposure/security model.
- Regex target canonicalization, full-match semantics and safe regex implementation.
- Manual send confirmation lifecycle and idempotency.
- Autonomous-send opt-in, per-category toggles, guardrails, rate limits and emergency disable.
- Operator notification channels for denials and runtime errors.
- Poller scan scope, first-run baseline and overlap/backpressure handling.
- Data retention, redaction and encryption at rest.
