# Messaging platform requirements

**Status:** Proposed; approval required before implementation.  
**Baseline SHA:** `0d1859df54e7897d790b7f1d2c49b64f747bebd0`  
**Source issue:** #6 · **Tracker:** #3

## Goal and vocabulary

Sphinx is a local-first, provider-neutral messaging assistant. Slack is the first real provider and MUST use Playwright only. Teams is a future provider; this milestone creates generic extension points but does not implement Teams.

A **manual send** is an operator-requested MCP action with explicit Sphinx UI confirmation. An **automatic message/reply** is an agent-initiated outbound action permitted only by an explicit configuration opt-in.

## REQ-PLAT-001 — Provider-neutral messaging domain

**Requirement:** Represent providers, workspaces, users, conversations, messages, threads, mentions, attachments, read state and mutations through provider-neutral domain types. Provider IDs remain opaque typed references.

**Acceptance criteria**
- Slack and fake/future providers map into the same domain model.
- Normalized messages include provider/workspace/conversation/message IDs, author, timestamp, body, thread reference, permalink, mention targets, attachment metadata and edit/delete state where available.
- Domain/application modules have no dependency on Playwright or Slack-specific packages.

**Verification:** domain unit tests with two provider mappings and dependency/build checks.

## REQ-PLAT-002 — Connector capabilities

**Requirement:** Every connector implements provider-neutral application ports and declares explicit capabilities. MCP/application code MUST NOT assume unsupported features.

**Acceptance criteria**
- Capabilities cover recent reads, history, threads, attachments, unread, edits/deletes, user/channel lookup and sends.
- Unsupported capabilities return typed errors, never fabricated empty data.
- MCP depends on connector ports, not Slack implementations.
- Slack is the only production connector in this milestone; Teams implementation is out of scope.

**Verification:** contract tests with Slack and a fake provider that intentionally lacks capabilities.

## REQ-MCP-001 — Local MCP server

**Requirement:** Expose provider-neutral messaging use cases through an MCP server, local-only by default.

**Acceptance criteria**
- Initialization, tool discovery, schema validation, structured results/errors and graceful shutdown work.
- Bind only to 127.0.0.1/::1; reject remote binding by default.
- Validate Host/Origin and document/test the local authentication/origin-protection model.
- Never expose browser cookies, profile data, credentials or raw session state.
- On-demand MCP requests operate independently of the polling tick.

**Verification:** MCP contract and security tests, including attempted non-loopback binding.

## REQ-MCP-002 — Recent messages addressed to the operator

**Requirement:** Provide a tool to list recent messages relevant to the configured Sphinx operator. Default scope includes incoming 1:1 DMs, group DMs, explicit mentions and thread replies that address/materially involve the operator. Include @here only when the existing intake policy determines that the operator is expected to contribute; broadcasts/FYI are not personal actions by default.

**Acceptance criteria**
- Return author, conversation/destination, timestamp, body, permalink, available thread context and trigger reason.
- Exclude messages authored by the configured operator by default.
- Support since, limit, unreadOnly, provider/conversation filters and stable pagination cursor.
- Default limit 20; valid range 1–100.
- Newest-first ordering with stable tie-breaker by provider message ID.
- Return freshness/last successful scan metadata; expose session-expired/disconnected state instead of representing stale data as current.
- `refresh=true` by default requests an immediate scan before reading. It must coordinate with the watcher so one browser profile is never controlled concurrently.
- Return attachment metadata/links; do not download binary attachments by default.

**Verification:** contract tests for DMs, group DMs, mentions, @here, threads, unread, own messages, pagination, stale data and disconnected session.

## REQ-MCP-003 — Conversation history and threads

**Requirement:** Provide a tool to retrieve recent conversation history and thread context using provider-neutral references.

**Acceptance criteria**
- Bounded history pages with stable before/after cursors.
- Thread replies are separate normalized messages linked to the root.
- Distinguish unavailable thread context from an empty thread.
- Represent edits/deletions when the provider exposes them.
- Unsupported history/thread capabilities return typed errors.

**Verification:** tests for empty/large history, paging, threads, mutations and unsupported capabilities.

## REQ-MCP-004 — Resolve recipients and channels

**Requirement:** Resolve human-readable user/channel references to canonical destinations before sending.

**Acceptance criteria**
- Resolution is scoped to provider and workspace.
- Stable provider IDs are preferred; names are secondary.
- Ambiguous/incomplete matches return candidates and MUST NOT pick one automatically.
- Canonical destination contains provider, workspace, destination kind (user/channel) and stable ID.
- Display names are never used as authorization identity.

**Verification:** exact IDs/names, ambiguous names, no matches and provider disconnect.

## REQ-MCP-005 — Manual send with explicit confirmation

**Requirement:** Support operator-requested messages to a user or channel via MCP. Sending MUST use prepare then confirm; preparing has no provider side effect.

**Acceptance criteria**
- Prepare accepts user/channel destination, body and optional thread reference.
- Preparation validates destination/limits/capabilities and evaluates allowlist; returns a pending-send reference.
- Sphinx UI shows exact provider, workspace, destination, thread and body.
- Only a confirmation action originating in Sphinx UI can authorize a send; an LLM/tool call alone cannot manufacture approval.
- Confirmation is single-use, expires after five minutes and is bound to exact destination/body. Any edit invalidates it.
- Re-evaluate allowlist immediately before provider side effect.
- Denied/expired/duplicate confirmation causes zero provider side effects.
- Return provider message ID/permalink when available and an audit reference.
- Manual sends remain confirmation-gated even when automation is enabled.

**Verification:** tests for prepare-without-send, UI-only approval, tampering, expiry, single use, allowlist reload and duplicate prevention.

## REQ-SEC-001 — Shared regex outbound allowlist

**Requirement:** Every outbound connector operation MUST pass through one shared authorization policy. A send is allowed only when at least one configured allowlist regex fully matches the canonical destination address. Missing/empty allowlist denies all sends.

Canonical form: `<provider>://<workspace-id>/<destination-kind>/<destination-id>`

Examples:
- `slack://T123456/channel/C123456`
- `slack://T123456/user/U123456`
- Future provider: `teams://<tenant-id>/channel/<channel-id>`

**Acceptance criteria**
- All manual and autonomous sends use the same authorization port before connector invocation.
- Any matching allow rule permits; no match denies.
- Match the complete canonical address (not display name or partial text).
- Provider, workspace, kind and stable destination ID participate.
- No connector can call its send path without authorization.
- Re-evaluate when executing send, not just when creating a draft.

**Verification:** tests for allowed/denied, user/channel/workspace isolation, full match, multiple providers, policy changes and connector bypass resistance.

## REQ-SEC-002 — Fail-closed regex configuration

**Requirement:** Validate every regex at config load. Invalid patterns/rule formats MUST NOT be silently skipped. Outbound policy becomes invalid/deny-all with an actionable diagnostic; inbound collection and read-only MCP SHOULD continue where safe.

**Acceptance criteria**
- Diagnostic identifies invalid rule index without exposing secrets.
- A mixed valid/invalid ruleset never becomes permissive.
- No outbound send until corrected config is atomically reloaded.
- Use a linear-time safe regex engine (prefer RE2/J on JVM) or equivalently demonstrate ReDoS resistance.
- Callers see either previous valid policy or new valid policy, never partially loaded rules.

**Verification:** malformed/empty/mixed rules, reload behavior and pathological input tests.

## REQ-SEC-003 — Denial notifications and outbound audit

**Requirement:** Every denied outbound attempt creates an operator-visible notification and audit record. Every successful outbound send is auditable.

**Acceptance criteria**
- MCP returns structured `OUTBOUND_DENIED` including canonical destination and safe reason.
- Denial is visible in Sphinx Inbox/notifications and durable local audit.
- Audit contains timestamp, provider/workspace/destination, operation type, policy version, correlation ID and outcome.
- Do not copy message body to diagnostic logs by default; use hash or configurable redacted representation.
- Successful sends record provider ID/permalink where available.
- Logging failure cannot make an unauthorized send proceed.

**Verification:** tests for allowed/denied, notification fallback, redaction and audit persistence failure.

## REQ-AUTO-001 — Autonomous messages/replies disabled by default

**Requirement:** Sphinx MAY support autonomous agent messages and automatic replies, but each capability MUST be independently configurable and disabled by default. Missing configuration MUST mean disabled.

Configuration contract:

```yaml
outbound:
  allowlistRegex: []
  automation:
    automaticMessages:
      enabled: false
    automaticReplies:
      enabled: false
```

**Acceptance criteria**
- Fresh defaults and absent settings both disable both capabilities.
- When disabled, Sphinx may collect/classify/summarize/create drafts or Todo tasks but MUST NOT send automatically.
- Operator can enable messages and replies independently.
- Enabling automation never bypasses the shared allowlist, audit, connector capability checks or guardrails.
- Manual MCP sends remain separate and require UI confirmation.
- Only operator-controlled configuration can enable automation; inbound messages/agent prompts cannot change toggles.

**Verification:** missing/false/independent true/both true/reload and prompt-injection tests; no side effect when disabled.

## REQ-AUTO-002 — Autonomous outbound guardrails

**Requirement:** When explicitly enabled, autonomous sends require bounded, auditable execution. Per-message UI confirmation may be omitted only because the operator opted into that capability in configuration.

**Acceptance criteria**
- Every automatic send checks the shared allowlist immediately before sending.
- Each send records configured trigger/rule ID and version.
- Enforce configurable per-destination and per-conversation rate limits.
- Idempotency prevents duplicate sends on retries/restarts.
- Suppress Sphinx-authored echoes and prevent self-reply/agent-to-agent loops.
- Provide global emergency outbound disable; read-only collection remains available.
- Missing/corrupt guardrail state or policy errors deny autonomous sends.

**Verification:** rate-limit, retry/restart, echo, loop, kill-switch and authorization-failure tests.

## REQ-POLL-001 — Background polling

**Requirement:** Watcher polling is configurable with default 60,000ms and independent of MCP calls.

**Acceptance criteria**
- `pollIntervalMillis` defaults to 60000; valid range 5000–3600000ms.
- At most one scan controls a persistent browser profile at a time.
- On-demand MCP refresh joins/serializes with an active scan; no concurrent Playwright navigation.
- MCP calls do not wait for the next scheduled tick.
- Cursor advances only after the persistence/processing boundary succeeds.
- Example and mock configurations share the default.

**Verification:** defaults/boundaries, invalid config, overlapping tick, on-demand scan, shutdown/restart and cursor recovery.

## REQ-SLACK-001 — Playwright-only Slack

**Requirement:** Slack read/send operations MUST use Playwright interactions with the Slack web UI only. No Slack Web API, Events API, Socket Mode, OAuth app or bot tokens.

**Acceptance criteria**
- Dedicated persistent browser profile and manual operator login.
- Session cookies/tokens/profile state never committed or exposed in MCP/logs.
- Session expiry, login-required, selector failure and unsupported UI capabilities are explicit.
- Browser send path is reachable only after common authorization and manual-confirmation/automation policy.

**Verification:** dependency/build scans and connector tests prove no Slack API/token integration.

## REQ-SLACK-002 — Real Slack DOM validation

**Requirement:** Selectors/navigation MUST be based on observed real Slack DOM/accessibility structure, never guessed from screenshots or mock HTML.

**Acceptance criteria**
- Sphinx Lab DOM/accessibility evidence documented without secrets.
- Validate channel, 1:1 DM, group DM, mention, qualifying @here, threads, attachments, edit/delete, unread, navigation and virtualized history.
- Selector failures are visible and do not acknowledge unseen messages.
- Preserve cursor/dedup behavior across reconnect/navigation.

**Verification:** deterministic mock tests remain distinct from live Slack E2E; live tests run in isolated runner/repo, never on the operator's machine where Manul is installed.

## REQ-OPS-001 — Health and recoverable inbox

**Requirement:** Expose provider health and preserve captured events when connector, MCP client, Manul or Todo Local is unavailable.

**Acceptance criteria**
- Health reports connector state, last successful scan, last error, cursor update and data freshness.
- Empty inbox is distinguishable from disconnected/session-expired provider.
- Captured message stays locally available if Manul/Todo fails.
- Retries do not duplicate messages or skip unpersisted events.
- Logs exclude secrets and carry correlation IDs.

**Verification:** fault injection for browser disconnect, expired session, MCP disconnect, Manul/Todo failure, persistence error and restart.

## REQ-TEST-001 — Isolated verification

**Requirement:** Functional behavior MUST be verified with unit/contract tests and appropriate isolated integration/E2E tests. Live Slack E2E MUST NOT run on the operator's Manul machine.

**Acceptance criteria**
- Unit tests cover domain, allowlist, configuration, automation toggles and state transitions.
- MCP contract tests cover every tool.
- Mock Playwright tests cover deterministic extraction.
- Live Slack E2E uses Sphinx Lab and a dedicated isolated runner; session artifacts/profiles are excluded from Git.
- CI evidence is linked in implementation PRs and mapped to REQ IDs.
- No requirement is marked verified without passing concrete evidence.

## Requirement-to-issue mapping

| Requirements | Issue |
| --- | --- |
| REQ-PLAT-001, REQ-PLAT-002 | #7 |
| REQ-MCP-001 | #14 |
| REQ-MCP-002, REQ-MCP-003, REQ-MCP-004 | #8 |
| REQ-MCP-005 | #10 |
| REQ-SEC-001, REQ-SEC-002, REQ-SEC-003 | #9 |
| REQ-AUTO-001, REQ-AUTO-002 | #18 |
| REQ-POLL-001 | #11 |
| REQ-SLACK-001, REQ-SLACK-002 | #12 |
| REQ-TEST-001 | #13 |
| REQ-OPS-001 / runbook | #15 |

All requirements in this file are proposed and MUST NOT be implemented until this Specification PR is human-approved and merged.
